package com.ortoviva.camera.dental.device;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.usb4java.Context;
import org.usb4java.Device;
import org.usb4java.DeviceDescriptor;
import org.usb4java.DeviceHandle;
import org.usb4java.DeviceList;
import org.usb4java.LibUsb;

/**
 * USB transport for the Fantronics "supercamera" endoscope.
 *
 * <p>Java port of the C++ {@code UsbSupercamera} class. Wraps usb4java (libusb
 * JNI binding) and exposes a callback-based frame reader. One bulk IN endpoint
 * streams raw UPP frames; two bulk OUT writes start streaming at construction
 * time. Implements {@link AutoCloseable} so the libusb handle and context are
 * released deterministically (replacing the C++ destructor / {@code unique_ptr}
 * RAII).</p>
 */
public final class UsbSupercamera implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(UsbSupercamera.class.getName());

    static final short USB_VENDOR_ID  = 0x2CE3;
    static final short USB_PRODUCT_ID = 0x3828;

    static final int INTERFACE_A_NUMBER = 0;
    static final int INTERFACE_B_NUMBER = 1;
    static final int INTERFACE_B_ALTERNATE_SETTING = 1;

    static final byte ENDPOINT_1 = 1;
    static final byte ENDPOINT_2 = 2;

    static final long USB_TIMEOUT_MS = 1000L;
    static final int  READ_BUFFER_SIZE = 0x1000;

    private final Context ctx = new Context();
    private DeviceHandle handle;
    private String devicePath = "";
    private int busNumber;
    private int deviceAddress;

    // usb4java requires direct buffers for transfers; reused per read.
    // Only accessed from the USB spin thread (UsbSupercamera.update), so no
    // synchronisation is needed. Keep single-threaded if refactoring.
    private final ByteBuffer readBuffer = ByteBuffer.allocateDirect(READ_BUFFER_SIZE);
    private final IntBuffer transferred = IntBuffer.allocate(1);

    private final List<Consumer<byte[]>> handlers = new ArrayList<>();
    private boolean ctxInited = false;

    public UsbSupercamera(int busNum, int devAddr) {
        openWithRetry(busNum, devAddr);

        // Sequence to start streaming (matches the C++ constructor).
        usbWrite(ENDPOINT_2, new byte[] {
                (byte) 0xFF, (byte) 0x55, (byte) 0xFF, (byte) 0x55, (byte) 0xEE, (byte) 0x10
        });
        usbWrite(ENDPOINT_1, new byte[] {
                (byte) 0xBB, (byte) 0xAA, 5, 0, 0
        });
    }

    /**
     * Open the device, reset it, and claim interfaces, with a bounded retry to
     * absorb transient "device busy"/re-enumeration states right after a prior
     * process released the device. {@code libusb_reset_device} can return
     * {@code ERROR_NOT_FOUND} when the device re-enumerates to a new address;
     * per the libusb docs the handle is then invalid and must be re-opened. The
     * C++ original ignores that return value (a latent bug); this version
     * handles it.
     */
    private void openWithRetry(int busNum, int devAddr) {
        IllegalStateException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                openDevice(busNum, devAddr);
                int reset = LibUsb.resetDevice(handle);
                if (reset == LibUsb.ERROR_NOT_FOUND) {
                    LibUsb.close(handle);
                    handle = null;
                    openDevice(busNum, devAddr);
                }
                check(LibUsb.claimInterface(handle, INTERFACE_A_NUMBER), "claim interface A");
                check(LibUsb.claimInterface(handle, INTERFACE_B_NUMBER), "claim interface B");
                check(LibUsb.setInterfaceAltSetting(handle, INTERFACE_B_NUMBER,
                        INTERFACE_B_ALTERNATE_SETTING), "set interface alt setting");
                return;
            } catch (IllegalStateException e) {
                last = e;
                if (handle != null) {
                    try { LibUsb.close(handle); } catch (Exception ignored) { }
                    handle = null;
                }
                LOG.log(Level.WARNING, "USB open attempt {0} failed: {1}",
                        new Object[] { attempt + 1, e.getMessage() });
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted during USB open", ie);
                }
            }
        }
        throw last;
    }

    private void openDevice(int busNum, int devAddr) {
        ensureCtx();
        if (busNum != 0 && devAddr != 0) {
            openByBusAddress(busNum & 0xFF, devAddr & 0xFF);
        } else {
            openByVidPid();
        }
    }

    private void ensureCtx() {
        if (ctxInited) return;
        int rc = LibUsb.init(ctx);
        if (rc != LibUsb.SUCCESS) {
            throw new IllegalStateException("libusb_init failed: " + LibUsb.strError(rc));
        }
        ctxInited = true;
    }

    private void openByVidPid() {
        this.handle = LibUsb.openDeviceWithVidPid(ctx, USB_VENDOR_ID, USB_PRODUCT_ID);
        if (handle == null) {
            throw new IllegalStateException(
                    "No USB device with VID 0x2CE3 PID 0x3828 found");
        }
        Device dev = LibUsb.getDevice(handle);
        this.busNumber = LibUsb.getBusNumber(dev) & 0xFF;
        this.deviceAddress = LibUsb.getDeviceAddress(dev) & 0xFF;
        this.devicePath = String.format("bus-%03d-dev-%03d", busNumber, deviceAddress);
    }

    private void openByBusAddress(int busNum, int devAddr) {
        DeviceList devs = new DeviceList();
        int cnt = LibUsb.getDeviceList(ctx, devs);
        if (cnt < 0) {
            throw new IllegalStateException("getDeviceList failed: " + LibUsb.strError(cnt));
        }
        try {
            for (Device dev : devs) {
                if ((LibUsb.getBusNumber(dev) & 0xFF) == busNum
                        && (LibUsb.getDeviceAddress(dev) & 0xFF) == devAddr) {
                    DeviceHandle h = new DeviceHandle();
                    if (LibUsb.open(dev, h) == LibUsb.SUCCESS) {
                        this.handle = h;
                        this.busNumber = busNum;
                        this.deviceAddress = devAddr;
                        this.devicePath = String.format("bus-%03d-dev-%03d", busNum, devAddr);
                    }
                    break;
                }
            }
        } finally {
            LibUsb.freeDeviceList(devs, true);
        }
        if (handle == null) {
            throw new IllegalStateException(
                    "No USB device at bus " + busNum + " addr " + devAddr);
        }
    }

    private static void check(int rc, String what) {
        if (rc != LibUsb.SUCCESS) {
            throw new IllegalStateException(what + " failed: " + LibUsb.strError(rc));
        }
    }

    private byte[] usbRead(byte endpoint) {
        readBuffer.clear();
        transferred.clear();
        int rc = LibUsb.bulkTransfer(handle, (byte) (LibUsb.ENDPOINT_IN | endpoint),
                readBuffer, transferred, USB_TIMEOUT_MS);
        if (rc != LibUsb.SUCCESS) {
            LOG.log(Level.FINE, "usbRead ep {0} failed: {1}",
                    new Object[] { endpoint, LibUsb.strError(rc) });
            return null;
        }
        int n = transferred.get(0);
        if (n <= 0) return null;
        byte[] out = new byte[n];
        readBuffer.limit(n);
        readBuffer.position(0);
        readBuffer.get(out, 0, n);
        return out;
    }

    private void usbWrite(byte endpoint, byte[] data) {
        ByteBuffer buf = ByteBuffer.allocateDirect(data.length);
        buf.put(data);
        buf.flip();
        transferred.clear();
        int rc = LibUsb.bulkTransfer(handle, (byte) (LibUsb.ENDPOINT_OUT | endpoint),
                buf, transferred, USB_TIMEOUT_MS);
        if (rc != LibUsb.SUCCESS) {
            LOG.log(Level.WARNING, "usbWrite ep {0} failed: {1}",
                    new Object[] { endpoint, LibUsb.strError(rc) });
        }
    }

    /** Read one bulk frame and dispatch to all registered handlers. Returns true if a frame was read. */
    public boolean update() {
        byte[] data = usbRead(ENDPOINT_1);
        if (data == null || data.length == 0) return false;
        for (Consumer<byte[]> h : handlers) {
            h.accept(data);
        }
        return true;
    }

    public void addHandler(Consumer<byte[]> handler) {
        handlers.add(handler);
    }

    public void clearHandlers() {
        handlers.clear();
    }

    public String getDevicePath()    { return devicePath; }
    public int getBusNumber()        { return busNumber; }
    public int getDeviceAddress()    { return deviceAddress; }

    /**
     * Block until at least one endoscope appears on the USB bus. Polls every
     * {@code pollIntervalMs} milliseconds. Returns the {@code [bus, address]}
     * of the first device found, or {@code null} if the calling thread is
     * interrupted.
     */
    public static int[] waitForDevice(long pollIntervalMs) {
        while (!Thread.currentThread().isInterrupted()) {
            List<int[]> devices = listDevices();
            if (!devices.isEmpty()) return devices.get(0);
            try {
                Thread.sleep(pollIntervalMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /** Enumerate all plugged endoscopes (by VID/PID), returning {@code [bus, address]} pairs. */
    public static List<int[]> listDevices() {
        List<int[]> result = new ArrayList<>();
        Context localCtx = new Context();
        if (LibUsb.init(localCtx) != LibUsb.SUCCESS) return result;
        try {
            DeviceList devs = new DeviceList();
            int cnt = LibUsb.getDeviceList(localCtx, devs);
            if (cnt < 0) return result;
            try {
                DeviceDescriptor desc = new DeviceDescriptor();
                for (Device dev : devs) {
                    if (LibUsb.getDeviceDescriptor(dev, desc) == LibUsb.SUCCESS) {
                        if (desc.idVendor() == USB_VENDOR_ID
                                && desc.idProduct() == USB_PRODUCT_ID) {
                            result.add(new int[] {
                                    LibUsb.getBusNumber(dev) & 0xFF,
                                    LibUsb.getDeviceAddress(dev) & 0xFF
                            });
                        }
                    }
                }
            } finally {
                LibUsb.freeDeviceList(devs, true);
            }
        } finally {
            LibUsb.exit(localCtx);
        }
        return result;
    }

    @Override
    public void close() {
        if (handle != null) {
            try { LibUsb.releaseInterface(handle, INTERFACE_A_NUMBER); } catch (Exception ignored) { }
            try { LibUsb.releaseInterface(handle, INTERFACE_B_NUMBER); } catch (Exception ignored) { }
            LibUsb.close(handle);
            handle = null;
        }
        if (ctxInited) {
            LibUsb.exit(ctx);
            ctxInited = false;
        }
    }
}
