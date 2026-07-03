package com.ortoviva.camera.dental.device;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class UppCameraValidationTest {

    @Test
    void validMinimalJpeg() {
        byte[] minimal = createMinimalJpeg();
        assertTrue(new UppCamera(null).validateFrameBuffer(minimal));
    }

    @Test
    void tooShort() {
        assertFalse(new UppCamera(null).validateFrameBuffer(new byte[100]));
        assertFalse(new UppCamera(null).validateFrameBuffer(new byte[1023]));
    }

    @Test
    void missingSoi() {
        byte[] b = createMinimalJpeg();
        b[0] = 0;
        assertFalse(new UppCamera(null).validateFrameBuffer(b));
    }

    @Test
    void missingEoi() {
        byte[] b = createMinimalJpeg();
        b[b.length - 2] = 0;
        assertFalse(new UppCamera(null).validateFrameBuffer(b));
    }

    @Test
    void badMarker() {
        byte[] b = createMinimalJpeg();
        b[2] = (byte) 0xFF;
        b[3] = (byte) 0x01;
        assertTrue(new UppCamera(null).validateFrameBuffer(b));
    }

    private static byte[] createMinimalJpeg() {
        byte[] b = new byte[1050];
        b[0] = (byte) 0xFF; b[1] = (byte) 0xD8;
        b[2] = (byte) 0xFF; b[3] = (byte) 0xE0;
        b[4] = 0; b[5] = 4;
        b[6] = 0; b[7] = 0;
        b[b.length - 2] = (byte) 0xFF; b[b.length - 1] = (byte) 0xD9;
        return b;
    }
}
