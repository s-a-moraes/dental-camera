package com.ortoviva.camera.dental.device;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.Consumer;

/**
 * UPP frame parser / JPEG reassembler.
 *
 * <p>Java port of the C++ {@code UPPCamera} class. The device streams a series
 * of bulk transfers, each prefixed by a 5-byte USB header and a 7-byte camera
 * header (the latter contains a packed bitfield). Payload bytes for a single
 * JPEG image are spread across multiple transfers that share a frame id (FID);
 * when the FID changes the accumulated buffer is validated and emitted.</p>
 *
 * <p>The C++ version uses {@code [[gnu::packed]]} structs plus
 * {@code reinterpret_cast} on the raw buffer. Java has no packed structs, so
 * offsets are read explicitly from a little-endian {@link ByteBuffer}. This is
 * more verbose but free of alignment/undefined-behavior concerns.</p>
 */
public final class UppCamera {

    // struct upp_usb_frame_t (5 bytes, packed): magic(u16) cid(u8) length(u16)
    static final int USB_FRAME_SIZE = 5;
    // struct upp_cam_frame_t (7 bytes, packed):
    //   fid(u8) cam_num(u8) flags(u8)[has_g:1, button_press:1, other:6] g_sensor(u32)
    static final int CAM_FRAME_SIZE = 7;

    private static final int USB_MAGIC = 0xBBAA;
    private static final int USB_CID = 7;
    private static final int MAX_BAD_FRAMES = 3;

    private final Consumer<byte[]> picCallback;
    private final Runnable onButtonPress;   // nullable; fired on hardware button rising edge

    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(65536);
    private int lastHeaderFid;          // fid of the frame currently being assembled
    private int lastFid;                // previous frame's fid, for sequence check
    private boolean haveLastFid = false;
    private boolean bufferValid = false;
    private int consecutiveBad = 0;

    // Hardware-button debounce state. Mirrors DataProcessor.java:
    // the UPP header exposes bit 1 of the flags byte as button_press; we fire
    // only on the UP->DOWN transition (rising edge) and re-arm on release, so a
    // single physical press yields exactly one onButtonPress callback.
    private boolean isHardwareButtonDown = false;

    public UppCamera(Consumer<byte[]> picCallback) {
        this(picCallback, null);
    }

    public UppCamera(Consumer<byte[]> picCallback, Runnable onButtonPress) {
        this.picCallback = picCallback;
        this.onButtonPress = onButtonPress;
    }

    public void handleUppFrame(byte[] data) {
        // 1. Parse and validate USB + camera headers
        Headers h = parseHeaders(data);
        if (h == null) return;

        // 2. Handle hardware button rising-edge debounce
        handleButtonDebounce(h.buttonPress);

        // 3. Discard frames from invalid cameras or with unexpected flags
        if (h.isInvalid()) {
            discardBuffer();
            return;
        }

        // 4. Emit completed frame when FID rolls over
        emitCompletedFrameOnBoundary(h.fid);

        // 5. Start accumulating a new frame if buffer is empty
        startNewFrame(h);

        // 6. Append payload bytes to the current accumulation buffer
        accumulatePayload(data, h.camOff);
    }

    /** Parsed USB + camera header fields from a raw UPP frame. */
    private static record Headers(int fid, int camNum, boolean buttonPress, int other, int camOff) {
        boolean isInvalid() { return camNum >= 2 || other != 0; }
    }

    private static Headers parseHeaders(byte[] data) {
        if (data.length < USB_FRAME_SIZE + CAM_FRAME_SIZE) return null;
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int magic = bb.getShort(0) & 0xFFFF;
        int cid = bb.get(2) & 0xFF;
        if (magic != USB_MAGIC || cid != USB_CID) return null;
        int camOff = USB_FRAME_SIZE;
        int fid = bb.get(camOff) & 0xFF;
        int camNum = bb.get(camOff + 1) & 0xFF;
        int flags = bb.get(camOff + 2) & 0xFF;
        boolean buttonPress = (flags & 0x02) != 0;
        int other = (flags >>> 2) & 0x3F;
        return new Headers(fid, camNum, buttonPress, other, camOff);
    }

