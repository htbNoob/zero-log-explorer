package de.zerolog.explorer;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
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
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Base64;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Byte pipe to a Radiacode over Bluetooth LE or USB. It knows nothing about the
 * protocol: the page sends whole requests (base64) and gets every received chunk
 * back; framing, commands and decoding live in JavaScript. Everything that
 * touches Bluetooth runs on the main looper, one operation at a time.
 *
 * Bluetooth layout used by RadiaCode-10x devices (from the open-source
 * cdump/radiacode library): one service with a write characteristic and a
 * notify characteristic. Whether the Radiacode Zero uses the same layout is
 * unknown, so the services found on connect are always reported to the page.
 */
@SuppressLint("MissingPermission") // permissions are checked by MainActivity before any call
class DeviceLink {
    interface Sink { void event(JSONObject ev); }

    static final UUID SVC = UUID.fromString("e63215e5-7003-49d8-96b0-b024798fb901");
    static final UUID WR = UUID.fromString("e63215e6-7003-49d8-96b0-b024798fb901");
    static final UUID NT = UUID.fromString("e63215e7-7003-49d8-96b0-b024798fb901");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    static final int USB_VID = 0x0483, USB_PID = 0xF123;
    static final String ACTION_USB = "de.zerolog.explorer.USB_PERMISSION";
    private static final int CHUNK = 18;

    private final Context ctx;
    private final Sink sink;
    private final Handler main = new Handler(Looper.getMainLooper());

    // Bluetooth
    private BluetoothLeScanner scanner;
    private ScanCallback scanCb;
    private final Set<String> seen = new HashSet<>();
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic wr;
    private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
    private boolean writing = false;
    private boolean ready = false;
    private int retries = 0;

    // USB
    private UsbDeviceConnection usbConn;
    private UsbInterface usbIf;
    private UsbEndpoint epIn, epOut;
    private volatile boolean usbRun = false;
    private Thread usbThread;
    private BroadcastReceiver usbRx;

    DeviceLink(Context ctx, Sink sink) {
        this.ctx = ctx;
        this.sink = sink;
    }

    private void emit(String type, Object... kv) {
        try {
            JSONObject o = new JSONObject();
            o.put("t", type);
            for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
            sink.event(o);
        } catch (Exception ignored) { }
    }

    private void log(String msg) { emit("log", "msg", msg); }

    private BluetoothAdapter adapter() {
        BluetoothManager m = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        return m == null ? null : m.getAdapter();
    }

    boolean hasBle() {
        return ctx.getPackageManager().hasSystemFeature("android.hardware.bluetooth_le") && adapter() != null;
    }

    boolean bleEnabled() {
        BluetoothAdapter a = adapter();
        return a != null && a.isEnabled();
    }

    // ---------------------------------------------------------------- scan
    void scan(int seconds) {
        main.post(() -> {
            stopScanNow();
            BluetoothAdapter a = adapter();
            if (a == null || !a.isEnabled()) { emit("error", "msg", "Bluetooth is off."); emit("scanEnd"); return; }
            scanner = a.getBluetoothLeScanner();
            if (scanner == null) { emit("error", "msg", "No Bluetooth LE scanner available."); emit("scanEnd"); return; }
            seen.clear();
            scanCb = new ScanCallback() {
                @Override public void onScanResult(int type, ScanResult r) { report(r); }
                @Override public void onBatchScanResults(List<ScanResult> rs) { for (ScanResult r : rs) report(r); }
                @Override public void onScanFailed(int code) { emit("error", "msg", "Scan failed (code " + code + ")."); emit("scanEnd"); }
            };
            ScanSettings st = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            try {
                scanner.startScan(null, st, scanCb);
                log("Scanning for " + seconds + " s");
            } catch (Exception e) {
                emit("error", "msg", "Could not scan: " + e.getMessage());
                emit("scanEnd");
                return;
            }
            main.postDelayed(this::stopScan, seconds * 1000L);
        });
    }

    private void report(ScanResult r) {
        BluetoothDevice d = r.getDevice();
        String addr = d.getAddress();
        String name = null;
        boolean rc = false;
        if (r.getScanRecord() != null) {
            name = r.getScanRecord().getDeviceName();
            List<ParcelUuid> us = r.getScanRecord().getServiceUuids();
            if (us != null) for (ParcelUuid u : us) if (SVC.equals(u.getUuid())) rc = true;
        }
        if (name == null) { try { name = d.getName(); } catch (Exception ignored) { } }
        boolean first = seen.add(addr);
        emit("scan", "addr", addr, "name", name == null ? "" : name, "rssi", r.getRssi(), "rc", rc, "first", first);
    }

    void stopScan() {
        main.post(() -> { if (scanCb != null) { stopScanNow(); emit("scanEnd"); } });
    }

    private void stopScanNow() {
        if (scanner != null && scanCb != null) {
            try { scanner.stopScan(scanCb); } catch (Exception ignored) { }
        }
        scanCb = null;
    }

