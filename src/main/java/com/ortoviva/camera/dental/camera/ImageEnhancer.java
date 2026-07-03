package com.ortoviva.camera.dental.camera;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.ConvolveOp;
import java.awt.image.DataBufferByte;
import java.awt.image.Kernel;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Async image enhancement pipeline running on a dedicated worker thread.
 *
 * <p>Pulls the latest raw frame from an atomic slot, runs a configurable filter
 * chain, and delivers the enhanced {@link BufferedImage} to a callback. The
 * pipeline is decoupled from the USB spin loop so filter cost never affects
 * stream FPS; at most one frame of display latency is introduced.</p>
 *
 * <p>Filters (all JDK, no third-party deps):</p>
 * <ol>
 *   <li><b>Gray-world auto white balance</b> — corrects the blue LED cast
 *       typical of endoscope images. Per-frame gain computation with EMA
 *       smoothing to prevent flicker on near-monochrome scenes.</li>
 *   <li><b>Percentile histogram stretch</b> — clips at the 1st/99th percentile
 *       per channel and rescales to full range. Fixes washed-out contrast.</li>
 *   <li><b>Unsharp mask</b> — 3×3 convolution kernel restoring edge crispness
 *       lost to JPEG compression. Strength is user-tunable.</li>
 *   <li><b>Temporal IIR blend</b> — {@code out = α·curr + (1-α)·prev} per
 *       pixel. Smooths temporal noise/flicker. α = 1 - denoiseStrength.</li>
 *   <li><b>Vignette correction</b> — radial brightness falloff from centre to
 *       corners. Strength 0 = off, 1 = strong correction.</li>
 *   <li><b>Saturation boost</b> — multiplies (pixel - gray) by a gain factor.
 *       1 = neutral, &gt;1 = more saturated, &lt;1 = desaturated.</li>
 * </ol>
 *
 * <p>WB and contrast are fused into a single per-pixel pass via a composed
 * 3-channel LUT, so the combined cost is one table lookup per channel per
 * pixel. Total pipeline cost at 640×480 is ~6 ms on a modern x86 CPU.</p>
 */
