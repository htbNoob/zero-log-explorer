package de.zerolog.explorer;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;
import android.util.Base64;
import android.view.WindowManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hosts the analysis page (assets/index.html) in a WebView and adds what a
 * plain browser page can't do on Android: a file picker for the CSV input,
 * "Share to" / "Open with" for CSV exports, saving result files and copying
 * to the clipboard, and a byte pipe to a Radiacode over Bluetooth LE or USB
 * (DeviceLink) for the Live tab. Files stay on the device. The only network use is
 * httpGet, which reaches nothing but the BfS open-data server and only when the
 * user asks for an official station comparison; no position is sent.
 */
public class MainActivity extends Activity {
    private static final int REQ_OPEN = 1;
    private static final int REQ_SAVE = 2;
    private static final int REQ_PERM = 3;
    private static final int REQ_BT_ON = 4;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private boolean pageReady = false;

    // A CSV handed to the app by another app, waiting for the page to pick it up.
    private volatile String pendingText;
    private volatile String pendingName;
    // Text waiting to be written once the user has chosen where to save it.
    private String saveBuffer;
    private byte[] saveBytes;
    private DeviceLink link;
    // Answers of httpGet, collected by the page with httpTake (too large to pass through evaluateJavascript)
    private final Map<String, String> httpRes = new ConcurrentHashMap<>();
    /** The only host the app may contact: the open data service of the German Federal Office for Radiation Protection. */
    private static final String NET_HOST = "www.imis.bfs.de";
    // What to do once Bluetooth permissions are granted / Bluetooth is switched on.
    private Runnable afterPerm, afterBtOn;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();

        // The page itself never goes online (no web fonts, no trackers); only httpGet below may, and only to BfS.

