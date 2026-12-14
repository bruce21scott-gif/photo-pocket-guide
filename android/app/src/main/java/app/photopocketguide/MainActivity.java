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
        setContentView(web);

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
                return loader.shouldInterceptRequest(req.getUrl());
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
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return n;
        }
        return null;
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

    /** One camera job at a time: the WU-1a only talks to one connection. */
    final java.util.concurrent.ExecutorService cameraQueue = java.util.concurrent.Executors.newSingleThreadExecutor();

    /** The open live view connection, if live view is on; other camera jobs borrow it. */
    volatile PtpIpClient live;
    volatile boolean liveStop;
    volatile boolean frameShowing;
    Thread liveThread;

    void startLive() {
        if (liveThread != null && liveThread.isAlive()) return;
        liveStop = false;
        liveThread = new Thread(() -> {
            String why = "";
            Network wifi = wifiNetwork();
            if (wifi == null) {
                answer("ppgLiveStopped", CameraSettings.Report.q("The phone isn't on the camera's Wi-Fi."));
                return;
            }
            PtpIpClient cam = new PtpIpClient(wifi.getSocketFactory(), cameraAddress(wifi), 5000);
            try {
                cam.connect(phoneId(), "Photo Pocket Guide");
                String no = cam.liveViewProhibited();
                if (no != null) throw new java.io.IOException("Live view can't start: " + no + ".");
                cam.startLiveView();
                live = cam;
                answer("ppgLiveStarted", CameraSettings.Report.q(cam.cameraName));
                long lastMeter = 0;
                while (!liveStop && !cam.broken) {
                    byte[] jpg = cam.liveViewFrame();
                    if (jpg != null && !frameShowing) {
                        frameShowing = true;
                        final String js = "window.ppgLiveFrame&&window.ppgLiveFrame(\"" + android.util.Base64.encodeToString(jpg, android.util.Base64.NO_WRAP) + "\")";
                        runOnUiThread(() -> web.evaluateJavascript(js, v -> frameShowing = false));
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastMeter > 1000) {
                        lastMeter = now;
                        answer("ppgLiveMeter", CameraSettings.exposure(cam));
                    }
                    Thread.sleep(jpg == null ? 60 : 120);
                }
                if (cam.broken) why = "The camera stopped answering.";
            } catch (Exception e) {
                why = e.getMessage() == null ? e.toString() : e.getMessage();
            } finally {
                live = null;
                synchronized (cam) { } // let a borrowed job finish its current step
                if (!cam.broken) cam.endLiveView();
                cam.close();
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
        stopLive();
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

        /** Fetches the newest photo's preview. Answers via window.ppgCameraPhoto(info). */
        @JavascriptInterface
        public void latestPhoto() {
            cameraQueue.execute(() -> {
                String result;
                try {
                    Network wifi = wifiNetwork();
                    result = wifi == null
                            ? "{\"connected\":false,\"error\":\"The phone isn't on the camera's Wi-Fi.\"}"
                            : CameraSettings.latestPhoto(live, wifi.getSocketFactory(), cameraAddress(wifi), phoneId());
                } catch (Exception e) {
                    result = "{\"connected\":false,\"error\":" + CameraSettings.Report.q("Something went wrong: " + e) + "}";
                }
                answer("ppgCameraPhoto", result);
            });
        }

        /** Reads the lens and focal length. Answers via window.ppgCameraLens(info). */
        @JavascriptInterface
        public void readLens() {
            cameraQueue.execute(() -> {
                String result;
                try {
                    Network wifi = wifiNetwork();
                    if (wifi == null) {
                        result = "{\"connected\":false,\"error\":\"The phone isn't on the camera's Wi-Fi.\"}";
                    } else {
                        result = CameraSettings.readLens(live, wifi.getSocketFactory(), cameraAddress(wifi), phoneId());
                    }
                } catch (Exception e) {
                    result = "{\"connected\":false,\"error\":" + CameraSettings.Report.q("Something went wrong: " + e) + "}";
                }
                answer("ppgCameraLens", result);
            });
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

        /** Called by the page with JSON {iso, f, shutter, wb, host}. Answers via window.ppgCameraResult(report). */
        @JavascriptInterface
        public void send(final String json) {
            cameraQueue.execute(() -> {
                String result;
                try {
                    JSONObject o = new JSONObject(json);
                    CameraSettings.Request r = new CameraSettings.Request();
                    r.iso = o.optInt("iso", 0);
                    r.fNumber = o.optDouble("f", 0);
                    r.shutterSeconds = o.optDouble("shutter", 0);
                    r.whiteBalance = o.optString("wb", "");
                    Network wifi = wifiNetwork();
                    if (wifi == null) {
                        CameraSettings.Report rep = new CameraSettings.Report();
                        rep.error = "The phone isn't on Wi-Fi. Turn on the camera's Wi-Fi (or the WU-1a) and join its network (Nikon_WU…) first.";
                        result = rep.toJson();
                    } else {
                        String host = o.optString("host", "");
                        if (host.isEmpty()) host = cameraAddress(wifi);
                        result = CameraSettings.send(live, wifi.getSocketFactory(), host, phoneId(), r).toJson();
                    }
                } catch (Exception e) {
                    CameraSettings.Report rep = new CameraSettings.Report();
                    rep.error = "Something went wrong: " + e;
                    result = rep.toJson();
                }
                answer("ppgCameraResult", result);
            });
        }
    }
}