public final class ImageEnhancer implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(ImageEnhancer.class.getName());

    static final float WB_EMA_ALPHA   = 0.8f;
    static final float WB_GAIN_MIN    = 0.5f;
    static final float WB_GAIN_MAX    = 2.0f;
    static final float CONTRAST_LOW   = 0.01f;
    static final float CONTRAST_HIGH  = 0.99f;
    static final int   SAMPLE_STRIDE  = 4;
    static final float GAMMA          = 0.85f;
    static final float UPSCALE_FACTOR = 2.0f;

    /** Enhancement configuration. */
    public record Config(boolean enabled, boolean wb, boolean contrast,
                         float sharpen, float denoise) {
        public static final Config OFF = new Config(false, false, false, 0f, 0f);
        public static final Config DEFAULT = new Config(true, true, true, 0.5f, 0.3f);

        public Config {
            sharpen = Math.max(0f, Math.min(1f, sharpen));
            denoise = Math.max(0f, Math.min(0.9f, denoise));
        }
    }

    private static final int[] IDENTITY_LUT = buildIdentityLut();

    private static int[] buildIdentityLut() {
        int[] lut = new int[256];
        for (int i = 0; i < 256; i++) lut[i] = i;
        return lut;
    }

    private final AtomicReference<BufferedImage> pending = new AtomicReference<>();
    private final Consumer<BufferedImage> onEnhanced;

    private volatile boolean wbEnabled;
    private volatile boolean contrastEnabled;
    private volatile boolean sharpenEnabled;
    private volatile float sharpenStrength;
    private volatile boolean denoiseEnabled;
    private volatile float blendAlpha;          // 1 = no blend, <1 = IIR with prev
    private volatile float vignetteStrength;    // 0 = off
    private volatile float saturationGain = 1f; // 1 = neutral

    private volatile boolean running = true;
    private final Thread worker;

    private BufferedImage prevFrame;
    private float wbGainR = 1f, wbGainG = 1f, wbGainB = 1f;

    public ImageEnhancer(Config cfg, Consumer<BufferedImage> onEnhanced) {
        this.wbEnabled = cfg.wb();
        this.contrastEnabled = cfg.contrast();
        this.sharpenEnabled = cfg.sharpen() > 0f;
        this.sharpenStrength = cfg.sharpen();
        this.denoiseEnabled = cfg.denoise() > 0f;
        this.blendAlpha = 1f - cfg.denoise();
        this.onEnhanced = onEnhanced;
        this.worker = new Thread(this::runLoop, "image-enhancer");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    /** Drop a frame into the processing slot. The latest submitted frame wins. */
    public void submit(BufferedImage img) {
        pending.set(img);
    }

    // ---- Runtime filter toggles ----

    public void setWbEnabled(boolean v)               { this.wbEnabled = v; }
    public void setContrastEnabled(boolean v)          { this.contrastEnabled = v; }
    public void setSharpenEnabled(boolean v)           { this.sharpenEnabled = v; }
    public void setDenoiseEnabled(boolean v)           { this.denoiseEnabled = v; }

    public void setSharpenStrength(float s)            { this.sharpenStrength = Math.max(0f, Math.min(1f, s)); }
    public void setDenoiseStrength(float d)            { this.blendAlpha = 1f - Math.max(0f, Math.min(0.9f, d)); }
    public void setVignetteStrength(float s)           { this.vignetteStrength = Math.max(0f, Math.min(1f, s)); }
    public void setSaturationGain(float g)             { this.saturationGain = Math.max(0.5f, Math.min(2f, g)); }

    private void runLoop() {
        while (running) {
            BufferedImage img = pending.getAndSet(null);
            if (img == null) {
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    break;
                }
                continue;
            }
            try {
                BufferedImage enhanced = enhance(img);
                onEnhanced.accept(enhanced);
            } catch (Exception e) {
                LOG.log(Level.WARNING, "Enhancement failed: " + e.getMessage(), e);
            }
        }
    }

    private BufferedImage enhance(BufferedImage src) {
        BufferedImage work = ensureBgr(src);
        if (wbEnabled || contrastEnabled) work = applyWbAndContrast(work);
        if (sharpenEnabled && sharpenStrength > 0f) work = applyUnsharp(work);
        if (denoiseEnabled && blendAlpha < 1f) work = applyTemporalBlend(work);
        if (vignetteStrength > 0f) work = applyVignette(work);
        if (saturationGain != 1f) work = applySaturation(work);
        return upscale(work, UPSCALE_FACTOR);
    }

    private static BufferedImage upscale(BufferedImage src, float factor) {
        int w = Math.round(src.getWidth() * factor);
        int h = Math.round(src.getHeight() * factor);
        if (w == src.getWidth() && h == src.getHeight()) return src;
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(src, 0, 0, w, h, null);
        g.dispose();
        return out;
    }

    private static BufferedImage ensureBgr(BufferedImage src) {
        if (src.getType() == BufferedImage.TYPE_3BYTE_BGR) return src;
        BufferedImage out = new BufferedImage(
                src.getWidth(), src.getHeight(), BufferedImage.TYPE_3BYTE_BGR);
        Graphics2D g = out.createGraphics();
        try {
            g.drawImage(src, 0, 0, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    /**
     * Combined gray-world white balance + percentile contrast stretch, fused
     * into a single per-pixel LUT pass. WB gains are EMA-smoothed across
     * frames to avoid temporal flicker.
     */
    private BufferedImage applyWbAndContrast(BufferedImage src) {
        int w = src.getWidth(), h = src.getHeight();
        byte[] srcPx = ((DataBufferByte) src.getRaster().getDataBuffer()).getData();

        long sumB = 0, sumG = 0, sumR = 0, count = 0;
        int[] histB = new int[256], histG = new int[256], histR = new int[256];

        for (int y = 0; y < h; y += SAMPLE_STRIDE) {
            int rowStart = y * w * 3;
            for (int x = 0; x < w; x += SAMPLE_STRIDE) {
                int idx = rowStart + x * 3;
                int b = srcPx[idx] & 0xFF;
                int g = srcPx[idx + 1] & 0xFF;
                int r = srcPx[idx + 2] & 0xFF;
                sumB += b; sumG += g; sumR += r;
                histB[b]++; histG[g]++; histR[r]++;
                count++;
            }
        }

        if (wbEnabled && count > 0) {
            float meanB = sumB / (float) count;
            float meanG = sumG / (float) count;
            float meanR = sumR / (float) count;
            float gray = (meanB + meanG + meanR) / 3f;
            wbGainR = WB_EMA_ALPHA * wbGainR + (1 - WB_EMA_ALPHA) * clampGain(gray / meanR);
            wbGainG = WB_EMA_ALPHA * wbGainG + (1 - WB_EMA_ALPHA) * clampGain(gray / meanG);
            wbGainB = WB_EMA_ALPHA * wbGainB + (1 - WB_EMA_ALPHA) * clampGain(gray / meanB);
        }

        int[] lutB, lutG, lutR;
        if (contrastEnabled) {
            lutB = buildContrastLut(histB, count);
            lutG = buildContrastLut(histG, count);
            lutR = buildContrastLut(histR, count);
        } else {
            lutB = lutG = lutR = IDENTITY_LUT;
        }

        byte[][] combined = new byte[3][256];
        for (int i = 0; i < 256; i++) {
            int idxB = clamp((int) (i * wbGainB));
            int idxG = clamp((int) (i * wbGainG));
            int idxR = clamp((int) (i * wbGainR));
            int valB = lutB[idxB] & 0xFF;
            int valG = lutG[idxG] & 0xFF;
            int valR = lutR[idxR] & 0xFF;
            combined[0][i] = (byte) clamp(
                    (int) (255.0 * Math.pow(valB / 255.0, 1.0 / GAMMA)));
            combined[1][i] = (byte) clamp(
                    (int) (255.0 * Math.pow(valG / 255.0, 1.0 / GAMMA)));
            combined[2][i] = (byte) clamp(
                    (int) (255.0 * Math.pow(valR / 255.0, 1.0 / GAMMA)));
        }

        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        byte[] outPx = ((DataBufferByte) out.getRaster().getDataBuffer()).getData();
        for (int i = 0; i < srcPx.length; i += 3) {
            outPx[i]     = combined[0][srcPx[i] & 0xFF];
            outPx[i + 1] = combined[1][srcPx[i + 1] & 0xFF];
            outPx[i + 2] = combined[2][srcPx[i + 2] & 0xFF];
        }
        return out;
    }

    private BufferedImage applyUnsharp(BufferedImage src) {
        float s = sharpenStrength;
        float center = 1f + 4f * s;
        float[] kernelData = {
                0, -s, 0,
                -s, center, -s,
                0, -s, 0
        };
        ConvolveOp op = new ConvolveOp(
                new Kernel(3, 3, kernelData), ConvolveOp.EDGE_NO_OP, null);
        return op.filter(src, null);
    }

    private BufferedImage applyTemporalBlend(BufferedImage src) {
        int w = src.getWidth(), h = src.getHeight();
        byte[] srcPx = ((DataBufferByte) src.getRaster().getDataBuffer()).getData();

        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        byte[] outPx = ((DataBufferByte) out.getRaster().getDataBuffer()).getData();

        if (prevFrame == null || prevFrame.getWidth() != w || prevFrame.getHeight() != h) {
            System.arraycopy(srcPx, 0, outPx, 0, srcPx.length);
        } else {
            byte[] prevPx = ((DataBufferByte) prevFrame.getRaster().getDataBuffer()).getData();
            float a = blendAlpha;
            float b = 1f - a;
            for (int i = 0; i < srcPx.length; i++) {
                int curr = srcPx[i] & 0xFF;
                int prev = prevPx[i] & 0xFF;
                outPx[i] = (byte) (a * curr + b * prev);
            }
        }
        prevFrame = out;
        return out;
    }

    private BufferedImage applyVignette(BufferedImage src) {
        int w = src.getWidth(), h = src.getHeight();
        byte[] px = ((DataBufferByte) src.getRaster().getDataBuffer()).getData();
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        byte[] outPx = ((DataBufferByte) out.getRaster().getDataBuffer()).getData();
        float cx = (w - 1) / 2f, cy = (h - 1) / 2f;
        float invMaxDistSq = 1f / (cx * cx + cy * cy);
        float strength = vignetteStrength;
        int idx = 0;
        for (int y = 0; y < h; y++) {
            float dy = y - cy;
            for (int x = 0; x < w; x++) {
                float dx = x - cx;
                float scale = 1f - strength * (dx * dx + dy * dy) * invMaxDistSq;
                scale = Math.max(0f, scale);
                outPx[idx]     = (byte) ((px[idx] & 0xFF) * scale);
                outPx[idx + 1] = (byte) ((px[idx + 1] & 0xFF) * scale);
                outPx[idx + 2] = (byte) ((px[idx + 2] & 0xFF) * scale);
                idx += 3;
            }
        }
        return out;
    }

    private BufferedImage applySaturation(BufferedImage src) {
        int w = src.getWidth(), h = src.getHeight();
        byte[] px = ((DataBufferByte) src.getRaster().getDataBuffer()).getData();
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        byte[] outPx = ((DataBufferByte) out.getRaster().getDataBuffer()).getData();
        float gain = saturationGain;
        for (int i = 0; i < px.length; i += 3) {
            int b = px[i] & 0xFF;
            int g = px[i + 1] & 0xFF;
            int r = px[i + 2] & 0xFF;
            int gray = (r * 299 + g * 587 + b * 114 + 500) / 1000;
            outPx[i]     = (byte) clamp((int) (gray + gain * (b - gray)));
            outPx[i + 1] = (byte) clamp((int) (gray + gain * (g - gray)));
            outPx[i + 2] = (byte) clamp((int) (gray + gain * (r - gray)));
        }
        return out;
    }

    private static int[] buildContrastLut(int[] hist, long total) {
        if (total == 0) return IDENTITY_LUT;
        long lowThresh = (long) (total * CONTRAST_LOW);
        long highThresh = (long) (total * CONTRAST_HIGH);
        long cum = 0;
        int pLow = 0, pHigh = 255;
        for (int i = 0; i < 256; i++) {
            cum += hist[i];
            if (cum >= lowThresh) { pLow = i; break; }
        }
        cum = 0;
        for (int i = 0; i < 256; i++) {
            cum += hist[i];
            if (cum >= highThresh) { pHigh = i; break; }
        }
        int range = pHigh - pLow;
        if (range <= 0) return IDENTITY_LUT;
        int[] lut = new int[256];
        for (int i = 0; i < 256; i++) {
            if (i <= pLow) lut[i] = 0;
            else if (i >= pHigh) lut[i] = 255;
            else lut[i] = (int) (((long) (i - pLow) * 255) / range);
        }
        return lut;
    }

    private static float clampGain(float g) {
        return Math.max(WB_GAIN_MIN, Math.min(WB_GAIN_MAX, g));
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }

    @Override
    public void close() {
        running = false;
        worker.interrupt();
        try {
            worker.join(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
