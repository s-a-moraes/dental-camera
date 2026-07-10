package com.ortoviva.camera.dental.app;

import com.ortoviva.camera.dental.camera.EndoscopeCamera;
import com.ortoviva.camera.dental.camera.FrameSaver;
import com.ortoviva.camera.dental.camera.ImageEnhancer;
import com.ortoviva.camera.dental.device.UsbSupercamera;
import com.ortoviva.camera.dental.server.MjpegHttpServer;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Entry point for the Java endoscope host.
 *
 * <p>Replaces the C++ {@code main()} in {@code endocam_node.cpp}. ROS parameter
 * handling is replaced by CLI flags; the ROS spin loop by a plain
 * {@code while (!Thread.interrupted())} loop paced by the blocking USB bulk
 * transfer (plus a 1 ms back-off on read failure so a disconnected device does
 * not spin the CPU).</p>
 *
 * <pre>
 *   java -jar dental-camera.jar --http --bus=1 --device=9 --camera-name=cam \
 *                                --http-port=8080
 * </pre>
 */
public final class SupercameraNode {

    private static final Logger LOG = Logger.getLogger(SupercameraNode.class.getName());

    private SupercameraNode() { }

    public static void main(String[] args) {
        Config cfg = parseArgs(args);
        if (cfg.help()) {
            printHelp();
            return;
        }

        LOG.info(String.format("Starting camera '%s' with bus=%d device=%d",
                cfg.cameraName(), cfg.bus(), cfg.device()));

        MjpegHttpServer mjpeg = null;
        try {
            mjpeg = new MjpegHttpServer(cfg.httpPort());
            mjpeg.start();
            LOG.info("MJPEG stream ready at http://localhost:" + cfg.httpPort() + "/");
        } catch (IOException e) {
            LOG.log(Level.SEVERE, "Failed to start HTTP server on port " + cfg.httpPort(), e);
            System.exit(1);
        }

        final MjpegHttpServer finalMjpeg = mjpeg;
        Consumer<BufferedImage> rawSink = null;            // default: none
        Consumer<byte[]> jpegSink = finalMjpeg::accept;    // default: MJPEG HTTP stream

        FrameSaver frameSaver = null;
        if (cfg.saveOnButton()) {
            frameSaver = new FrameSaver(cfg.outputDir());
            LOG.info("Button capture -> " + cfg.outputDir().toAbsolutePath());
        }
        final FrameSaver finalFrameSaver = frameSaver;

        int bus = cfg.bus();
        int addr = cfg.device();
        if (bus == 0 && addr == 0) {
            LOG.info("Waiting for USB camera device...");
            int[] dev = UsbSupercamera.waitForDevice(500);
            if (dev == null) {
                LOG.severe("Interrupted while waiting for device. Exiting.");
                System.exit(1);
            }
            bus = dev[0];
            addr = dev[1];
            LOG.info(String.format("Device detected at bus %d addr %d", bus, addr));
        }

        EndoscopeCamera cam = new EndoscopeCamera(cfg.cameraName(), bus, addr,
                rawSink, jpegSink, frameSaver, cfg.enhance());

        if (!cam.isActive()) {
            LOG.severe("Camera '" + cfg.cameraName() + "' failed to initialize. Exiting.");
            cam.close();
            if (finalFrameSaver != null) finalFrameSaver.close();
            finalMjpeg.close();
            System.exit(1);
        }

        cam.setVignetteStrength(cfg.vignette());
        cam.setSaturationGain(cfg.saturation());
        cam.setUpscaleFactor(cfg.upscale());
        cam.setUpscaleQuality(cfg.upscaleQuality());

        LOG.info("'" + cfg.cameraName() + "' ready — entering spin loop");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            cam.close();
            if (finalFrameSaver != null) finalFrameSaver.close();
            finalMjpeg.close();
        }));

        EndoscopeCamera.runSpinLoop(cam);
    }

    static final record Config(int bus, int device, String cameraName,
                               int httpPort, boolean saveOnButton, Path outputDir,
                               ImageEnhancer.Config enhance,
                               float vignette, float saturation,
                               float upscale, int upscaleQuality,
                               boolean help) { }

    static Config parseArgs(String[] args) {
        ArgsParser p = new ArgsParser();
        for (String a : args) {
            try {
                if (!p.parse(a)) {
                    LOG.warning("Unknown argument: " + a);
                }
            } catch (NumberFormatException e) {
                LOG.warning("Bad numeric value for argument: " + a);
            }
        }
        return p.build();
    }

    /** Mutable holder for parsed CLI values; one instance per parseArgs call. */
    private static final class ArgsParser {
        int bus, device, httpPort = 8080;
        String cameraName = "cam";
        boolean help, saveOnButton = true;
        Path outputDir = Paths.get("captures");
        boolean enhance = true, wb = true, contrast = true;
        float sharpen = 0.5f, denoise = 0.3f;
        float vignette = 0f, saturation = 1.5f;
        float upscale = 1.0f;
        int upscaleQuality = ImageEnhancer.UPSCALE_BICUBIC;

        boolean parse(String a) {
            if (a.equals("--help") || a.equals("-h")) { help = true; return true; }
            if (!a.startsWith("--")) return false;
            int eq = a.indexOf('=');
            if (eq < 0) return false;
            String key = a.substring(2, eq);
            String val = a.substring(eq + 1);
            switch (key) {
                case "bus":             bus = Integer.parseInt(val); return true;
                case "device":          device = Integer.parseInt(val); return true;
                case "camera-name":     cameraName = val; return true;
                case "http-port":       httpPort = Integer.parseInt(val); return true;
                case "save-on-button":  saveOnButton = Boolean.parseBoolean(val); return true;
                case "output-dir":      outputDir = Paths.get(val); return true;
                case "enhance":         enhance = Boolean.parseBoolean(val); return true;
                case "wb":              wb = Boolean.parseBoolean(val); return true;
                case "contrast":        contrast = Boolean.parseBoolean(val); return true;
                case "sharpen":         sharpen = Float.parseFloat(val); return true;
                case "denoise":         denoise = Float.parseFloat(val); return true;
                case "vignette":          vignette = Float.parseFloat(val); return true;
                case "saturation":        saturation = Float.parseFloat(val); return true;
                case "upscale":           upscale = Float.parseFloat(val); return true;
                case "upscale-quality":   upscaleQuality = parseUpscaleQuality(val); return true;
                default:                return false;
            }
        }

        Config build() {
            ImageEnhancer.Config ec = enhance
                    ? new ImageEnhancer.Config(true, wb, contrast, sharpen, denoise,
                                               upscale, upscaleQuality)
                    : ImageEnhancer.Config.OFF;
            return new Config(bus, device, cameraName, httpPort,
                    saveOnButton, outputDir, ec, vignette, saturation,
                    upscale, upscaleQuality, help);
        }
    }

    static int parseUpscaleQuality(String val) {
        return switch (val.toLowerCase()) {
            case "bicubic"  -> ImageEnhancer.UPSCALE_BICUBIC;
            case "bilinear" -> ImageEnhancer.UPSCALE_BILINEAR;
            case "nearest"  -> ImageEnhancer.UPSCALE_NEAREST;
            default         -> ImageEnhancer.UPSCALE_BICUBIC;
        };
    }

    static void printHelp() {
        System.out.println("""
                Usage: java -jar dental-camera.jar --http [options]

                Options:
                  --bus=<n>               USB bus number (default: auto-detect by VID/PID 2ce3:3828)
                  --device=<n>            USB device address (default: auto-detect by VID/PID)
                  --camera-name=<str>     Camera name used in logs and capture filenames (default: cam)
                  --http-port=<n>         MJPEG HTTP server port (default: 8080)
                  --save-on-button=<bool> Save a JPEG on hardware button press (default: true).
                                          Rising-edge debounced: one file per press.
                  --output-dir=<path>     Directory for button-captured frames (default: ./captures)

                  --enhance=<bool>        Enable async enhancement pipeline (default: true).
                                          Runs on a separate thread; stream FPS is unaffected.
                  --wb=<bool>             Auto white balance, gray-world + EMA (default: true)
                  --contrast=<bool>       Percentile histogram stretch (default: true)
                  --sharpen=<0.0-1.0>     Unsharp mask strength (default: 0.5)
                  --denoise=<0.0-0.9>     Temporal IIR denoise strength; 0=off (default: 0.3)
                  --vignette=<0.0-1.0>    Vignette correction strength; 0=off (default: 0)
                  --saturation=<0.5-2.0>  Saturation gain (default: 1.5)
                  --upscale=<1.0-4.0>     Upscale factor; 1.0=off (default: 1.0)
                  --upscale-quality=<s>   Upscale interpolation: bicubic|bilinear|nearest (default: bicubic)

                  --help, -h              Show this help

                With the device plugged in, open http://localhost:<http-port>/ in a browser.
                Press the hardware button on the device to capture a still to --output-dir.
                """);
    }
}