    // g_sensor (4 bytes at camOff+3) is not used by the upstream logic.

    /**
     * Rising-edge debounce, identical semantics to DataProcessor.java:119.
     * Fires on the UP->DOWN transition; re-arms when the button reads 0 again.
     */
    private void handleButtonDebounce(boolean buttonPress) {
        if (buttonPress && !isHardwareButtonDown) {
            isHardwareButtonDown = true;
            if (onButtonPress != null) onButtonPress.run();
        } else if (!buttonPress) {
            isHardwareButtonDown = false;
        }
    }

    private void discardBuffer() {
        bufferValid = false;
        buffer.reset();
        consecutiveBad++;
    }

    /** Emit the previously-assembled frame when the FID changes. */
    private void emitCompletedFrameOnBoundary(int fid) {
        if (buffer.size() == 0 || fid == lastHeaderFid) return;
        byte[] assembled = buffer.toByteArray();
        if (bufferValid && validateFrameBuffer(assembled)) {
            picCallback.accept(assembled);
            consecutiveBad = 0;
        } else {
            consecutiveBad++;
            if (consecutiveBad >= MAX_BAD_FRAMES) {
                bufferValid = false;
            }
        }
        buffer.reset();
    }

    /** Initialise buffer for a new frame, including FID sequence validation. */
    private void startNewFrame(Headers h) {
        if (buffer.size() != 0) return;
        lastHeaderFid = h.fid;
        bufferValid = !h.isInvalid();
        // Sequence check. (C++ uses last_fid_ != 0 as the "have" guard; a boolean
        // is strictly more correct since FID 0 is a legitimate value.)
        if (haveLastFid && ((lastFid + 1) % 256 != h.fid)) {
            bufferValid = false;
        }
        lastFid = h.fid;
        haveLastFid = true;
    }

    private void accumulatePayload(byte[] data, int camOff) {
        if (!bufferValid) return;
        int payloadOff = camOff + CAM_FRAME_SIZE;
        int payloadLen = data.length - payloadOff;
        if (payloadLen > 0) {
            buffer.write(data, payloadOff, payloadLen);
        }
    }

    /**
     * Validate an assembled JPEG buffer: minimum size, SOI/EOI markers and a
     * structural marker scan. Port of {@code validate_frame_buffer}.
     * Package-private for testing (see UppCameraValidationTest).
     */
    boolean validateFrameBuffer(byte[] b) {
        if (b.length < 1024) return false;
        if (b.length < 4
                || (b[0] & 0xFF) != 0xFF || (b[1] & 0xFF) != 0xD8
                || (b[b.length - 2] & 0xFF) != 0xFF || (b[b.length - 1] & 0xFF) != 0xD9) {
            return false;
        }

        boolean foundSoi = false;
        boolean foundEoi = false;
        int i = 0;

        if (i < b.length - 1 && (b[i] & 0xFF) == 0xFF && (b[i + 1] & 0xFF) == 0xD8) {
            foundSoi = true;
            i += 2;
        }
        if (!foundSoi) return false;

        while (i < b.length - 1) {
            if ((b[i] & 0xFF) != 0xFF) {
                i++;
                continue;
            }
            // Skip 0xFF padding.
            while (i < b.length && (b[i] & 0xFF) == 0xFF) i++;
            if (i >= b.length) break;

            int marker = b[i] & 0xFF;
            if (marker == 0xD9) {
                foundEoi = true;
                break;
            }

            // Markers that carry a 2-byte length field: skip the segment.
            if ((marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8)
                    || (marker >= 0xDB && marker <= 0xFE)) {
                if (i + 2 >= b.length) break;
                int length = ((b[i + 1] & 0xFF) << 8) | (b[i + 2] & 0xFF);
                i += length + 2;
            } else {
                i++;
            }
        }

        return foundSoi && foundEoi;
    }

}
