package com.ortoviva.camera.dental.camera;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;

public final class FrameDecoder implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(FrameDecoder.class.getName());

    private final AtomicReference<byte[]> pending = new AtomicReference<>();
    private final BiConsumer<byte[], BufferedImage> onDecoded;
    private volatile boolean running = true;
    private final Thread worker;
    private final ImageReader reader;
    private final Object lock = new Object();

    public FrameDecoder(BiConsumer<byte[], BufferedImage> onDecoded) {
        this.onDecoded = onDecoded;
        this.reader = ImageIO.getImageReadersByFormatName("JPEG").next();
        this.worker = new Thread(this::runLoop, "frame-decoder");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    public void submit(byte[] jpeg) {
        pending.set(jpeg);
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    private void runLoop() {
        while (running) {
            byte[] jpeg = pending.getAndSet(null);
            if (jpeg == null) {
                synchronized (lock) {
                    if (!running) break;
                    try {
                        lock.wait(500);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                continue;
            }
            try {
                reader.setInput(ImageIO.createImageInputStream(new ByteArrayInputStream(jpeg)), false, false);
                BufferedImage img = reader.read(0);
                reader.reset();
                if (img != null) {
                    onDecoded.accept(jpeg, img);
                }
            } catch (Exception e) {
                LOG.log(Level.WARNING, "Frame decode failed: " + e.getMessage(), e);
                try { reader.reset(); } catch (Exception ignored) { }
            }
        }
    }

    @Override
    public void close() {
        running = false;
        synchronized (lock) {
            lock.notifyAll();
        }
        worker.interrupt();
        try {
            worker.join(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        reader.dispose();
    }
}