    // ---------------------------------------------------------------- Bluetooth connection
    void connectBle(String address) {
        main.post(() -> {
            stopScanNow();
            closeAll();
            BluetoothAdapter a = adapter();
            if (a == null) { emit("state", "s", "closed", "msg", "No Bluetooth adapter."); return; }
            BluetoothDevice dev;
            try { dev = a.getRemoteDevice(address); } catch (Exception e) { emit("state", "s", "closed", "msg", "Bad address."); return; }
            emit("state", "s", "connecting", "msg", "Connecting to " + address);
            gatt = Build.VERSION.SDK_INT >= 23
                    ? dev.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE)
                    : dev.connectGatt(ctx, false, gattCb);
        });
    }

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            main.post(() -> {
                if (g != gatt) return;
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    log("Connected (status " + status + "), discovering services");
                    if (!g.discoverServices()) emit("error", "msg", "Service discovery did not start.");
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    String why = status == 0 ? "Disconnected." : "Disconnected (status " + status + (status == 133 ? ": device busy or out of range; close the Radiacode app and try again" : "") + ").";
                    closeGatt();
                    emit("state", "s", "closed", "msg", why);
                }
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            main.post(() -> {
                if (g != gatt) return;
                StringBuilder sb = new StringBuilder("Services found:");
                for (BluetoothGattService s : g.getServices()) {
                    sb.append("\n  ").append(s.getUuid());
                    for (BluetoothGattCharacteristic c : s.getCharacteristics())
                        sb.append("\n    ").append(c.getUuid()).append(" props 0x").append(Integer.toHexString(c.getProperties()));
                }
                log(sb.toString());
                BluetoothGattService s = g.getService(SVC);
                if (s == null || s.getCharacteristic(WR) == null || s.getCharacteristic(NT) == null) {
                    emit("state", "s", "closed", "msg", "This device does not offer the RadiaCode-10x data service. The service list above shows what it has.");
                    closeGatt();
                    return;
                }
                wr = s.getCharacteristic(WR);
                if (!g.requestMtu(247)) enableNotify();
                else main.postDelayed(() -> { if (!ready && gatt == g && !notifyAsked) enableNotify(); }, 3000);
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            main.post(() -> {
                if (g != gatt) return;
                log("MTU " + mtu + " (status " + status + ")");
                if (!notifyAsked) enableNotify();
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            main.post(() -> {
                if (g != gatt) return;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    emit("state", "s", "closed", "msg", "Could not switch on notifications (status " + status + ").");
                    closeGatt();
                    return;
                }
                ready = true;
                emit("state", "s", "ready", "msg", "Bluetooth link ready", "via", "ble");
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            main.post(() -> {
                if (g != gatt) return;
                writing = false;
                if (status != BluetoothGatt.GATT_SUCCESS) log("Write failed (status " + status + ")");
                pump();
            });
        }

        // Android 13 and later
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            if (NT.equals(c.getUuid())) data(value);
        }

        // Android 12 and earlier
        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT >= 33) return;
            if (NT.equals(c.getUuid())) data(c.getValue());
        }
    };

    private boolean notifyAsked = false;

    @SuppressWarnings("deprecation")
    private void enableNotify() {
        if (gatt == null) return;
        notifyAsked = true;
        BluetoothGattCharacteristic nt = gatt.getService(SVC).getCharacteristic(NT);
        gatt.setCharacteristicNotification(nt, true);
        BluetoothGattDescriptor d = nt.getDescriptor(CCCD);
        if (d == null) { ready = true; emit("state", "s", "ready", "msg", "Bluetooth link ready (no CCCD)", "via", "ble"); return; }
        boolean ok;
        if (Build.VERSION.SDK_INT >= 33) {
            ok = gatt.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothGatt.GATT_SUCCESS;
        } else {
            d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            ok = gatt.writeDescriptor(d);
        }
        if (!ok) emit("error", "msg", "Could not ask for notifications.");
    }

    private void data(byte[] v) {
        if (v == null || v.length == 0) return;
        emit("data", "b64", Base64.encodeToString(v, Base64.NO_WRAP));
    }

    // ---------------------------------------------------------------- writes
    void write(String b64) {
        final byte[] req;
        try { req = Base64.decode(b64, Base64.DEFAULT); } catch (Exception e) { log("Bad write data"); return; }
        if (usbConn != null) { usbWrite(req); return; }
        main.post(() -> {
            if (gatt == null || wr == null || !ready) { emit("error", "msg", "Not connected."); return; }
            for (int p = 0; p < req.length; p += CHUNK) queue.add(Arrays.copyOfRange(req, p, Math.min(req.length, p + CHUNK)));
            pump();
        });
    }

    @SuppressWarnings("deprecation")
    private void pump() {
        if (writing || gatt == null || wr == null) return;
        byte[] c = queue.poll();
        if (c == null) return;
        boolean noResp = (wr.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
        int type = noResp ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        boolean ok;
        if (Build.VERSION.SDK_INT >= 33) {
            ok = gatt.writeCharacteristic(wr, c, type) == BluetoothGatt.GATT_SUCCESS;
        } else {
            wr.setWriteType(type);
            wr.setValue(c);
            ok = gatt.writeCharacteristic(wr);
        }
        if (ok) { writing = true; retries = 0; }
        else if (++retries > 100) { queue.clear(); retries = 0; log("Bluetooth writes keep failing; request dropped"); }
        else main.postDelayed(() -> { queue.addFirst(c); pump(); }, 20);  // stack busy: try again shortly
    }

    // ---------------------------------------------------------------- USB
    void connectUsb() {
        main.post(() -> {
            stopScanNow();
            closeAll();
            UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
            if (um == null) { emit("state", "s", "closed", "msg", "This phone has no USB host support."); return; }
            UsbDevice found = null;
            StringBuilder sb = new StringBuilder("USB devices:");
            for (UsbDevice d : um.getDeviceList().values()) {
                sb.append(String.format("\n  %04x:%04x %s", d.getVendorId(), d.getProductId(), d.getProductName() == null ? "" : d.getProductName()));
                if (d.getVendorId() == USB_VID && d.getProductId() == USB_PID) found = d;
            }
            log(um.getDeviceList().isEmpty() ? "No USB devices attached (needs a USB-OTG capable phone and cable)." : sb.toString());
            if (found == null) { emit("state", "s", "closed", "msg", "No Radiacode on USB (looked for 0483:f123)."); return; }
            if (um.hasPermission(found)) { openUsb(um, found); return; }
            final UsbDevice dev = found;
            usbRx = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    try { ctx.unregisterReceiver(this); } catch (Exception ignored) { }
                    usbRx = null;
                    if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) openUsb(um, dev);
                    else emit("state", "s", "closed", "msg", "USB permission refused.");
                }
            };
            IntentFilter f = new IntentFilter(ACTION_USB);
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(usbRx, f, Context.RECEIVER_NOT_EXPORTED);
            else ctx.registerReceiver(usbRx, f);
            Intent pi = new Intent(ACTION_USB).setPackage(ctx.getPackageName());
            int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            um.requestPermission(dev, PendingIntent.getBroadcast(ctx, 0, pi, flags));
            emit("state", "s", "connecting", "msg", "Waiting for USB permission");
        });
    }

    private void openUsb(UsbManager um, UsbDevice d) {
        UsbDeviceConnection conn = um.openDevice(d);
        if (conn == null) { emit("state", "s", "closed", "msg", "Could not open the USB device."); return; }
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface itf = d.getInterface(i);
            UsbEndpoint in = null, out = null;
            for (int e = 0; e < itf.getEndpointCount(); e++) {
                UsbEndpoint ep = itf.getEndpoint(e);
                if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) in = ep; else out = ep;
            }
            if (in != null && out != null && conn.claimInterface(itf, true)) {
                usbConn = conn; usbIf = itf; epIn = in; epOut = out;
                break;
            }
        }
        if (usbConn == null) { conn.close(); emit("state", "s", "closed", "msg", "No bulk endpoints on the USB device."); return; }
        log(String.format("USB endpoints in 0x%02x, out 0x%02x", epIn.getAddress(), epOut.getAddress()));
        usbRun = true;
        usbThread = new Thread(() -> {
            byte[] buf = new byte[4096];
            // drop anything left over from an earlier session
            while (usbRun && usbConn != null && usbConn.bulkTransfer(epIn, buf, buf.length, 100) > 0) { }
            main.post(() -> emit("state", "s", "ready", "msg", "USB link ready", "via", "usb"));
            while (usbRun) {
                UsbDeviceConnection c = usbConn;
                if (c == null) break;
                int n = c.bulkTransfer(epIn, buf, buf.length, 500);
                if (n > 0) data(Arrays.copyOf(buf, n));
            }
        }, "radiacode-usb");
        usbThread.start();
    }

    private void usbWrite(byte[] req) {
        new Thread(() -> {
            UsbDeviceConnection c = usbConn;
            if (c == null) return;
            int n = c.bulkTransfer(epOut, req, req.length, 3000);
            if (n != req.length) log("USB write sent " + n + " of " + req.length + " bytes");
        }).start();
    }

    // ---------------------------------------------------------------- shutdown
    void disconnect() {
        main.post(() -> { closeAll(); emit("state", "s", "closed", "msg", "Disconnected."); });
    }

    private void closeGatt() {
        ready = false; writing = false; notifyAsked = false; queue.clear(); wr = null;
        if (gatt != null) {
            BluetoothGatt g = gatt;
            gatt = null;
            try { g.disconnect(); } catch (Exception ignored) { }
            try { g.close(); } catch (Exception ignored) { }
        }
    }

    private void closeUsb() {
        usbRun = false;
        if (usbRx != null) { try { ctx.unregisterReceiver(usbRx); } catch (Exception ignored) { } usbRx = null; }
        UsbDeviceConnection c = usbConn;
        usbConn = null;
        if (c != null) {
            try { if (usbIf != null) c.releaseInterface(usbIf); } catch (Exception ignored) { }
            c.close();
        }
    }

    void closeAll() {
        closeGatt();
        closeUsb();
    }
}
