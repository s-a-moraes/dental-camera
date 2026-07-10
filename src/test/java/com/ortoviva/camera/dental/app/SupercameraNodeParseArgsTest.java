package com.ortoviva.camera.dental.app;

import org.junit.jupiter.api.Test;
import java.nio.file.Paths;
import static org.junit.jupiter.api.Assertions.*;

class SupercameraNodeParseArgsTest {

    @Test
    void defaults() {
        var cfg = SupercameraNode.parseArgs(new String[0]);
        assertFalse(cfg.help());
        assertEquals(0, cfg.bus());
        assertEquals(0, cfg.device());
        assertEquals("cam", cfg.cameraName());
        assertEquals(8080, cfg.httpPort());
        assertTrue(cfg.saveOnButton());
        assertEquals(Paths.get("captures"), cfg.outputDir());
        assertTrue(cfg.enhance().enabled());
        assertEquals(1.0f, cfg.upscale());
        assertEquals(0, cfg.upscaleQuality());
    }

    @Test
    void helpFlag() {
        assertTrue(SupercameraNode.parseArgs(new String[]{"--help"}).help());
        assertTrue(SupercameraNode.parseArgs(new String[]{"-h"}).help());
    }

    @Test
    void integerFlags() {
        var cfg = SupercameraNode.parseArgs(new String[]{
                "--bus=3", "--device=7", "--http-port=9090"
        });
        assertEquals(3, cfg.bus());
        assertEquals(7, cfg.device());
        assertEquals(9090, cfg.httpPort());
    }

    @Test
    void booleanFlags() {
        var cfg = SupercameraNode.parseArgs(new String[]{
                "--save-on-button=false", "--enhance=false"
        });
        assertFalse(cfg.saveOnButton());
        assertFalse(cfg.enhance().enabled());
    }

    @Test
    void stringFlags() {
        var cfg = SupercameraNode.parseArgs(new String[]{
                "--camera-name=test-cam", "--output-dir=/tmp/captures"
        });
        assertEquals("test-cam", cfg.cameraName());
        assertEquals(Paths.get("/tmp/captures"), cfg.outputDir());
    }

    @Test
    void enhanceSubFlags() {
        var cfg = SupercameraNode.parseArgs(new String[]{
                "--wb=false", "--contrast=false", "--sharpen=0.8", "--denoise=0.1"
        });
        assertTrue(cfg.enhance().enabled());
        assertFalse(cfg.enhance().wb());
        assertFalse(cfg.enhance().contrast());
        assertEquals(0.8f, cfg.enhance().sharpen());
        assertEquals(0.1f, cfg.enhance().denoise());
    }

    @Test
    void enhanceDisabledIgnoresSubFlags() {
        var cfg = SupercameraNode.parseArgs(new String[]{
                "--enhance=false", "--wb=true", "--sharpen=0.9"
        });
        assertFalse(cfg.enhance().enabled());
    }

    @Test
    void upscaleFlags() {
        var cfg = SupercameraNode.parseArgs(new String[]{
                "--upscale=2.0", "--upscale-quality=bilinear"
        });
        assertEquals(2.0f, cfg.upscale());
        assertEquals(1, cfg.upscaleQuality());
        assertEquals(2.0f, cfg.enhance().upscale());
        assertEquals(1, cfg.enhance().upscaleQuality());
    }

    @Test
    void upscaleQualityNearest() {
        var cfg = SupercameraNode.parseArgs(new String[]{
                "--upscale-quality=nearest"
        });
        assertEquals(2, cfg.upscaleQuality());
    }

    @Test
    void upscaleQualityInvalidDefaultsToBicubic() {
        var cfg = SupercameraNode.parseArgs(new String[]{
                "--upscale-quality=foo"
        });
        assertEquals(0, cfg.upscaleQuality());
    }
}
