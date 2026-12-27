package com.uvpro.plugin.bluetooth;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.ParcelUuid;
import android.util.Log;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Collections;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * KISS TNC over Bluetooth LE, for radios that offer the APRS.fi BLE KISS service instead of Classic SPP.
 *
 * <p>First user: the Baofeng UV-5R Mini running HRL Firmware (Hamer Radio Labs, bubsgarage.github.io/hrl-firmware).
 * While its PACKET screen is open it advertises as {@code HRL-TNC} with service
 * {@code 00000001-ba2a-46c9-ae49-01b0961f68bb}: the phone writes KISS bytes to {@code ...0002...} and the radio
 * notifies KISS bytes on {@code ...0003...}. No pairing; ATT MTU stays 23, so writes go 20 bytes at a time.
 *
 * <p>This class only turns that GATT link into an {@link InputStream} / {@link OutputStream} pair, so
 * {@link BtConnectionManager} keeps one KISS read loop and one send path for both link types. Everything above
 * KISS (AX.25, {@code UVProPacket}, chat, CoT) is unchanged, so an HRL radio and a UV-PRO on the same frequency
 * hear each other.
 */
public final class HrlBleLink {

    private static final String TAG = "UVPro.HrlBle";

    public static final UUID KISS_SERVICE = UUID.fromString("00000001-ba2a-46c9-ae49-01b0961f68bb");
    public static final UUID KISS_WRITE = UUID.fromString("00000002-ba2a-46c9-ae49-01b0961f68bb");
    public static final UUID KISS_NOTIFY = UUID.fromString("00000003-ba2a-46c9-ae49-01b0961f68bb");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    /** Name the HRL radio advertises while its PACKET screen is open. */
    public static final String HRL_NAME = "HRL-TNC";

    private static final int DEFAULT_MTU = 23;
    private static final long WRITE_TIMEOUT_MS = 2000;

    private final BluetoothGatt gatt;
    private final BluetoothGattCharacteristic writeChar;
    private final Callback callback;
    private final LinkInputStream in;
    private final LinkOutputStream out;

    private static final String PREF_KNOWN = "uvpro_ble_kiss_macs";
    /** Addresses seen advertising BLE KISS, kept so a saved radio is still recognised when Android has no name. */
    private static final java.util.Set<String> KNOWN = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private static volatile android.content.SharedPreferences prefs;

    /** Loads the remembered addresses; call once with any Context. */
    public static void init(Context context) {
        if (prefs != null || context == null) {
            return;
        }
        try {
            prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(context);
            KNOWN.addAll(prefs.getStringSet(PREF_KNOWN, java.util.Collections.emptySet()));
        } catch (Exception e) {
            Log.w(TAG, "Could not load BLE KISS radios: " + e.getMessage());
        }
    }

    /** Marks an address as a BLE KISS radio (seen in an LE scan by its name, or connected). */
    public static void remember(@Nullable String address) {
        if (address == null || address.isEmpty()) {
            return;
        }
        String a = address.trim().toUpperCase(Locale.US);
        if (KNOWN.add(a) && prefs != null) {
            try {
                prefs.edit().putStringSet(PREF_KNOWN, new java.util.HashSet<>(KNOWN)).apply();
            } catch (Exception ignored) {
            }
        }
    }

    /** True for a device that should use this link rather than Classic SPP. */
    @SuppressLint("MissingPermission")
    public static boolean isBleKissDevice(@Nullable BluetoothDevice device) {
        if (device == null) {
            return false;
        }
        String address = device.getAddress();
        if (address != null && KNOWN.contains(address.trim().toUpperCase(Locale.US))) {
            return true;
        }
        String name = null;
        try {
            name = device.getName();
        } catch (Exception ignored) {
        }
        return isBleKissName(name);
    }

    public static boolean isBleKissName(@Nullable String name) {
        return name != null && name.trim().toUpperCase(Locale.US).startsWith("HRL-TNC");
    }

    private HrlBleLink(BluetoothGatt gatt, BluetoothGattCharacteristic writeChar, Callback callback) {
        this.gatt = gatt;
        this.writeChar = writeChar;
        this.callback = callback;
        this.in = new LinkInputStream(callback);
        this.out = new LinkOutputStream(this);
    }

    public InputStream getInputStream() {
        return in;
    }

    public OutputStream getOutputStream() {
        return out;
    }

    public boolean isOpen() {
        return !callback.closed.get();
    }

