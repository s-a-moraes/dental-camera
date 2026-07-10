package com.ortoviva.camera.dental.camera;

import com.ortoviva.camera.dental.device.UppCamera;
import com.ortoviva.camera.dental.device.UsbSupercamera;
import com.ortoviva.camera.dental.util.ThrottledLogger;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.awt.image.Raster;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class EndoscopeCamera implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(EndoscopeCamera.class.getName());
    private static final ThrottledLogger THROTTLE = ThrottledLogger.instance();

    private final String name;

    private UsbSupercamera usb;
    private UppCamera upp;
    private final Consumer<BufferedImage> rawSink;
    private final Consumer<byte[]> jpegSink;
    private final FrameSaver frameSaver;
    private final Runnable captureCallback;
    private FrameDecoder frameDecoder;
    private ImageEnhancer enhancer;
    private final Consumer<byte[]> guiJpegSink;
    private final Consumer<BufferedImage> enhancedDisplaySink;

    private volatile byte[] lastGoodJpeg;

    private int expectedWidth = 0;
    private int expectedHeight = 0;
    private volatile boolean active = false;
    private volatile boolean enhancementEnabled = false;
    private final AtomicInteger frameCount = new AtomicInteger(0);
    private final AtomicInteger corruptedCount = new AtomicInteger(0);
    private final AtomicLong lastStatsNanos = new AtomicLong(System.nanoTime());
    private final AtomicInteger consecutiveDrops = new AtomicInteger(0);
    private static final int STABILIZE_FRAMES = 30;
    private int stableFrames;

    public EndoscopeCamera(String name, int busNum, int devAddr,
                           Consumer<BufferedImage> rawSink,
                           Consumer<byte[]> jpegSink,
                           FrameSaver frameSaver,
                           ImageEnhancer.Config enhanceConfig,
                           Runnable captureCallback,
                           Consumer<byte[]> guiJpegSink,
                           Consumer<BufferedImage> enhancedDisplaySink) {
        this.name = name;
        this.rawSink = rawSink;
        this.jpegSink = jpegSink;
        this.frameSaver = frameSaver;
        this.captureCallback = captureCallback;
        this.guiJpegSink = guiJpegSink;
        this.enhancedDisplaySink = enhancedDisplaySink;

        try {
            initUsb(busNum, devAddr);
            initUppHandler();
            initEnhancer(enhanceConfig);
            initDecoder();
            active = true;
            logInitInfo();
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "[" + name + "] init failed: " + e.getMessage(), e);
            active = false;
        }
    }

    public EndoscopeCamera(String name, int busNum, int devAddr,
                           Consumer<BufferedImage> rawSink,
                           Consumer<byte[]> jpegSink,
                           FrameSaver frameSaver,
                           ImageEnhancer.Config enhanceConfig,
                           Runnable captureCallback) {
        this(name, busNum, devAddr, rawSink, jpegSink, frameSaver, enhanceConfig, captureCallback, null, null);
    }

    public EndoscopeCamera(String name, int busNum, int devAddr,
                           Consumer<BufferedImage> rawSink,
                           Consumer<byte[]> jpegSink,
                           FrameSaver frameSaver,
                           ImageEnhancer.Config enhanceConfig) {
        this(name, busNum, devAddr, rawSink, jpegSink, frameSaver, enhanceConfig, null);
    }

    private void initUsb(int busNum, int devAddr) {
        this.usb = new UsbSupercamera(busNum, devAddr);
    }

    private void initUppHandler() {
        Runnable onButton = (frameSaver != null || captureCallback != null) ? this::onButtonPress : null;
        this.upp = new UppCamera(this::onFrame, onButton);
        usb.addHandler(upp::handleUppFrame);
    }

    private void initEnhancer(ImageEnhancer.Config enhanceConfig) {
        if (enhanceConfig == null) return;
        this.enhancer = new ImageEnhancer(enhanceConfig, this::onEnhancedFrame);
        this.enhancementEnabled = enhanceConfig.enabled();
        LOG.info(String.format("[%s] Enhancement ready: wb=%b contrast=%b sharpen=%.2f denoise=%.2f",
                name, enhanceConfig.wb(), enhanceConfig.contrast(),
                enhanceConfig.sharpen(), enhanceConfig.denoise()));
    }

    private void initDecoder() {
        this.frameDecoder = new FrameDecoder(this::onDecodedFrame);
    }

    private void logInitInfo() {
        LOG.info(String.format("[%s] Camera init: bus=%d addr=%d path=%s",
                name, usb.getBusNumber(), usb.getDeviceAddress(), usb.getDevicePath()));
        if (frameSaver != null) {
            LOG.info(String.format("[%s] Button capture enabled", name));
        }
    }

    private void onButtonPress() {
        byte[] snap = lastGoodJpeg;
        if (snap != null) {
            if (frameSaver != null) frameSaver.save(snap, name);
            if (captureCallback != null) captureCallback.run();
        } else {
            THROTTLE.warn("btn-noframe:" + name, 2.0,
                    "[%s] Button pressed before any good frame was captured", name);
        }
    }

    public boolean isActive() { return active; }

    /**
     * Poll the USB transport and dispatch any received frame to {@link #onFrame}.
     * When more than 10 consecutive frames are dropped (corrupted / too dark /
     * wrong size), the USB transport is destroyed and re-opened as a recovery
     * measure — the device sometimes enters a wedged state after repeated
     * corruption.
     */
    public boolean update() {
        if (!active) return false;

        if (consecutiveDrops.get() > 10) {
            LOG.warning(String.format(
                    "[%s] Too many consecutive dropped frames, attempting recovery...", name));
            if (usb != null) {
                int bus = usb.getBusNumber();
                int addr = usb.getDeviceAddress();
                try {
                    usb.clearHandlers();
                    usb.close();
                    usb = new UsbSupercamera(bus, addr);
                    usb.addHandler(upp::handleUppFrame);
                    consecutiveDrops.set(0);
                    LOG.info(String.format("[%s] Camera reset completed", name));
                } catch (Exception e) {
                    LOG.log(Level.SEVERE, String.format(
                            "[%s] Failed to reset camera: %s", name, e.getMessage()), e);
                }
            }
        }

        if (usb == null) return false;
        return usb.update();
    }

    public static void runSpinLoop(EndoscopeCamera cam) {
        while (cam.isActive() && !Thread.currentThread().isInterrupted()) {
            boolean got;
            try {
                got = cam.update();
            } catch (Exception e) {
                LOG.log(Level.WARNING, "[" + cam.name + "] update() threw: " + e.getMessage(), e);
                got = false;
            }
            if (!got) {
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    public void setEnhancementEnabled(boolean enabled) {
        if (this.enhancer != null) {
            this.enhancementEnabled = enabled;
        }
    }

    public void setWbEnabled(boolean v)             { if (enhancer != null) enhancer.setWbEnabled(v); }
    public void setContrastEnabled(boolean v)        { if (enhancer != null) enhancer.setContrastEnabled(v); }
    public void setSharpenEnabled(boolean v)         { if (enhancer != null) enhancer.setSharpenEnabled(v); }
    public void setDenoiseEnabled(boolean v)         { if (enhancer != null) enhancer.setDenoiseEnabled(v); }
    public void setSharpenStrength(float s)          { if (enhancer != null) enhancer.setSharpenStrength(s); }
    public void setDenoiseStrength(float d)          { if (enhancer != null) enhancer.setDenoiseStrength(d); }
    public void setVignetteStrength(float s)         { if (enhancer != null) enhancer.setVignetteStrength(s); }
    public void setSaturationGain(float g)           { if (enhancer != null) enhancer.setSaturationGain(g); }
    public void setUpscaleFactor(float f)            { if (enhancer != null) enhancer.setUpscaleFactor(f); }
    public void setUpscaleQuality(int q)             { if (enhancer != null) enhancer.setUpscaleQuality(q); }

    public byte[] getLastGoodJpeg() { return lastGoodJpeg; }

    /**
     * Parse JPEG width/height from SOF markers (SOF0/SOF1/SOF2) without
     * performing a full decode.  Returns {@code int[]{w, h}} or {@code null}
     * on any parse failure (~0.01ms).
     */
    static int[] parseJpegDimensions(byte[] jpeg) {
        if (jpeg == null || jpeg.length < 4) return null;
        if ((jpeg[0] & 0xFF) != 0xFF || (jpeg[1] & 0xFF) != 0xD8) return null;
        int i = 2;
        while (i + 3 < jpeg.length) {
            if ((jpeg[i] & 0xFF) != 0xFF) return null;
            int marker = jpeg[i + 1] & 0xFF;
            if (marker == 0xC0 || marker == 0xC1 || marker == 0xC2) {
                if (i + 9 >= jpeg.length) return null;
                int h = ((jpeg[i + 5] & 0xFF) << 8) | (jpeg[i + 6] & 0xFF);
                int w = ((jpeg[i + 7] & 0xFF) << 8) | (jpeg[i + 8] & 0xFF);
                return new int[]{w, h};
            }
            if (marker == 0xD9 || marker == 0xDA) return null;
            int segLen = ((jpeg[i + 2] & 0xFF) << 8) | (jpeg[i + 3] & 0xFF);
            if (segLen < 2) return null;
            i += 2 + segLen;
        }
        return null;
    }

    /**
     * Frame ingress pipeline: route raw JPEG bytes to HTTP server, then
     * dispatch to either a lightweight path (no ImageIO.decode) or the full
     * decoder thread.
     * <p>
     * <b>Lightweight path</b> (enhancement OFF + GUI mode): parse dimensions
     * from JPEG headers (~0.01ms), run size corruption checks, store
     * {@code lastGoodJpeg}, and send bytes to the native-codec display sink.
     * No {@code rawSink} is called, so {@code latestBufferedImage} remains
     * stale and captures must decode on-demand from {@link #getLastGoodJpeg()}.
     * <p>
     * <b>Full path</b> (enhancement ON or headless): submit to
     * {@link FrameDecoder} for a full ImageIO decode, then route through the
     * enhancer or directly to sinks.
     */
    private void onFrame(byte[] jpegBytes) {
        if (jpegSink != null) jpegSink.accept(jpegBytes);

        boolean lightweight = guiJpegSink != null && !enhancementEnabled;

        if (lightweight) {
            int[] dims = parseJpegDimensions(jpegBytes);
            if (dims != null && !isTooSmall(dims[0], dims[1])
                    && !hasUnexpectedSize(dims[0], dims[1])) {
                stableFrames++;
                consecutiveDrops.set(0);
                lastGoodJpeg = jpegBytes;
                guiJpegSink.accept(jpegBytes);
                updateStats();
            } else {
                stableFrames = 0;
                corruptedCount.incrementAndGet();
                int drops = consecutiveDrops.incrementAndGet();
                THROTTLE.warn("drop:" + name, 1.0,
                        "[%s] dropped corrupted frame (%d consecutive drops)",
                        name, drops);
            }
        } else {
            if (frameDecoder != null) {
                frameDecoder.submit(jpegBytes);
            }
        }
    }

    /**
     * Called on the decoder worker thread when a JPEG frame has been decoded.
     * Handles corruption checks, stats, and routing to enhancer, rawSink, or
     * guiJpegSink.
     * <p>
     * When enhancement is OFF and a {@code guiJpegSink} is present (GUI mode),
     * the raw JPEG bytes are sent directly to the GUI for native-codec display
     * while the decoded BufferedImage is still kept for the capture buffer.
     * When enhancement is ON, the enhancer feeds the processed image to rawSink
     * as before.
     */
    private void onDecodedFrame(byte[] jpegBytes, BufferedImage img) {
        if (img == null || isCorrupted(img)) {
            stableFrames = 0;
            corruptedCount.incrementAndGet();
            int drops = consecutiveDrops.incrementAndGet();
            THROTTLE.warn("drop:" + name, 1.0,
                    "[%s] dropped corrupted frame (%d consecutive drops)",
                    name, drops);
            return;
        }
        stableFrames++;
        consecutiveDrops.set(0);

        lastGoodJpeg = jpegBytes;

        if (enhancer != null && enhancementEnabled) {
            enhancer.submit(img);
        } else {
            if (rawSink != null) rawSink.accept(img);
            if (guiJpegSink != null) guiJpegSink.accept(jpegBytes);
        }

        updateStats();
    }

    private void onEnhancedFrame(BufferedImage enhanced) {
        if (enhancedDisplaySink != null) enhancedDisplaySink.accept(enhanced);
        if (rawSink != null) rawSink.accept(enhanced);
    }

    private boolean isCorrupted(BufferedImage img) {
        if (img == null) return true;
        int w = img.getWidth();
        int h = img.getHeight();
        if (isTooSmall(w, h) || hasUnexpectedSize(w, h)) return true;
        if (stableFrames < STABILIZE_FRAMES && isTooDark(img, w, h)) return true;
        return false;
    }

    private boolean isTooSmall(int w, int h) {
        return w < 160 || h < 120;
    }

    private boolean hasUnexpectedSize(int w, int h) {
        if (expectedWidth == 0 && expectedHeight == 0) {
            expectedWidth = w;
            expectedHeight = h;
            LOG.info(String.format("[%s] Setting expected dimensions: %dx%d", name, w, h));
            return false;
        }
        if (Math.abs(w - expectedWidth) > expectedWidth / 10
                || Math.abs(h - expectedHeight) > expectedHeight / 10) {
            THROTTLE.warn("size:" + name, 2.0,
                    "[%s] Frame size mismatch: got %dx%d, expected %dx%d",
                    name, w, h, expectedWidth, expectedHeight);
            return true;
        }
        return false;
    }

    private boolean isTooDark(BufferedImage img, int w, int h) {
        long nonZero = countNonZeroLuminance(img);
        long total = (long) w * h;
        if (nonZero < 0.05 * total) {
            THROTTLE.warn("dark:" + name, 2.0,
                    "[%s] Frame too dark: only %.1f%% non-black pixels",
                    name, (nonZero * 100.0) / total);
            return true;
        }
        return false;
    }

    private static long countNonZeroLuminance(BufferedImage img) {
        int w = img.getWidth();
        int h = img.getHeight();
        Raster raster = img.getRaster();
        int bands = raster.getNumBands();
        if (raster.getDataBuffer() instanceof DataBufferByte db && bands == 3) {
            byte[] px = db.getData();
            long nz = 0;
            int rowStride = w * 3;
            for (int y = 0; y < h; y += 4) {
                int rowStart = y * rowStride;
                for (int x = 0; x < w; x += 4) {
                    int idx = rowStart + x * 3;
                    int r = px[idx] & 0xFF;
                    int g = px[idx + 1] & 0xFF;
                    int b = px[idx + 2] & 0xFF;
                    int gray = (r * 299 + g * 587 + b * 114 + 500) / 1000;
                    if (gray > 0) nz++;
                }
            }
            return nz * 16;
        }
        long nz = 0;
        int[] row = new int[w];
        for (int y = 0; y < h; y += 4) {
            img.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0; x < w; x += 4) {
                int rgb = row[x];
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                int gray = (r * 299 + g * 587 + b * 114 + 500) / 1000;
                if (gray > 0) nz++;
            }
        }
        return nz * 16;
    }

    private void updateStats() {
        int fc = frameCount.incrementAndGet();
        long now = System.nanoTime();
        long then = lastStatsNanos.get();
        double elapsed = (now - then) / 1e9;
        if (elapsed >= 5.0 && lastStatsNanos.compareAndSet(then, now)) {
            int cc = corruptedCount.get();
            double fps = fc / elapsed;
            double corruptionRate = (cc * 100.0) / Math.max(1, fc);
            LOG.info(String.format("[%s] Stats: %.1f FPS, %.1f%% corrupted (%d/%d)",
                    name, fps, corruptionRate, cc, fc));
            frameCount.addAndGet(-fc);
            corruptedCount.addAndGet(-cc);
        }
    }

    @Override
    public void close() {
        active = false;
        if (frameDecoder != null) {
            frameDecoder.close();
            frameDecoder = null;
        }
        if (enhancer != null) {
            enhancer.close();
            enhancer = null;
        }
        if (usb != null) {
            try { usb.close(); } catch (Exception ignored) { }
            usb = null;
        }
    }
}
