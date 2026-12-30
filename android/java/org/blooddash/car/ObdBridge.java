package org.blooddash.car;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Thin USB-serial ELM327 OBD-II adapter: bulk USB transfer on a background thread
 * (FTDI / CH340 / CP210x / PL2303) or /dev/ttyUSB0, standard AT + Mode 01/03/04 PIDs.
 * All telemetry formatting, DTC decoding and safety alerts live in Blood.
 */
public class ObdBridge {
    public interface Listener {
        void onState(boolean connected, int batteryTenths, int coolantC, int rpm, int ecuSpeedKmh);
        void onDtcs(String newlineSeparatedCodes);
        void onStatusMessage(String message);
    }

    private static final String TAG = "BloodDash";
    private static final String ACTION_USB_PERMISSION = "org.blooddash.car.OBD_USB_PERMISSION";

    private static final int TEMP_UNKNOWN = -100;
    private static final long POLL_INTERVAL_MS = 900L;

    private static final int[] SUPPORTED_VENDOR_IDS = {
            0x0403, // FTDI
            0x1A86, // CH340 / CH341
            0x10C4, // CP210x
            0x067B  // PL2303
    };

    private interface Transport {
        int read(byte[] buffer, int timeoutMs) throws IOException;
        void write(byte[] data) throws IOException;
        void setBaud(int baudHz);
        void close();
    }

    private static void configureUsbUart(UsbDeviceConnection conn, int ifaceId, int vendorId, int baudHz) {
        if (conn == null) return;
        if (vendorId == 0x0403) {
            // FTDI: reset, 38400 (0x004E) or 9600 (0x4138) divisor, 8N1, DTR/RTS.
            conn.controlTransfer(0x40, 0x00, 0, ifaceId, null, 0, 1000);
            int divisor = baudHz == 9600 ? 0x4138 : 0x004E;
            conn.controlTransfer(0x40, 0x03, divisor, ifaceId, null, 0, 1000);
            conn.controlTransfer(0x40, 0x04, 0x0008, ifaceId, null, 0, 1000);
            conn.controlTransfer(0x40, 0x01, 0x0303, ifaceId, null, 0, 1000);
        } else if (vendorId == 0x10C4) {
            // CP210x: enable interface, 8N1 line coding, little-endian baud, DTR/RTS.
            conn.controlTransfer(0x41, 0x00, 0x0001, ifaceId, null, 0, 1000);
            conn.controlTransfer(0x41, 0x03, 0x0800, ifaceId, null, 0, 1000);
            byte[] rate = new byte[4];
            rate[0] = (byte) (baudHz & 0xFF);
            rate[1] = (byte) ((baudHz >> 8) & 0xFF);
            rate[2] = (byte) ((baudHz >> 16) & 0xFF);
            rate[3] = (byte) ((baudHz >> 24) & 0xFF);
            conn.controlTransfer(0x41, 0x1E, 0, ifaceId, rate, rate.length, 1000);
            conn.controlTransfer(0x41, 0x07, 0x0303, ifaceId, null, 0, 1000);
        } else if (vendorId == 0x1A86) {
            // CH340: init, baud prescaler/divisor, LCR 8N1, modem control.
            conn.controlTransfer(0x40, 0xA1, 0, 0, null, 0, 1000);
            int divisor = baudHz == 9600 ? 0xD982 : 0x0F2C;
            conn.controlTransfer(0x40, 0x9A, 0x1312, divisor, null, 0, 1000);
            conn.controlTransfer(0x40, 0x9A, 0x2518, 0x00C3, null, 0, 1000);
            conn.controlTransfer(0x40, 0xA4, (~0x60) & 0xFF, 0, null, 0, 1000);
        } else if (vendorId == 0x067B) {
            // PL2303: CDC SET_LINE_CODING 38400 8N1, then DTR/RTS control state.
            byte[] coding = new byte[7];
            coding[0] = (byte) (baudHz & 0xFF);
            coding[1] = (byte) ((baudHz >> 8) & 0xFF);
            coding[2] = (byte) ((baudHz >> 16) & 0xFF);
            coding[3] = (byte) ((baudHz >> 24) & 0xFF);
            coding[4] = 0; // 1 stop bit
            coding[5] = 0; // no parity
            coding[6] = 8; // 8 data bits
            conn.controlTransfer(0x21, 0x20, 0, ifaceId, coding, coding.length, 1000);
            conn.controlTransfer(0x21, 0x22, 0x0003, ifaceId, null, 0, 1000);
        }
    }

