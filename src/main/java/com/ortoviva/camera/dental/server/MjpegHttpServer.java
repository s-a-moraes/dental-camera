package com.ortoviva.camera.dental.server;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

/**
 * Minimal MJPEG-over-HTTP server built on the JDK's built-in
 * {@link com.sun.net.httpserver.HttpServer}. Replaces the ROS image topic with
 * a {@code multipart/x-mixed-replace} stream viewable directly in any browser
 * at {@code http://localhost:<port>/}. Zero added dependencies.
 */
public final class MjpegHttpServer implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(MjpegHttpServer.class.getName());
    private static final String BOUNDARY = "frame";
    private static final byte[] SEP_PREFIX = ("--" + BOUNDARY + "\r\n"
            + "Content-Type: image/jpeg\r\n"
            + "Content-Length: ").getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CRLF = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TAIL = "\r\n".getBytes(StandardCharsets.US_ASCII);

    private final HttpServer server;
    private final AtomicReference<byte[]> latestFrame = new AtomicReference<>();

    public MjpegHttpServer(int port) throws IOException {
        this.server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", new MjpegHandler());
        server.setExecutor(null); // default: one thread per connection
    }

    public void start() {
        server.start();
    }

    /** Push a JPEG frame; the latest one is served to all connected clients. */
    public void accept(byte[] jpeg) {
        latestFrame.set(jpeg);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private final class MjpegHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            ex.getResponseHeaders().set("Content-Type",
                    "multipart/x-mixed-replace; boundary=" + BOUNDARY);
            ex.getResponseHeaders().set("Cache-Control", "no-cache, private");
            ex.getResponseHeaders().set("Pragma", "no-cache");
            // content-length 0 => chunked streaming response
            ex.sendResponseHeaders(200, 0);
            try (OutputStream os = ex.getResponseBody()) {
                while (!Thread.currentThread().isInterrupted()) {
                    byte[] frame = latestFrame.get();
                    if (frame != null) {
                        os.write(SEP_PREFIX);
                        os.write(String.valueOf(frame.length)
                                .getBytes(StandardCharsets.US_ASCII));
                        os.write(CRLF);
                        os.write(frame);
                        os.write(TAIL);
                        os.flush();
                    }
                    try {
                        Thread.sleep(33); // ~30 fps cap for clients
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } catch (IOException e) {
                // Client disconnected; exit the stream loop quietly.
                LOG.log(Level.FINE, "MJPEG client disconnected: {0}", e.getMessage());
            }
        }
    }
}
