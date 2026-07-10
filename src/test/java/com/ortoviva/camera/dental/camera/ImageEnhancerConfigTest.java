package com.ortoviva.camera.dental.camera;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ImageEnhancerConfigTest {

    @Test
    void defaults() {
        var cfg = ImageEnhancer.Config.DEFAULT;
        assertTrue(cfg.enabled());
        assertTrue(cfg.wb());
        assertTrue(cfg.contrast());
        assertEquals(0.5f, cfg.sharpen());
        assertEquals(0.3f, cfg.denoise());
        assertEquals(1.0f, cfg.upscale());
        assertEquals(ImageEnhancer.UPSCALE_BICUBIC, cfg.upscaleQuality());
    }

    @Test
    void offDisablesAll() {
        var cfg = ImageEnhancer.Config.OFF;
        assertFalse(cfg.enabled());
        assertFalse(cfg.wb());
        assertFalse(cfg.contrast());
        assertEquals(0f, cfg.sharpen());
        assertEquals(0f, cfg.denoise());
        assertEquals(1.0f, cfg.upscale());
    }

    @Test
    void clampsSharpen() {
        assertEquals(0f, new ImageEnhancer.Config(true, true, true, -1f, 0f).sharpen());
        assertEquals(1f, new ImageEnhancer.Config(true, true, true, 2f, 0f).sharpen());
        assertEquals(0.5f, new ImageEnhancer.Config(true, true, true, 0.5f, 0f).sharpen());
    }

    @Test
    void clampsDenoise() {
        assertEquals(0f, new ImageEnhancer.Config(true, true, true, 0f, -0.5f).denoise());
        assertEquals(0.9f, new ImageEnhancer.Config(true, true, true, 0f, 1.5f).denoise());
        assertEquals(0.3f, new ImageEnhancer.Config(true, true, true, 0f, 0.3f).denoise());
    }

    @Test
    void clampsUpscale() {
        var cfg = new ImageEnhancer.Config(true, true, true, 0.5f, 0.3f, 0.5f, 0);
        assertEquals(1.0f, cfg.upscale());
        var cfg2 = new ImageEnhancer.Config(true, true, true, 0.5f, 0.3f, 8.0f, 0);
        assertEquals(4.0f, cfg2.upscale());
    }

    @Test
    void clampsUpscaleQuality() {
        var cfg = new ImageEnhancer.Config(true, true, true, 0.5f, 0.3f, 1.0f, 5);
        assertEquals(ImageEnhancer.UPSCALE_BICUBIC, cfg.upscaleQuality());
    }

    @Test
    void fiveArgConstructorDefaultsUpscale() {
        var cfg = new ImageEnhancer.Config(true, true, true, 0.5f, 0.3f);
        assertEquals(1.0f, cfg.upscale());
        assertEquals(ImageEnhancer.UPSCALE_BICUBIC, cfg.upscaleQuality());
    }
}