    private static void closeQuietly(Transport tr) {
        if (tr == null) return;
        try {
            tr.close();
        } catch (Throwable ignored) {
        }
    }

    private static final class UsbTransport implements Transport {
        private final UsbDeviceConnection connection;
        private final UsbInterface iface;
        private final int ifaceId;
        private final int vendorId;
        private final UsbEndpoint epIn;
        private final UsbEndpoint epOut;
        private volatile boolean closed = false;
        private final byte[] pending = new byte[128];
        private int pendingOff = 0;
        private int pendingLen = 0;

        UsbTransport(UsbDeviceConnection connection, UsbInterface iface, UsbEndpoint epIn,
                     UsbEndpoint epOut, int vendorId) {
            this.connection = connection;
            this.iface = iface;
            this.ifaceId = iface == null ? 0 : iface.getId();
            this.vendorId = vendorId;
            this.epIn = epIn;
            this.epOut = epOut;
        }

        @Override
        public int read(byte[] buffer, int timeoutMs) {
            if (closed || epIn == null) return -1;
            if (vendorId == 0x0403) return readFtdi(buffer, timeoutMs);
            return connection.bulkTransfer(epIn, buffer, buffer.length, timeoutMs);
        }

        private int readFtdi(byte[] buffer, int timeoutMs) {
            if (buffer == null || buffer.length == 0) return 0;
            if (pendingOff < pendingLen) {
                int take = Math.min(pendingLen - pendingOff, buffer.length);
                System.arraycopy(pending, pendingOff, buffer, 0, take);
                pendingOff += take;
                if (pendingOff >= pendingLen) {
                    pendingOff = 0;
                    pendingLen = 0;
                }
                return take;
            }
            long deadline = SystemClock.elapsedRealtime() + Math.max(1, timeoutMs);
            byte[] raw = new byte[64];
            while (SystemClock.elapsedRealtime() < deadline) {
                if (closed) return -1;
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0L) break;
                int n = connection.bulkTransfer(
                        epIn, raw, raw.length, (int) Math.min(remaining, 100L));
                if (n < 0) return -1;
                if (n <= 2) continue; // modem status bytes only
                int payload = n - 2;
                int take = Math.min(payload, buffer.length);
                System.arraycopy(raw, 2, buffer, 0, take);
                if (take < payload) {
                    System.arraycopy(raw, 2 + take, pending, 0, payload - take);
                    pendingOff = 0;
                    pendingLen = payload - take;
                }
                return take;
            }
            return 0;
        }

        @Override
        public void write(byte[] data) throws IOException {
            if (closed || epOut == null) throw new IOException("USB transport closed");
            int sent = connection.bulkTransfer(epOut, data, data.length, 1000);
            if (sent < 0) throw new IOException("USB bulk write failed");
        }

