package app.photopocketguide;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.RouteInfo;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.UUID;

/**
 * Photo Pocket Guide for Android: the same page as the web app, bundled offline, plus a
 * "Send to camera" bridge that sets ISO, aperture, shutter and white balance on a Nikon
 * over the WU-1a (PTP/IP over Wi-Fi).
 */
public class MainActivity extends Activity {

    static final String HOST = "appassets.androidplatform.net";
    static final String START = "https://" + HOST + "/assets/index.html";
    static final int PICK_FILE = 1;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        web = new WebView(this);
        // Android 15 draws apps under the status and navigation bars; keep the page clear of them.
        final android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.addView(web);
        setContentView(root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsets(android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
                v.setPadding(i.left, i.top, i.right, i.bottom);
            } else {
                v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .setDomain(HOST)
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                // Live view frames are served straight from memory, so no big strings go through JavaScript.
                if (HOST.equals(u.getHost()) && "/live/frame.jpg".equals(u.getPath())) {
                    byte[] f = latestFrame;
                    java.util.Map<String, String> h = new java.util.HashMap<>();
                    h.put("Cache-Control", "no-store");
                    if (f == null) {
                        return new WebResourceResponse("image/jpeg", null, 404, "No frame", h, new java.io.ByteArrayInputStream(new byte[0]));
                    }
                    return new WebResourceResponse("image/jpeg", null, 200, "OK", h, new java.io.ByteArrayInputStream(f));
                }
                return loader.shouldInterceptRequest(u);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (HOST.equals(u.getHost())) return false;
                // Tip cards and other links open in the phone's browser.
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (ActivityNotFoundException ignored) { }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                try {
                    startActivityForResult(p.createIntent(), PICK_FILE);
                } catch (ActivityNotFoundException e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        web.addJavascriptInterface(new CameraBridge(), "PPGCamera");
        startIdleCheck();
        holdCameraWifi();

        if (saved != null) web.restoreState(saved);
        else web.loadUrl(START);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == PICK_FILE && fileCallback != null) {
            fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
            fileCallback = null;
        } else {
            super.onActivityResult(req, res, data);
        }
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    /** A stable id for this phone, so the camera sees the same "device" each time. */
    UUID phoneId() {
        SharedPreferences p = getSharedPreferences("camera", MODE_PRIVATE);
        String id = p.getString("guid", null);
        if (id == null) {
            id = UUID.randomUUID().toString();
            p.edit().putString("guid", id).apply();
        }
        return UUID.fromString(id);
    }

    /**
     * The camera's Wi-Fi has no internet, so Android may send traffic over mobile data instead.
     * Use the Wi-Fi network explicitly.
     */
    Network wifiNetwork() {
        Network held = cameraNet;
        if (held != null) return held;
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return n;
        }
        return null;
    }

    // ---------- keeping the camera's Wi-Fi up ----------
    //
    // The camera's Wi-Fi has no internet. Without an app asking for it, Android may drop it or
    // switch to mobile data, and Wi-Fi power saving can stall the link. So while the app is open we
    // request that Wi-Fi network (without needing internet), bind the app to it, and hold a Wi-Fi lock.

    volatile Network cameraNet;
    ConnectivityManager.NetworkCallback netCallback;
    WifiManager.WifiLock wifiLock;

    void holdCameraWifi() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) { cameraNet = n; }
                @Override public void onLost(Network n) {
                    if (n.equals(cameraNet)) { cameraNet = null; PtpIpClient c = link; if (c != null) c.abort(); }
                }
            };
            cm.requestNetwork(req, netCallback);
        } catch (Exception ignored) { }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            wifiLock = wm.createWifiLock(android.os.Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ppg-camera");
            wifiLock.setReferenceCounted(false);
        } catch (Exception ignored) { }
    }

    @Override
    protected void onResume() {
        super.onResume();
        try { if (wifiLock != null) wifiLock.acquire(); } catch (Exception ignored) { }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) { }
        try { if (netCallback != null) ((ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).unregisterNetworkCallback(netCallback); } catch (Exception ignored) { }
    }

    /** Keeps the phone screen on while the camera screen is open, so the phone sleeping doesn't cut the link. */
    void keepScreenOn(boolean on) {
        runOnUiThread(() -> {
            if (on) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }

    /** The camera adaptor is the Wi-Fi network's gateway (normally 192.168.1.1 on the WU-1a). */
    String cameraAddress(Network n) {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        LinkProperties lp = cm.getLinkProperties(n);
        if (lp != null) {
            for (RouteInfo r : lp.getRoutes()) {
                InetAddress g = r.getGateway();
                if (g instanceof Inet4Address && !g.isAnyLocalAddress()) return g.getHostAddress();
            }
        }
        return "192.168.1.1";
    }

    // ---------- one shared camera connection ----------
    //
    // The WU-1a is slow and only talks to one connection, and Nikon bodies dislike quick
    // reconnects. So we keep one session open while the Send to camera screen is in use and run
    // every camera job on one background thread. A watchdog cuts a job that hangs, so the queue
    // (and the screen) never stays stuck; the next job reconnects.

    final java.util.concurrent.ExecutorService cameraQueue = java.util.concurrent.Executors.newSingleThreadExecutor();
    final java.util.concurrent.ScheduledExecutorService watchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    static final long JOB_LIMIT_MS = 40000, IDLE_CLOSE_MS = 10 * 60000, PING_MS = 8000;
    volatile long lastPing;

    volatile PtpIpClient link;
    volatile long lastUse;
    volatile boolean liveStop, livePause;
    volatile byte[] latestFrame;
    Thread liveThread;

    /** The open camera session, connecting if needed. Runs on the camera thread. */
    PtpIpClient link() throws java.io.IOException {
        PtpIpClient c = link;
        if (c != null && !c.broken) return c;
        keepScreenOn(true);
        dropLink();
        Network wifi = wifiNetwork();
        if (wifi == null) throw new java.io.IOException("the phone isn't on the camera's Wi-Fi. Turn on the camera's Wi-Fi (or the WU-1a) and join its network (Nikon_WU…) first");
        c = new PtpIpClient(wifi.getSocketFactory(), cameraAddress(wifi), 5000);
        try {
            c.connect(phoneId(), "Photo Pocket Guide");
        } catch (java.io.IOException e) {
            c.abort();
            throw e;
        }
        link = c;
        return c;
    }

    void dropLink() {
        PtpIpClient c = link;
        link = null;
        if (c != null) {
            if (c.broken) c.abort();
            else c.close();
        }
    }

    interface Job { String run(PtpIpClient cam) throws Exception; }
    interface Fail { String json(String message); }

    /** Runs a camera job on the camera thread with a time limit, then answers the page. */
    void job(String answerFn, Job job, Fail fail) {
        cameraQueue.execute(() -> {
            final PtpIpClient[] used = new PtpIpClient[1];
            java.util.concurrent.ScheduledFuture<?> guard = watchdog.schedule(() -> {
                PtpIpClient c = used[0];
                if (c != null) c.abort(); // unblocks the stuck read
            }, JOB_LIMIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            String result;
            try {
                PtpIpClient cam = link();
                used[0] = cam;
                result = job.run(cam);
                if (cam.broken) dropLink();
            } catch (Exception e) {
                // Only a lost connection closes the session; a "no" from the camera keeps it (and live view) going.
                if (used[0] == null || used[0].broken) dropLink();
                String m = e.getMessage() == null ? e.toString() : e.getMessage();
                result = fail.json("Couldn't reach the camera: " + m + ".");
            } finally {
                guard.cancel(false);
                lastUse = System.currentTimeMillis();
            }
            answer(answerFn, result);
        });
    }

    static String failJson(String message) {
        return "{\"connected\":false,\"error\":" + CameraSettings.Report.q(message) + "}";
    }

    void startIdleCheck() {
        watchdog.scheduleWithFixedDelay(() -> cameraQueue.execute(() -> {
            boolean liveOn = liveThread != null && liveThread.isAlive();
            long now = System.currentTimeMillis();
            PtpIpClient c = link;
            if (c == null || liveOn) return;
            if (now - lastUse > IDLE_CLOSE_MS) { dropLink(); keepScreenOn(false); return; }
            // Keep-alive, so the camera and the adaptor don't drop an idle session.
            if (now - Math.max(lastUse, lastPing) > PING_MS) {
                lastPing = now;
                try { c.ping(); } catch (Exception e) { if (c.broken) dropLink(); }
            }
        }), 5, 5, java.util.concurrent.TimeUnit.SECONDS);
    }

    // ---------- live view ----------

    void startLive() {
        if (liveThread != null && liveThread.isAlive()) return;
        liveStop = false;
        liveThread = new Thread(() -> {
            String why = "";
            PtpIpClient cam = null;
            try {
                // Connect and start live view on the camera thread, so it doesn't clash with other jobs.
                final PtpIpClient[] got = new PtpIpClient[1];
                final String[] err = new String[1];
                cameraQueue.submit(() -> {
                    try {
                        PtpIpClient c = link();
                        String no = c.liveViewProhibited();
                        if (no != null) throw new java.io.IOException("live view can't start: " + no);
                        c.startLiveView();
                        got[0] = c;
                    } catch (Exception e) {
                        dropLink();
                        err[0] = e.getMessage() == null ? e.toString() : e.getMessage();
                    }
                }).get(JOB_LIMIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (got[0] == null) throw new java.io.IOException(err[0] == null ? "the camera didn't answer" : err[0]);
                cam = got[0];
                answer("ppgLiveStarted", CameraSettings.Report.q(cam.cameraName));
                long lastMeter = 0;
                int pause = 150;
                while (!liveStop && !cam.broken && cam == link) {
                    if (livePause) { lastUse = System.currentTimeMillis(); Thread.sleep(100); continue; } // a photo is being taken
                    long t0 = System.currentTimeMillis();
                    byte[] jpg = cam.liveViewFrame();
                    long took = System.currentTimeMillis() - t0;
                    // Back off when frames come slowly, so other jobs still get the camera.
                    pause = (int) Math.max(150, Math.min(1000, took));
                    long now = System.currentTimeMillis();
                    if (jpg != null) latestFrame = jpg; // the page fetches it from /live/frame.jpg
                    if (now - lastMeter > 3000) {
                        lastMeter = now;
                        answer("ppgLiveMeter", CameraSettings.exposure(cam));
                    }
                    lastUse = now;
                    Thread.sleep(pause);
                }
                if (cam.broken) why = "The camera stopped answering.";
            } catch (java.util.concurrent.TimeoutException e) {
                why = "The camera didn't answer.";
            } catch (Exception e) {
                Throwable c = e.getCause() != null ? e.getCause() : e;
                why = c.getMessage() == null ? c.toString() : c.getMessage();
                if (!why.isEmpty()) why = "Live view stopped: " + why + ".";
            } finally {
                latestFrame = null;
                final PtpIpClient c = cam;
                if (c != null) cameraQueue.execute(() -> {
                    if (!c.broken) c.endLiveView();
                    else dropLink();
                });
            }
            answer("ppgLiveStopped", CameraSettings.Report.q(why));
        }, "live-view");
        liveThread.start();
    }

    void stopLive() {
        liveStop = true;
    }

    @Override
    protected void onPause() {
        super.onPause();
        keepScreenOn(false);
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) { }
        stopLive();
        cameraQueue.execute(this::dropLink);
    }

    void answer(String fn, String json) {
        final String js = "window." + fn + "&&window." + fn + "(" + json + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    class CameraBridge {
        @JavascriptInterface
        public void startLiveView() {
            startLive();
        }

        @JavascriptInterface
        public void stopLiveView() {
            stopLive();
        }

        /** The page closed the Send to camera screen: let go of the camera. */
        @JavascriptInterface
        public void disconnect() {
            stopLive();
            keepScreenOn(false);
            cameraQueue.execute(MainActivity.this::dropLink);
        }

        /** Takes a photo. Answers via window.ppgCameraShot({ok, error}). */
        @JavascriptInterface
        public void capture() {
            job("ppgCameraShot", cam -> {
                boolean live = liveThread != null && liveThread.isAlive() && !liveStop;
                String why;
                if (!live) why = cam.capture();
                else {
                    // Leave live view, shoot, then go back into it. Shooting straight from live view
                    // fails on some bodies (the D7100 answers 0xA004 and then stops responding).
                    livePause = true; // hold the live frames meanwhile
                    try {
                        Thread.sleep(200);
                        cam.endLiveView();
                        cam.waitReady(3000);
                        why = cam.capture();
                        if (!cam.broken) {
                            for (int i = 0; i < 20; i++) { // up to ~4 s for the camera to finish with the photo
                                String no = cam.liveViewProhibited();
                                if (no == null || !no.contains("still taking")) break;
                                Thread.sleep(200);
                            }
                            try { cam.startLiveView(); } catch (PtpIpClient.PtpException ignored) { }
                        }
                    } finally {
                        livePause = false;
                    }
                }
                return why == null ? "{\"connected\":true,\"ok\":true}"
                        : "{\"connected\":true,\"ok\":false,\"error\":" + CameraSettings.Report.q("No photo: " + why + ".") + "}";
            }, MainActivity::failJson);
        }

        /** Live view tap-to-focus at (x, y), each 0..1 across the picture. Answers via window.ppgCameraFocus({ok, error}). */
        @JavascriptInterface
        public void focusAt(double x, double y) {
            job("ppgCameraFocus", cam -> {
                String why = cam.focusAt(x, y);
                return why == null ? "{\"connected\":true,\"ok\":true}"
                        : "{\"connected\":true,\"ok\":false,\"error\":" + CameraSettings.Report.q("Not focused: " + why + ".") + "}";
            }, MainActivity::failJson);
        }

        /**
         * Tap-to-focus after the aperture changed: Nikon live view keeps the aperture it started with,
         * so restart live view (the lens stops down to the new aperture, showing its depth of field), then focus.
         */
        @JavascriptInterface
        public void focusAtFresh(double x, double y) {
            job("ppgCameraFocus", cam -> {
                boolean live = liveThread != null && liveThread.isAlive() && !liveStop;
                if (live) {
                    livePause = true;
                    try {
                        cam.endLiveView();
                        cam.waitReady(3000);
                        cam.startLiveView();
                        PtpIpClient.sleep(300);
                    } finally {
                        livePause = false;
                    }
                }
                String why = cam.focusAt(x, y);
                return why == null ? "{\"connected\":true,\"ok\":true,\"fresh\":true}"
                        : "{\"connected\":true,\"ok\":false,\"error\":" + CameraSettings.Report.q("Not focused: " + why + ".") + "}";
            }, MainActivity::failJson);
        }

        /** Fetches the newest photo's preview. Answers via window.ppgCameraPhoto(info). */
        @JavascriptInterface
        public void latestPhoto() {
            job("ppgCameraPhoto", cam -> CameraSettings.latestPhoto(cam, null, null, null), MainActivity::failJson);
        }

        /** Reads the lens and focal length. Answers via window.ppgCameraLens(info). */
        @JavascriptInterface
        public void readLens() {
            job("ppgCameraLens", cam -> CameraSettings.readLens(cam, null, null, null), MainActivity::failJson);
        }

        /** Whose copy this is: "bruce" or "greg". */
        @JavascriptInterface
        public String edition() {
            return BuildConfig.EDITION;
        }

        @JavascriptInterface
        public boolean available() {
            return true;
        }

        /** Called by the page with JSON {iso, f, shutter, wb}. Answers via window.ppgCameraResult(report). */
        @JavascriptInterface
        public void send(final String json) {
            job("ppgCameraResult", cam -> {
                JSONObject o = new JSONObject(json);
                CameraSettings.Request r = new CameraSettings.Request();
                r.iso = o.optInt("iso", 0);
                r.fNumber = o.optDouble("f", 0);
                r.shutterSeconds = o.optDouble("shutter", 0);
                r.whiteBalance = o.optString("wb", "");
                return CameraSettings.send(cam, null, null, null, r).toJson();
            }, m -> {
                CameraSettings.Report rep = new CameraSettings.Report();
                rep.error = m;
                return rep.toJson();
            });
        }
    }
}