        s.setBlockNetworkLoads(true);
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);

        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        link = new DeviceLink(this, ev -> runOnUiThread(() ->
                web.evaluateJavascript("window.RCN&&RCN.ev(" + ev.toString() + ")", null)));

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                String scheme = u.getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (ActivityNotFoundException ignored) { }
                    return true;
                }
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                deliverPending();
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                try {
                    startActivityForResult(Intent.createChooser(i, "Open file"), REQ_OPEN);
                } catch (ActivityNotFoundException e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        handleIncoming(getIntent());
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncoming(intent);
    }

    /** Reads a CSV or a track that was shared to the app or opened with it. */
    private void handleIncoming(Intent intent) {
        if (intent == null) return;
        Uri uri = null;
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri == null) {
                CharSequence txt = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                if (txt != null && txt.length() > 0) {
                    pendingText = txt.toString();
                    pendingName = "shared.csv";
                    deliverPending();
                }
                return;
            }
        } else if (Intent.ACTION_VIEW.equals(action)) {
            uri = intent.getData();
        }
        if (uri == null) return;
        final Uri src = uri;
        new Thread(() -> {
            try {
                String text = readText(src);
                pendingName = displayName(src);
                pendingText = text;
                runOnUiThread(this::deliverPending);
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "Could not read the file: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    /** Asks the page to pull the pending file through the bridge. */
    private void deliverPending() {
        if (pageReady && pendingText != null) {
            web.evaluateJavascript(
                "window.zleLoadText&&window.zleLoadText(AndroidBridge.getPendingFile(),AndroidBridge.getPendingName())",
                null);
        }
    }

    private String readText(Uri uri) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new Exception("empty stream");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            byte[] b = out.toByteArray();
            // zip archives (.zrctrk tracks) go to the page as base64; text as is
            if (b.length > 1 && b[0] == 'P' && b[1] == 'K') return "base64:" + Base64.encodeToString(b, Base64.NO_WRAP);
            return new String(b, StandardCharsets.UTF_8);
        }
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null) return n;
            }
        } catch (Exception ignored) { }
        String last = uri.getLastPathSegment();
        return last != null ? last : "shared.csv";
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req == REQ_OPEN) {
            if (fileCallback == null) return;
            Uri[] uris = null;
            if (result == RESULT_OK && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null && clip.getItemCount() > 0) {
                    uris = new Uri[clip.getItemCount()];
                    for (int i = 0; i < clip.getItemCount(); i++) uris[i] = clip.getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    uris = new Uri[]{data.getData()};
                }
            }
            fileCallback.onReceiveValue(uris);
            fileCallback = null;
        } else if (req == REQ_BT_ON) {
            Runnable r = afterBtOn;
            afterBtOn = null;
            if (result == RESULT_OK && r != null) r.run();
            else {
                jsError("Bluetooth stays off.");
                web.evaluateJavascript("window.RCN&&RCN.ev({t:'scanEnd'})", null);
            }
        } else if (req == REQ_SAVE) {
            String text = saveBuffer;
            byte[] bytes = saveBytes;
            saveBuffer = null;
            saveBytes = null;
            if (result != RESULT_OK || data == null || data.getData() == null || (text == null && bytes == null)) return;
            try (OutputStream out = getContentResolver().openOutputStream(data.getData())) {
                if (out == null) throw new Exception("no output stream");
                out.write(bytes != null ? bytes : text.getBytes(StandardCharsets.UTF_8));
                Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "Could not save: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onDestroy() {
        if (link != null) link.closeAll();
        super.onDestroy();
    }

    /** Runtime permissions Bluetooth scanning and connecting need on this Android version. */
    private String[] blePerms() {
        if (Build.VERSION.SDK_INT >= 31)
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        if (Build.VERSION.SDK_INT >= 23)
            return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
        return new String[0];
    }

    private void withBle(Runnable r) {
        List<String> miss = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 23)
            for (String p : blePerms()) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) miss.add(p);
        if (!miss.isEmpty()) {
            afterPerm = () -> withBle(r);
            requestPermissions(miss.toArray(new String[0]), REQ_PERM);
            return;
        }
        if (!link.hasBle()) { jsError("This phone has no Bluetooth LE."); return; }
        if (!link.bleEnabled()) {
            afterBtOn = r;
            try { startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT_ON); }
            catch (Exception e) { jsError("Please switch Bluetooth on."); }
            return;
        }
        if (Build.VERSION.SDK_INT < 31 && Build.VERSION.SDK_INT >= 28) {
            LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (lm != null && !lm.isLocationEnabled())
                jsError("On Android 11 and older, Bluetooth scans only find devices while Location is switched on.");
        }
        r.run();
    }

    private void jsError(String msg) {
        runOnUiThread(() -> web.evaluateJavascript(
                "window.RCN&&RCN.ev({t:'error',msg:" + org.json.JSONObject.quote(msg) + "})", null));
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req != REQ_PERM) return;
        boolean ok = res.length > 0;
        for (int r : res) if (r != PackageManager.PERMISSION_GRANTED) ok = false;
        Runnable r = afterPerm;
        afterPerm = null;
        if (ok && r != null) r.run();
        else if (!ok) {
            jsError("Bluetooth permission was not granted.");
            runOnUiThread(() -> web.evaluateJavascript("window.RCN&&RCN.ev({t:'scanEnd'})", null));
        }
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    /** Methods the page can call as window.AndroidBridge.*. */
    private class Bridge {
        @JavascriptInterface
        public String getPendingFile() {
            String t = pendingText;
            pendingText = null;
            return t == null ? "" : t;
        }

        @JavascriptInterface
        public String getPendingName() {
            String n = pendingName;
            return n == null ? "shared.csv" : n;
        }

        @JavascriptInterface
        public void saveText(String name, String text) {
            runOnUiThread(() -> {
                saveBuffer = text;
                saveBytes = null;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("text/csv");
                i.putExtra(Intent.EXTRA_TITLE, name);
                try {
                    startActivityForResult(i, REQ_SAVE);
                } catch (ActivityNotFoundException e) {
                    saveBuffer = null;
                    Toast.makeText(MainActivity.this, "No app available to save files", Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void saveBinary(String name, String mime, String b64) {
            final byte[] bytes;
            try { bytes = Base64.decode(b64, Base64.DEFAULT); } catch (Exception e) { return; }
            runOnUiThread(() -> {
                saveBytes = bytes;
                saveBuffer = null;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType(mime);
                i.putExtra(Intent.EXTRA_TITLE, name);
                try {
                    startActivityForResult(i, REQ_SAVE);
                } catch (ActivityNotFoundException e) {
                    saveBytes = null;
                    Toast.makeText(MainActivity.this, "No app available to save files", Toast.LENGTH_LONG).show();
                }
            });
        }

        // ---- Live tab: device link (DeviceLink does the work; events come back as RCN.ev) ----
        @JavascriptInterface
        public boolean rcHasBle() { return link.hasBle(); }

        @JavascriptInterface
        public void rcScan(int seconds) { runOnUiThread(() -> withBle(() -> link.scan(Math.max(2, Math.min(30, seconds))))); }

        @JavascriptInterface
        public void rcStopScan() { link.stopScan(); }

        @JavascriptInterface
        public void rcConnect(String address) { runOnUiThread(() -> withBle(() -> link.connectBle(address))); }

        @JavascriptInterface
        public void rcUsb() { link.connectUsb(); }

        @JavascriptInterface
        public void rcWrite(String b64) { link.write(b64); }

        @JavascriptInterface
        public void rcDisconnect() { link.disconnect(); }

        @JavascriptInterface
        public void httpGet(String id, String url) {
            new Thread(() -> {
                String res;
                HttpURLConnection c = null;
                try {
                    URL u = new URL(url);
                    if (!"https".equals(u.getProtocol()) || !NET_HOST.equals(u.getHost()))
                        throw new Exception("only " + NET_HOST + " may be contacted");
                    c = (HttpURLConnection) u.openConnection();
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(45000);
                    c.setInstanceFollowRedirects(false);
                    c.setRequestProperty("Accept", "application/json");
                    int code = c.getResponseCode();
                    if (code != 200) throw new Exception("server answered HTTP " + code);
                    try (InputStream in = c.getInputStream()) {
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            if (out.size() > 20_000_000) throw new Exception("answer too large");
                        }
                        res = "OK:" + new String(out.toByteArray(), StandardCharsets.UTF_8);
                    }
                } catch (Exception e) {
                    res = "ERR:" + (e.getMessage() != null ? e.getMessage() : e.toString());
                } finally {
                    if (c != null) c.disconnect();
                }
                httpRes.put(id, res);
                runOnUiThread(() -> web.evaluateJavascript(
                        "window.ZLE_HTTP&&ZLE_HTTP(" + org.json.JSONObject.quote(id) + ")", null));
            }, "bfs-http").start();
        }

        @JavascriptInterface
        public String httpTake(String id) {
            String r = httpRes.remove(id);
            return r == null ? "ERR:no answer" : r;
        }

        @JavascriptInterface
        public void keepScreenOn(boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        @JavascriptInterface
        public void copyText(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("k bins", text));
            });
        }
    }
}