        @Override
        public void setBaud(int baudHz) {
            if (closed) return;
            try {
                configureUsbUart(connection, ifaceId, vendorId, baudHz);
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                connection.releaseInterface(iface);
            } catch (Throwable ignored) {
            }
            try {
                connection.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class FileTransport implements Transport {
        private final FileInputStream in;
        private final FileOutputStream out;
        private volatile boolean closed = false;

        FileTransport(File device) throws IOException {
            FileInputStream fis = new FileInputStream(device);
            FileOutputStream fos;
            try {
                fos = new FileOutputStream(device);
            } catch (IOException e) {
                fis.close();
                throw e;
            }
            this.in = fis;
            this.out = fos;
        }

        @Override
        public int read(byte[] buffer, int timeoutMs) throws IOException {
            if (closed) return -1;
            long deadline = SystemClock.elapsedRealtime() + Math.max(1, timeoutMs);
            while (SystemClock.elapsedRealtime() < deadline) {
                if (closed) return -1;
                int available = in.available();
                if (available > 0) {
                    return in.read(buffer, 0, Math.min(buffer.length, available));
                }
                try {
                    Thread.sleep(15L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
            }
            return 0;
        }

        @Override
        public void write(byte[] data) throws IOException {
            if (closed) throw new IOException("serial transport closed");
            out.write(data);
            out.flush();
        }

        @Override
        public void setBaud(int baudHz) {
            // Kernel tty line discipline owns baud rate for /dev/ttyUSB*.
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                in.close();
            } catch (Throwable ignored) {
            }
            try {
                out.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object ioLock = new Object();

    private volatile Listener listener;
    private volatile boolean released = false;
    private volatile boolean running = false;
    private volatile boolean connecting = false;
    private volatile boolean foreground = false;
    private volatile boolean connected = false;
    private volatile Transport transport = null;
    private volatile UsbDevice currentDevice = null;
    private volatile int lastBatteryTenths = 0;
    private volatile int lastCoolantC = TEMP_UNKNOWN;
    private volatile int lastRpm = 0;
    private volatile int lastEcuSpeedKmh = 0;

    private Thread worker = null;
    private Thread connectThread = null;
    private boolean usbReceiverRegistered = false;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            if (ACTION_USB_PERMISSION.equals(intent.getAction())) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (granted && device != null) {
                    UsbManager um = (UsbManager) context.getSystemService(Context.USB_SERVICE);
                    if (um != null) {
                        startUsbConnect(device, um);
                    } else {
                        connecting = false;
                        dispatchStatus("No USB OBD-II adapter detected");
                    }
                } else {
                    connecting = false;
                    dispatchState(false, 0, TEMP_UNKNOWN, 0, 0);
                    dispatchStatus("USB OBD permission denied");
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())) {
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                UsbDevice active = currentDevice;
                if (device != null && active != null && device.getDeviceName() != null
                        && device.getDeviceName().equals(active.getDeviceName())) {
                    disconnectInternal("OBD adapter detached");
                }
            }
        }
    };

    public ObdBridge(Context context) {
        this.context = context.getApplicationContext();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setForeground(boolean active) {
        this.foreground = active;
    }

    public boolean isConnected() {
        return connected;
    }

    public int getBatteryTenths() {
        return lastBatteryTenths;
    }

    public int getCoolantC() {
        return lastCoolantC;
    }

    public int getRpm() {
        return lastRpm;
    }

    public int getEcuSpeedKmh() {
        return lastEcuSpeedKmh;
    }

    private synchronized boolean beginConnecting() {
        if (released || connecting || running || connected) {
            return false;
        }
        connecting = true;
        return true;
    }

    private synchronized boolean ensureConnecting() {
        if (released) return false;
        if (!connecting) {
            if (running || connected) return false;
            connecting = true;
        }
        return true;
    }

    private void registerUsbReceiver() {
        if (usbReceiverRegistered || released) return;
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(ACTION_USB_PERMISSION);
            filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
            context.registerReceiver(usbReceiver, filter);
            usbReceiverRegistered = true;
        } catch (Exception e) {
            Log.w(TAG, "Unable to register USB OBD receiver: " + e.getMessage());
        }
    }

    private static boolean isSupportedVendor(int vendorId) {
        for (int vid : SUPPORTED_VENDOR_IDS) {
            if (vid == vendorId) return true;
        }
        return false;
    }

    public void connect() {
        if (released) return;
        if (running || connected) {
            dispatchStatus("OBD-II already connected");
            return;
        }
        if (!beginConnecting()) {
            dispatchStatus("OBD-II connection in progress");
            return;
        }
        UsbManager usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        UsbDevice found = null;
        if (usbManager != null) {
            try {
                for (UsbDevice device : usbManager.getDeviceList().values()) {
                    if (device != null && isSupportedVendor(device.getVendorId())) {
                        found = device;
                        break;
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "USB OBD scan failed: " + t.getMessage());
            }
        }
        if (found != null) {
            if (usbManager.hasPermission(found)) {
                startUsbConnect(found, usbManager);
            } else {
                registerUsbReceiver();
                try {
                    PendingIntent pi = PendingIntent.getBroadcast(
                            context,
                            0,
                            new Intent(ACTION_USB_PERMISSION).setPackage(context.getPackageName()),
                            PendingIntent.FLAG_UPDATE_CURRENT);
                    usbManager.requestPermission(found, pi);
                    dispatchStatus("Allow USB OBD-II access");
                } catch (Exception e) {
                    connecting = false;
                    Log.w(TAG, "Unable to request USB OBD permission: " + e.getMessage());
                    dispatchStatus("Unable to request USB OBD permission");
                }
            }
            return;
        }
        File serial = new File("/dev/ttyUSB0");
        if (serial.exists() && serial.canRead() && serial.canWrite()) {
            startFileConnect(serial);
            return;
        }
        connecting = false;
        dispatchState(false, 0, TEMP_UNKNOWN, 0, 0);
        dispatchStatus("No USB OBD-II adapter detected");
    }

    private void startUsbConnect(final UsbDevice device, final UsbManager usbManager) {
        if (!ensureConnecting()) return;
        registerUsbReceiver();
        dispatchStatus("Connecting OBD-II adapter…");
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                UsbDeviceConnection connection = null;
                try {
                    if (released) return;
                    connection = usbManager.openDevice(device);
                    if (connection == null) {
                        dispatchState(false, 0, TEMP_UNKNOWN, 0, 0);
                        dispatchStatus("Unable to open OBD-II adapter");
                        return;
                    }
                    UsbInterface iface = null;
                    UsbEndpoint epIn = null;
                    UsbEndpoint epOut = null;
                    for (int i = 0; i < device.getInterfaceCount(); i++) {
                        UsbInterface candidate = device.getInterface(i);
                        UsbEndpoint in = null;
                        UsbEndpoint out = null;
                        for (int j = 0; j < candidate.getEndpointCount(); j++) {
                            UsbEndpoint ep = candidate.getEndpoint(j);
                            if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                            if (ep.getDirection() == UsbConstants.USB_DIR_IN && in == null) in = ep;
                            if (ep.getDirection() == UsbConstants.USB_DIR_OUT && out == null) out = ep;
                        }
                        if (in != null && out != null) {
                            iface = candidate;
                            epIn = in;
                            epOut = out;
                            break;
                        }
                    }
                    if (iface == null || epIn == null || epOut == null) {
                        connection.close();
                        dispatchState(false, 0, TEMP_UNKNOWN, 0, 0);
                        dispatchStatus("OBD adapter missing bulk endpoints");
                        return;
                    }
                    if (released) {
                        connection.close();
                        return;
                    }
                    if (!connection.claimInterface(iface, true)) {
                        connection.close();
                        dispatchState(false, 0, TEMP_UNKNOWN, 0, 0);
                        dispatchStatus("Unable to claim OBD interface");
                        return;
                    }
                    if (released) {
                        try {
                            connection.releaseInterface(iface);
                        } catch (Throwable ignored) {
                        }
                        connection.close();
                        return;
                    }
                    configureUsbUart(connection, iface.getId(), device.getVendorId(), 38400);
                    UsbTransport usbTransport = new UsbTransport(
                            connection, iface, epIn, epOut, device.getVendorId());
                    connection = null;
                    currentDevice = device;
                    startWorker(usbTransport);
                } catch (Throwable t) {
                    Log.w(TAG, "USB OBD open failed: " + t.getMessage());
                    if (connection != null) {
                        try {
                            connection.close();
                        } catch (Throwable ignored) {
                        }
                    }
                    dispatchState(false, 0, TEMP_UNKNOWN, 0, 0);
                    dispatchStatus("Unable to open OBD-II adapter");
                } finally {
                    connecting = false;
                    if (connectThread == Thread.currentThread()) {
                        connectThread = null;
                    }
                }
            }
        }, "obd-connect-usb");
        t.setDaemon(true);
        connectThread = t;
        t.start();
    }

    private void startFileConnect(final File device) {
        if (!ensureConnecting()) return;
        dispatchStatus("Connecting OBD-II adapter…");
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (released) return;
                    FileTransport ft = new FileTransport(device);
                    startWorker(ft);
                } catch (Throwable e) {
                    Log.w(TAG, "Serial OBD open failed: " + e.getMessage());
                    dispatchState(false, 0, TEMP_UNKNOWN, 0, 0);
                    dispatchStatus("Unable to open OBD serial port");
                } finally {
                    connecting = false;
                    if (connectThread == Thread.currentThread()) {
                        connectThread = null;
                    }
                }
            }
        }, "obd-connect-serial");
        t.setDaemon(true);
        connectThread = t;
        t.start();
    }

    private void startWorker(final Transport tr) {
        if (released) {
            closeQuietly(tr);
            return;
        }
        synchronized (ioLock) {
            if (released) {
                closeQuietly(tr);
                return;
            }
            Transport old = transport;
            transport = tr;
            if (old != null && old != tr) {
                closeQuietly(old);
            }
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runLoop(tr);
            }
        }, "obd-worker");
        t.setDaemon(true);
        synchronized (this) {
            if (released) {
                synchronized (ioLock) {
                    if (transport == tr) {
                        transport = null;
                    }
                }
                closeQuietly(tr);
                return;
            }
            running = true;
            worker = t;
            t.start();
        }
    }

    private void runLoop(Transport tr) {
        final Thread self = Thread.currentThread();
        boolean everConnected = false;
        try {
            String r0 = sendCommandLocked(tr, "ATZ", 1600);
            if (r0.length() == 0 && running && !released) {
                tr.setBaud(9600);
                r0 = sendCommandLocked(tr, "ATZ", 1600);
            }
            boolean anyReply = r0.length() > 0;
            String r1 = sendCommandLocked(tr, "ATE0", 700);
            if (r1.length() > 0) anyReply = true;
            String r2 = sendCommandLocked(tr, "ATL0", 700);
            if (r2.length() > 0) anyReply = true;
            String r3 = sendCommandLocked(tr, "ATS0", 700);
            if (r3.length() > 0) anyReply = true;
            String r4 = sendCommandLocked(tr, "ATSP0", 700);
            if (r4.length() > 0) anyReply = true;
            if (!running || released) return;
            if (!anyReply) {
                dispatchStatus("OBD adapter not responding");
                return;
            }
            int batteryTenths = 0;
            int coolantC = TEMP_UNKNOWN;
            int rpm = 0;
            int speed = 0;
            connected = true;
            everConnected = true;
            dispatchStatus("OBD-II adapter connected");
            dispatchState(true, batteryTenths, coolantC, rpm, speed);
            int failures = 0;
            while (running && !released) {
                if (foreground) {
                    boolean any = false;
                    synchronized (ioLock) {
                        if (!running || released) break;
                        String rv = sendCommandLocked(tr, "ATRV", 900);
                        int bv = parseVoltageTenths(rv);
                        if (bv > 0) {
                            batteryTenths = bv;
                            any = true;
                        }
                        if (!running || released) break;
                        String rc = sendCommandLocked(tr, "0105", 1100);
                        int cc = parseCoolant(rc);
                        if (cc != Integer.MIN_VALUE) {
                            coolantC = cc;
                            any = true;
                        }
                        if (!running || released) break;
                        String rr = sendCommandLocked(tr, "010C", 1100);
                        int rp = parseRpm(rr);
                        if (rp >= 0) {
                            rpm = rp;
                            any = true;
                        }
                        if (!running || released) break;
                        String rs = sendCommandLocked(tr, "010D", 1100);
                        int sp = parseSpeed(rs);
                        if (sp >= 0) {
                            speed = sp;
                            any = true;
                        }
                    }
                    if (any) {
                        failures = 0;
                        dispatchState(true, batteryTenths, coolantC, rpm, speed);
                    } else {
                        failures++;
                        if (failures >= 4) {
                            dispatchStatus("OBD adapter disconnected");
                            break;
                        }
                    }
                }
                sleepChunked(POLL_INTERVAL_MS);
            }
        } finally {
            boolean current = false;
            synchronized (ObdBridge.this) {
                if (worker == self) {
                    worker = null;
                    running = false;
                    currentDevice = null;
                    current = true;
                }
            }
            if (current && (everConnected || connected)) {
                connected = false;
                if (!released) {
                    dispatchState(false, 0, TEMP_UNKNOWN, 0, 0);
                }
            }
            synchronized (ioLock) {
                if (transport == tr) {
                    transport = null;
                }
            }
            closeQuietly(tr);
        }
    }

    private void sleepChunked(long totalMs) {
        long deadline = SystemClock.elapsedRealtime() + totalMs;
        while (running && !released && SystemClock.elapsedRealtime() < deadline) {
            try {
                Thread.sleep(80L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private String sendCommandLocked(Transport tr, String command, long timeoutMs) {
        if (tr == null || released || !running) return "";
        try {
            tr.write((command + "\r").getBytes("US-ASCII"));
        } catch (Throwable t) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        byte[] buf = new byte[256];
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!running || released) break;
            int n;
            try {
                n = tr.read(buf, 100);
            } catch (Throwable t) {
                break;
            }
            if (!running || released) break;
            if (n > 0) {
                try {
                    sb.append(new String(buf, 0, n, "US-ASCII"));
                } catch (Throwable ignored) {
                }
                if (sb.indexOf(">") >= 0) break;
            } else if (n < 0) {
                break;
            }
        }
        return sb.toString();
    }

    public void disconnect() {
        disconnectInternal("OBD-II disconnected");
    }

    private void disconnectInternal(String reason) {
        if (released) return;
        running = false;
        final Thread w;
        synchronized (this) {
            w = worker;
            worker = null;
        }
        // Closing the transport unblocks any in-flight USB read before the worker exits.
        closeActiveTransport();
        boolean wasConnected = connected;
        connected = false;
        currentDevice = null;
        if (wasConnected || reason != null) {
            dispatchStatus(reason != null ? reason : "OBD-II disconnected");
        }
        dispatchState(false, 0, TEMP_UNKNOWN, 0, 0);
        joinThreadsAsync(w, null);
    }

    private void closeActiveTransport() {
        Transport tr;
        synchronized (ioLock) {
            tr = transport;
            transport = null;
        }
        closeQuietly(tr);
    }

    private static void joinThreadsAsync(final Thread workerThread, final Thread connectThread) {
        if (workerThread == null && connectThread == null) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                if (workerThread != null && workerThread != Thread.currentThread()) {
                    try {
                        workerThread.join(1200L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (connectThread != null && connectThread != Thread.currentThread()) {
                    try {
                        connectThread.join(400L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }, "obd-join");
        t.setDaemon(true);
        t.start();
    }

    public void readDtcs() {
        if (!connected || transport == null) {
            dispatchStatus("OBD adapter not connected");
            return;
        }
        final Transport tr = transport;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String resp;
                synchronized (ioLock) {
                    if (!connected || transport != tr || released) return;
                    resp = sendCommandLocked(tr, "03", 3400);
                }
                List<String> codes = parseDtcResponse(resp);
                if (codes == null) {
                    dispatchStatus("Unable to read fault codes");
                    return;
                }
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < codes.size(); i++) {
                    if (i > 0) sb.append('\n');
                    sb.append(codes.get(i));
                }
                dispatchDtcs(sb.toString());
                if (codes.isEmpty()) {
                    dispatchStatus("No fault codes stored");
                } else {
                    dispatchStatus("Read " + codes.size() + " fault codes");
                }
            }
        }, "obd-read-dtcs");
        t.setDaemon(true);
        t.start();
    }

    public void clearDtcs() {
        if (!connected || transport == null) {
            dispatchStatus("OBD adapter not connected");
            return;
        }
        final Transport tr = transport;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String resp;
                synchronized (ioLock) {
                    if (!connected || transport != tr || released) return;
                    resp = sendCommandLocked(tr, "04", 3400);
                }
                byte[] mode = extractModeBytes(resp, 0x44);
                boolean ok = mode != null || (resp != null && resp.toUpperCase(Locale.US).contains("OK"));
                if (ok) {
                    dispatchDtcs("");
                    dispatchStatus("Fault codes cleared");
                } else {
                    dispatchStatus("Unable to clear fault codes");
                }
            }
        }, "obd-clear-dtcs");
        t.setDaemon(true);
        t.start();
    }

    private void dispatchState(final boolean conn, final int batteryTenths, final int coolantC,
                               final int rpm, final int ecuSpeedKmh) {
        if (released) return;
        lastBatteryTenths = batteryTenths;
        lastCoolantC = coolantC;
        lastRpm = rpm;
        lastEcuSpeedKmh = ecuSpeedKmh;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (released) return;
                Listener l = listener;
                if (l != null) l.onState(conn, batteryTenths, coolantC, rpm, ecuSpeedKmh);
            }
        });
    }

    private void dispatchDtcs(final String codes) {
        if (released) return;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (released) return;
                Listener l = listener;
                if (l != null) l.onDtcs(codes);
            }
        });
    }

    private void dispatchStatus(final String message) {
        if (released) return;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (released) return;
                Listener l = listener;
                if (l != null) l.onStatusMessage(message);
            }
        });
    }

    // ---------------------------------------------------------------- ELM327 parsing

    private static byte[] parseHexLine(String line) {
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '>') break;
            boolean digit = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (digit) {
                hex.append(c);
            } else if (c != ' ' && c != '\t') {
                return null;
            }
        }
        if (hex.length() == 0 || (hex.length() % 2) != 0) return null;
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            try {
                out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }

    private static byte[] extractModeBytes(String response, int modeByte) {
        if (response == null) return null;
        String[] lines = response.split("[\r\n]+");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.length() == 0) continue;
            byte[] bytes = parseHexLine(line);
            if (bytes != null && bytes.length >= 1 && (bytes[0] & 0xFF) == modeByte) {
                return bytes;
            }
        }
        return null;
    }

    private static byte[] extractPidBytes(String response, int pid) {
        if (response == null) return null;
        String[] lines = response.split("[\r\n]+");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.length() == 0) continue;
            byte[] bytes = parseHexLine(line);
            if (bytes != null && bytes.length >= 2
                    && (bytes[0] & 0xFF) == 0x41
                    && (bytes[1] & 0xFF) == pid) {
                return bytes;
            }
        }
        return null;
    }

    static int parseVoltageTenths(String response) {
        if (response == null) return -1;
        int i = 0;
        while (i < response.length()) {
            char c = response.charAt(i);
            if ((c >= '0' && c <= '9') || c == '.') {
                StringBuilder token = new StringBuilder();
                while (i < response.length()) {
                    char d = response.charAt(i);
                    if ((d >= '0' && d <= '9') || d == '.') {
                        token.append(d);
                        i++;
                    } else {
                        break;
                    }
                }
                try {
                    double v = Double.parseDouble(token.toString());
                    if (v >= 3.0 && v <= 30.0) {
                        return (int) Math.round(v * 10.0);
                    }
                } catch (NumberFormatException ignored) {
                }
            } else {
                i++;
            }
        }
        return -1;
    }

    static int parseCoolant(String response) {
        byte[] bytes = extractPidBytes(response, 0x05);
        if (bytes == null || bytes.length < 3) return Integer.MIN_VALUE;
        int temp = (bytes[2] & 0xFF) - 40;
        if (temp < -40 || temp > 215) return Integer.MIN_VALUE;
        return temp;
    }

    static int parseRpm(String response) {
        byte[] bytes = extractPidBytes(response, 0x0C);
        if (bytes == null || bytes.length < 4) return -1;
        return (((bytes[2] & 0xFF) * 256) + (bytes[3] & 0xFF)) / 4;
    }

    static int parseSpeed(String response) {
        byte[] bytes = extractPidBytes(response, 0x0D);
        if (bytes == null || bytes.length < 3) return -1;
        return bytes[2] & 0xFF;
    }

    static String decodeDtcBytes(int a, int b) {
        int first = ((a & 0xFF) << 8) | (b & 0xFF);
        char system;
        switch ((first >> 14) & 0x3) {
            case 0:
                system = 'P';
                break;
            case 1:
                system = 'C';
                break;
            case 2:
                system = 'B';
                break;
            default:
                system = 'U';
                break;
        }
        int digits = first & 0x3FFF;
        return String.format(Locale.US, "%c%04X", system, digits);
    }

    static List<String> parseDtcResponse(String response) {
        byte[] bytes = extractModeBytes(response, 0x43);
        if (bytes == null) return null;
        List<String> out = new ArrayList<String>();
        if (bytes.length <= 1) return out;
        int payloadLen = bytes.length - 1;
        int start = 1;
        int count = bytes[1] & 0xFF;
        if (payloadLen >= 3 && count * 2 == payloadLen - 1) {
            start = 2;
        }
        for (int i = start; i + 1 < bytes.length; i += 2) {
            int a = bytes[i] & 0xFF;
            int b = bytes[i + 1] & 0xFF;
            if (a == 0 && b == 0) continue;
            out.add(decodeDtcBytes(a, b));
        }
        return out;
    }

    public void release() {
        final Thread w;
        final Thread c;
        synchronized (this) {
            released = true;
            running = false;
            connecting = false;
            w = worker;
            worker = null;
            c = connectThread;
            connectThread = null;
        }
        if (usbReceiverRegistered) {
            try {
                context.unregisterReceiver(usbReceiver);
            } catch (Exception ignored) {
            }
            usbReceiverRegistered = false;
        }
        closeActiveTransport();
        connected = false;
        currentDevice = null;
        mainHandler.removeCallbacksAndMessages(null);
        listener = null;
        joinThreadsAsync(w, c);
    }
}
