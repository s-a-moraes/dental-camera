package com.ortoviva.camera.dental.camera;

import com.ortoviva.camera.dental.device.UppCamera;
import com.ortoviva.camera.dental.device.UsbSupercamera;
import com.ortoviva.camera.dental.util.ThrottledLogger;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.awt.image.Raster;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.imageio.ImageIO;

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
    private ImageEnhancer enhancer;

    private volatile byte[] lastGoodJpeg;

    private int expectedWidth = 0;
    private int expectedHeight = 0;
    private volatile boolean active = false;
    private volatile boolean enhancementEnabled = false;
    private int frameCount = 0;
    private int corruptedCount = 0;
    private long lastStatsNanos = System.nanoTime();
    private int consecutiveDrops = 0;

    public EndoscopeCamera(String name, int busNum, int devAddr,
                           Consumer<BufferedImage> rawSink,
                           Consumer<byte[]> jpegSink,
                           FrameSaver frameSaver,
                           ImageEnhancer.Config enhanceConfig,
                           Runnable captureCallback) {
        this.name = name;
        this.rawSink = rawSink;
        this.jpegSink = jpegSink;
        this.frameSaver = frameSaver;
        this.captureCallback = captureCallback;

        try {
            initUsb(busNum, devAddr);
            initUppHandler();
            initEnhancer(enhanceConfig);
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

        if (consecutiveDrops > 10) {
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
                    consecutiveDrops = 0;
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

    /**
     * Frame ingress pipeline: decode JPEG, check corruption, save original bytes
     * for button capture, route to HTTP server (jpegSink) / enhancer / rawSink.
     * Runs on the USB spin thread.
     */
    private void onFrame(byte[] jpegBytes) {
        BufferedImage img = decode(jpegBytes);
        if (img == null || isCorrupted(img)) {
            corruptedCount++;
            consecutiveDrops++;
            THROTTLE.warn("drop:" + name, 1.0,
                    "[%s] dropped corrupted frame (%d consecutive drops)",
                    name, consecutiveDrops);
            return;
        }
        consecutiveDrops = 0;

        lastGoodJpeg = jpegBytes;
        if (jpegSink != null) jpegSink.accept(jpegBytes);

        if (enhancer != null && enhancementEnabled) {
            enhancer.submit(img);
        } else if (rawSink != null) {
            rawSink.accept(img);
        }

        updateStats();
    }

    private void onEnhancedFrame(BufferedImage enhanced) {
        if (rawSink != null) rawSink.accept(enhanced);
    }

    private static BufferedImage decode(byte[] bytes) {
        try {
            return ImageIO.read(new ByteArrayInputStream(bytes));
        } catch (IOException e) {
            return null;
        }
    }

    private boolean isCorrupted(BufferedImage img) {
        if (img == null) return true;
        int w = img.getWidth();
        int h = img.getHeight();
        return isTooSmall(w, h) || hasUnexpectedSize(w, h) || isTooDark(img, w, h);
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
            for (int i = 0; i + 2 < px.length; i += 3) {
                int r = px[i] & 0xFF;
                int g = px[i + 1] & 0xFF;
                int b = px[i + 2] & 0xFF;
                int gray = (r * 299 + g * 587 + b * 114 + 500) / 1000;
                if (gray > 0) nz++;
            }
            return nz;
        }
        long nz = 0;
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            img.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0; x < w; x++) {
                int rgb = row[x];
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                int gray = (r * 299 + g * 587 + b * 114 + 500) / 1000;
                if (gray > 0) nz++;
            }
        }
        return nz;
    }

    private void updateStats() {
        frameCount++;
        long now = System.nanoTime();
        double elapsed = (now - lastStatsNanos) / 1e9;
        if (elapsed >= 5.0) {
            double fps = frameCount / elapsed;
            double corruptionRate = (corruptedCount * 100.0) / Math.max(1, frameCount);
            LOG.info(String.format("[%s] Stats: %.1f FPS, %.1f%% corrupted (%d/%d)",
                    name, fps, corruptionRate, corruptedCount, frameCount));
            frameCount = 0;
            corruptedCount = 0;
            lastStatsNanos = now;
        }
    }

    @Override
    public void close() {
        active = false;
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
