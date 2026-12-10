package com.masjid.jadwalstb;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;

public class MainActivity extends Activity {
    private WebView webView;
    private ServerSocket serverSocket;
    private volatile boolean isRunning = true;
    private SharedPreferences prefs;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("STB_BO_PREFS_V5", Context.MODE_PRIVATE);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUI();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            try {
                Intent overlayIntent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivityForResult(overlayIntent, 2002);
            } catch (Exception ignored) {}
        }

        webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient());

        startLocalBackOfficeServer();
        webView.loadUrl("file:///android_asset/index.html");
    }

    public class AndroidBridge {
        @JavascriptInterface
        public String getLocalIpUrl() {
            String ip = getDeviceIpAddress();
            return "http://" + ip + ":8080";
        }

        @JavascriptInterface
        public String getConfigJson() {
            return prefs.getString("config_json", "");
        }

        @JavascriptInterface
        public void saveConfigJson(String json) {
            prefs.edit().putString("config_json", json).apply();
        }
    }

    private String getDeviceIpAddress() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            for (NetworkInterface intf : Collections.list(interfaces)) {
                Enumeration<InetAddress> addrs = intf.getInetAddresses();
                for (InetAddress addr : Collections.list(addrs)) {
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "192.168.1.x";
    }

    private String getSavedAdminPassword() {
        try {
            String cfg = prefs.getString("config_json", "{}");
            JSONObject obj = new JSONObject(cfg);
            String pass = obj.optString("adminPassword", "123456");
            return pass.isEmpty() ? "123456" : pass;
        } catch (Exception e) {
            return "123456";
        }
    }

    private void startLocalBackOfficeServer() {
        new Thread(() -> {
            try {
                serverSocket = new ServerSocket(8080);
                while (isRunning) {
                    Socket client = serverSocket.accept();
                    handleClient(client);
                }
            } catch (Exception ignored) {}
        }).start();
    }

    private void handleClient(Socket client) {
        new Thread(() -> {
            try {
                InputStream in = new BufferedInputStream(client.getInputStream());
                ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
                int b, prev1 = 0, prev2 = 0, prev3 = 0;
                while ((b = in.read()) != -1) {
                    headerBuf.write(b);
                    if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') break;
                    prev3 = prev2; prev2 = prev1; prev1 = b;
                }
                String headers = headerBuf.toString("UTF-8");
                String[] lines = headers.split("\r\n");
                if (lines.length == 0) { client.close(); return; }

                String requestLine = lines[0];
                int contentLength = 0;
                String authHeader = "";
                for (String line : lines) {
                    String lower = line.toLowerCase();
                    if (lower.startsWith("content-length:")) {
                        contentLength = Integer.parseInt(line.substring(15).trim());
                    } else if (lower.startsWith("x-admin-pass:")) {
                        authHeader = line.substring(13).trim();
                    }
                }

                byte[] bodyBytes = new byte[contentLength];
                int readTotal = 0;
                while (readTotal < contentLength) {
                    int r = in.read(bodyBytes, readTotal, contentLength - readTotal);
                    if (r == -1) break;
                    readTotal += r;
                }
                String body = new String(bodyBytes, StandardCharsets.UTF_8);

                OutputStream out = client.getOutputStream();
                String currentPass = getSavedAdminPassword();

                if (requestLine.startsWith("POST /api/login")) {
                    JSONObject req = new JSONObject(body);
                    String inputPass = req.optString("password", "");
                    if (currentPass.equals(inputPass)) {
                        sendResponse(out, "200 OK", "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
                    } else {
                        sendResponse(out, "401 Unauthorized", "application/json", "{\"ok\":false,\"error\":\"Password Admin Salah!\"}".getBytes(StandardCharsets.UTF_8));
                    }
                } else if (requestLine.startsWith("GET /api/config")) {
                    if (!currentPass.equals(authHeader)) {
                        sendResponse(out, "401 Unauthorized", "application/json", "{\"error\":\"Unauthorized\"}".getBytes(StandardCharsets.UTF_8));
                    } else {
                        String cfg = prefs.getString("config_json", "{}");
                        sendResponse(out, "200 OK", "application/json", cfg.getBytes(StandardCharsets.UTF_8));
                    }
                } else if (requestLine.startsWith("POST /api/config")) {
                    if (!currentPass.equals(authHeader)) {
                        sendResponse(out, "401 Unauthorized", "application/json", "{\"error\":\"Unauthorized\"}".getBytes(StandardCharsets.UTF_8));
                    } else {
                        prefs.edit().putString("config_json", body).apply();
                        runOnUiThread(() -> {
                            if (webView != null) {
                                webView.evaluateJavascript("if(window.reloadFromAndroidBridge) window.reloadFromAndroidBridge();", null);
                            }
                        });
                        sendResponse(out, "200 OK", "application/json", "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
                    }
                } else {
                    byte[] htmlBytes = readAssetBytes("bo.html");
                    sendResponse(out, "200 OK", "text/html; charset=utf-8", htmlBytes);
                }
                client.close();
            } catch (Exception ignored) {}
        }).start();
    }

    private byte[] readAssetBytes(String filename) {
        try (InputStream is = getAssets().open(filename);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Exception e) {
            return "<h1>Back Office Error</h1>".getBytes(StandardCharsets.UTF_8);
        }
    }

    private void sendResponse(OutputStream out, String status, String contentType, byte[] data) throws Exception {
        String respHeader = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(respHeader.getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.flush();
    }

    private void hideSystemUI() {
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_FULLSCREEN
        );
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUI();
    }

    @Override
    protected void onDestroy() {
        isRunning = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView.canGoBack()) {
            webView.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }
}
