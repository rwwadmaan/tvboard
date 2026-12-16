package jo.rwwadmaan.tvboard;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

public class MainActivity extends Activity implements RemoteServer.Host {
    private RemoteServer server;
    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private long lastBack = 0;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); // منع انطفاء الشاشة

        web = new WebView(this);
        web.setBackgroundColor(0xFF090D16);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);                    // localStorage + IndexedDB
        s.setMediaPlaybackRequiresUserGesture(false);    // تشغيل الأذان تلقائياً دون لمس
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setAllowFileAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW); // السماح بروابط الأذان http:// أيضاً

        File media = new File(getFilesDir(), "media");
        media.mkdirs();
        server = new RemoteServer(this, media);
        server.start();

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .addPathHandler("/files/media/", new WebViewAssetLoader.InternalStoragePathHandler(this, media))
                .build();
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }
        });

        // اختيار الملفات (شعارات / ملفات الأذان / نسخة احتياطية) من الذاكرة أو فلاش USB
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                try {
                    startActivityForResult(Intent.createChooser(i, "اختر ملفاً"), 1);
                } catch (Exception e) {
                    fileCallback = null;
                    cb.onReceiveValue(null);
                    Toast.makeText(MainActivity.this, "لا يوجد تطبيق لاختيار الملفات على هذا الجهاز", Toast.LENGTH_LONG).show();
                }
                return true;
            }
        });

        web.addJavascriptInterface(new Object() {
            /** حفظ النسخة الاحتياطية في مجلد التطبيق على كل وحدات التخزين المتاحة (داخلي / SD) */
            @JavascriptInterface
            public String saveBackup(String json) {
                StringBuilder out = new StringBuilder("تم الحفظ في: ");
                boolean any = false;
                for (File d : getExternalFilesDirs(null)) {
                    if (d == null) continue;
                    try (FileOutputStream f = new FileOutputStream(new File(d, "tv_board_backup.json"))) {
                        f.write(json.getBytes(StandardCharsets.UTF_8));
                        out.append(d.getAbsolutePath()).append("  ");
                        any = true;
                    } catch (Exception ignored) {}
                }
                return any ? out.toString() : "تعذر الحفظ";
            }

            /**
             * جلب صفحة نشرة البنك المركزي الأردني (يُسمح بموقع البنك فقط) خارج قيود CORS،
             * ثم تسليم النص للواجهة عبر window.nativeFetchDone.
             */
            @JavascriptInterface
            public void fetchUrl(final String url, final String id) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        String body = "";
                        try {
                            if (!url.startsWith("https://www.cbj.gov.jo/")) throw new Exception("host not allowed");
                            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                            c.setConnectTimeout(15000);
                            c.setReadTimeout(20000);
                            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10) TVBoard");
                            c.setRequestProperty("Accept-Language", "en");
                            InputStream in = c.getInputStream();
                            ByteArrayOutputStream o = new ByteArrayOutputStream();
                            byte[] buf = new byte[16384];
                            int n;
                            while ((n = in.read(buf)) > 0 && o.size() < 3000000) o.write(buf, 0, n);
                            in.close();
                            body = o.toString("UTF-8");
                        } catch (Exception e) {
                            body = "";
                        }
                        final String res = body;
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                web.evaluateJavascript("window.nativeFetchDone(" + JSONObject.quote(id) + "," + JSONObject.quote(res) + ")", null);
                            }
                        });
                    }
                }).start();
            }

            /** يستقبل الإعدادات الحالية من الواجهة ليقدّمها لصفحة الكمبيوتر */
            @JavascriptInterface
            public void setConfig(String json) {
                server.setConfig(json);
            }

            /** عنوان صفحة التحكم من الكمبيوتر */
            @JavascriptInterface
            public String getRemoteInfo() {
                return "http://" + localIp() + ":" + (server.port == 0 ? 8080 : server.port);
            }
        }, "Android");

        web.loadUrl("https://appassets.androidplatform.net/assets/index.html");
        web.requestFocus();
    }

    // ---- RemoteServer.Host ----
    @Override
    public void applyConfig(final String json) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                web.evaluateJavascript("window.applyRemote(" + JSONObject.quote(json) + ")", null);
            }
        });
    }

    @Override
    public void command(final String cmd) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                web.evaluateJavascript("window.remoteCmd&&remoteCmd(" + JSONObject.quote(cmd) + ")", null);
            }
        });
    }

    @Override
    public android.content.res.AssetManager assets() {
        return getAssets();
    }

    private static String localIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {
        }
        return "عنوان-التلفاز";
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == 1 && fileCallback != null) {
            fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
            fileCallback = null;
        } else super.onActivityResult(req, res, data);
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.tvBack?window.tvBack():false", v -> {
            if ("true".equals(v)) return;                // أُغلقت نافذة الإعدادات
            long now = System.currentTimeMillis();
            if (now - lastBack < 2000) finish();
            else {
                lastBack = now;
                Toast.makeText(this, "اضغط رجوع مرة أخرى للخروج", Toast.LENGTH_SHORT).show();
            }
        });
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    protected void onDestroy() {
        if (server != null) server.close();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