    /**
     * Connect, find the KISS service and turn on notifications. Blocks up to {@code timeoutMs}.
     *
     * <p>The radio uses one fixed random address, which Android can only reach after it has seen an advert from it,
     * so a short LE scan for that address runs first (it also wakes a radio whose PACKET screen was just opened).
     */
    @SuppressLint("MissingPermission")
    public static HrlBleLink open(Context context, BluetoothDevice device, long timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        BluetoothDevice target = rescan(device, Math.min(8000, timeoutMs / 2));
        Callback cb = new Callback();
        BluetoothGatt g;
        if (Build.VERSION.SDK_INT >= 23) {
            g = target.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE);
        } else {
            g = target.connectGatt(context, false, cb);
        }
        if (g == null) {
            throw new IOException("connectGatt returned null");
        }
        cb.gatt = g;
        try {
            long left = Math.max(1000, deadline - System.currentTimeMillis());
            if (!cb.ready.await(left, TimeUnit.MILLISECONDS)) {
                throw new IOException("HRL radio did not answer (is its PACKET screen open?)");
            }
            if (cb.failure != null) {
                throw new IOException(cb.failure);
            }
            Log.i(TAG, "BLE KISS link up to " + target.getAddress());
            remember(target.getAddress());
            return new HrlBleLink(g, cb.writeChar, cb);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            closeQuietly(g);
            throw new IOException("interrupted");
        } catch (IOException e) {
            closeQuietly(g);
            throw e;
        }
    }

    /** A fresh BluetoothDevice for the same address from an LE advert, or the one given if none is heard. */
    @SuppressLint("MissingPermission")
    private static BluetoothDevice rescan(BluetoothDevice device, long ms) {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        BluetoothLeScanner scanner = adapter != null ? adapter.getBluetoothLeScanner() : null;
        if (scanner == null || ms <= 0) {
            return device;
        }
        final String want = device.getAddress();
        final BluetoothDevice[] found = {null};
        final CountDownLatch seen = new CountDownLatch(1);
        ScanCallback sc = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                BluetoothDevice d = result.getDevice();
                if (d != null && want.equalsIgnoreCase(d.getAddress())) {
                    found[0] = d;
                    seen.countDown();
                }
            }
        };
        try {
            ScanFilter f = new ScanFilter.Builder().setServiceUuid(new ParcelUuid(KISS_SERVICE)).build();
            ScanSettings s = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            scanner.startScan(Collections.singletonList(f), s, sc);
            seen.await(ms, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            Log.w(TAG, "LE rescan failed: " + e.getMessage());
        } finally {
            try {
                scanner.stopScan(sc);
            } catch (Exception ignored) {
            }
        }
        return found[0] != null ? found[0] : device;
    }

    @SuppressLint("MissingPermission")
    public void close() {
        if (callback.closed.getAndSet(true)) {
            return;
        }
        in.wake();
        closeQuietly(gatt);
    }

    @SuppressLint("MissingPermission")
    private static void closeQuietly(@Nullable BluetoothGatt g) {
        if (g == null) {
            return;
        }
        try {
            g.disconnect();
        } catch (Exception ignored) {
        }
        try {
            g.close();
        } catch (Exception ignored) {
        }
    }

    /** Sends bytes in ATT-sized pieces, each acknowledged by onCharacteristicWrite before the next. */
    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    synchronized void send(byte[] data, int off, int len) throws IOException {
        int chunk = Math.max(20, callback.mtu - 3);
        boolean noResponse = (writeChar.getProperties()
                & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
        int type = noResponse ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        for (int i = 0; i < len; i += chunk) {
            if (callback.closed.get()) {
                throw new IOException("BLE link closed");
            }
            int n = Math.min(chunk, len - i);
            byte[] part = new byte[n];
            System.arraycopy(data, off + i, part, 0, n);
            callback.writeDone.drainPermits();
            boolean started = false;
            for (int attempt = 0; attempt < 10 && !started; attempt++) {
                if (Build.VERSION.SDK_INT >= 33) {
                    started = gatt.writeCharacteristic(writeChar, part, type)
                            == BluetoothGatt.GATT_SUCCESS;
                } else {
                    writeChar.setWriteType(type);
                    writeChar.setValue(part);
                    started = gatt.writeCharacteristic(writeChar);
                }
                if (!started) {
                    sleep(15);   // the stack is still busy with the previous piece
                }
            }
            if (!started) {
                throw new IOException("BLE write refused");
            }
            try {
                if (!callback.writeDone.tryAcquire(WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    throw new IOException("BLE write timed out");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------------------------------------ GATT events

    static final class Callback extends BluetoothGattCallback {
        final CountDownLatch ready = new CountDownLatch(1);
        final Semaphore writeDone = new Semaphore(0);
        final LinkedBlockingQueue<byte[]> rx = new LinkedBlockingQueue<>();
        final AtomicBoolean closed = new AtomicBoolean(false);
        volatile BluetoothGatt gatt;
        volatile BluetoothGattCharacteristic writeChar;
        volatile String failure;
        volatile int mtu = DEFAULT_MTU;

        private void fail(String why) {
            if (ready.getCount() > 0) {
                failure = why;
                ready.countDown();
            }
        }

        @Override
        @SuppressLint("MissingPermission")
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                // Ask for more room; the radio answers 23 today, and either way services are found next.
                if (!g.requestMtu(247)) {
                    g.discoverServices();
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                fail("disconnected (status " + status + ")");
                closed.set(true);
                rx.offer(new byte[0]);   // wakes the reader, which then sees end of stream
                writeDone.release();
            }
        }

        @Override
        @SuppressLint("MissingPermission")
        public void onMtuChanged(BluetoothGatt g, int newMtu, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS && newMtu >= DEFAULT_MTU) {
                mtu = newMtu;
            }
            g.discoverServices();
        }

        @Override
        @SuppressLint("MissingPermission")
        @SuppressWarnings("deprecation")
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattService svc = g.getService(KISS_SERVICE);
            if (status != BluetoothGatt.GATT_SUCCESS || svc == null) {
                fail("no KISS service on this device");
                return;
            }
            BluetoothGattCharacteristic w = svc.getCharacteristic(KISS_WRITE);
            BluetoothGattCharacteristic n = svc.getCharacteristic(KISS_NOTIFY);
            if (w == null || n == null) {
                fail("KISS service is incomplete");
                return;
            }
            writeChar = w;
            g.setCharacteristicNotification(n, true);
            BluetoothGattDescriptor d = n.getDescriptor(CCCD);
            if (d == null) {
                ready.countDown();   // nothing to turn on: notifications may already flow
                return;
            }
            boolean ok;
            if (Build.VERSION.SDK_INT >= 33) {
                ok = g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        == BluetoothGatt.GATT_SUCCESS;
            } else {
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                ok = g.writeDescriptor(d);
            }
            if (!ok) {
                fail("could not turn on notifications");
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                ready.countDown();
            } else {
                fail("notifications refused (status " + status + ")");
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            writeDone.release();
        }

        // Android 13+
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            if (KISS_NOTIFY.equals(c.getUuid()) && value != null && value.length > 0) {
                rx.offer(value.clone());
            }
        }

        // Android 12 and older
        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT >= 33) {
                return;   // the overload above already took it
            }
            byte[] v = c.getValue();
            if (KISS_NOTIFY.equals(c.getUuid()) && v != null && v.length > 0) {
                rx.offer(v.clone());
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ streams

    /** Blocking reads of the notified bytes, in order; -1 once the link is gone. */
    static final class LinkInputStream extends InputStream {
        private final Callback cb;
        private byte[] cur = new byte[0];
        private int pos;

        LinkInputStream(Callback cb) {
            this.cb = cb;
        }

        void wake() {
            cb.rx.offer(new byte[0]);
        }

        private boolean fill() throws IOException {
            while (pos >= cur.length) {
                if (cb.closed.get() && cb.rx.isEmpty()) {
                    return false;
                }
                try {
                    byte[] next = cb.rx.poll(500, TimeUnit.MILLISECONDS);
                    if (next != null) {
                        cur = next;
                        pos = 0;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
            return true;
        }

        @Override
        public int read() throws IOException {
            if (!fill()) {
                return -1;
            }
            return cur[pos++] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (!fill()) {
                return -1;
            }
            int n = Math.min(len, cur.length - pos);
            System.arraycopy(cur, pos, b, off, n);
            pos += n;
            return n;
        }

        @Override
        public int available() {
            return cur.length - pos;
        }

        @Override
        public void close() {
            cb.closed.set(true);
            wake();
        }
    }

    /** Collects what is written and sends it on flush (BtConnectionManager always flushes after a frame). */
    static final class LinkOutputStream extends OutputStream {
        private final HrlBleLink link;
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

        LinkOutputStream(HrlBleLink link) {
            this.link = link;
        }

        @Override
        public synchronized void write(int b) {
            pending.write(b);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            pending.write(b, off, len);
        }

        @Override
        public synchronized void flush() throws IOException {
            if (pending.size() == 0) {
                return;
            }
            byte[] data = pending.toByteArray();
            pending.reset();
            link.send(data, 0, data.length);
        }

        @Override
        public void close() throws IOException {
            flush();
        }
    }
}
