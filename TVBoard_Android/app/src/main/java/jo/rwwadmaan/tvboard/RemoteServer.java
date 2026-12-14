package jo.rwwadmaan.tvboard;

import android.content.res.AssetManager;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * خادم HTTP صغير داخل التطبيق: يقدّم صفحة الإعدادات لمتصفح الكمبيوتر على الشبكة المحلية،
 * ويستقبل الإعدادات والملفات (شعارات/خلفيات/أذان) ويحميها برمز PIN.
 */
public class RemoteServer extends Thread {

    public interface Host {
        void applyConfig(String json);
        void command(String cmd);
        AssetManager assets();
    }

    private final Host host;
    private final File mediaDir;
    private ServerSocket server;
    private volatile String config = "{}";

    // كلمة المرور تُخزَّن مُشفَّرة فقط (SHA-256 ملحَّح، 5000 دورة) وتطابق خوارزمية الواجهة تماماً
    private static final String DEF_SALT = "tvb2-default-salt-9d1f";
    private static final String DEF_HASH = "51b0247bfa69e6a1428b9a982d09e042418f9d585429b7409fd7a492526c481a";
    private volatile String salt = DEF_SALT;
    private volatile String hash = DEF_HASH;
    private String okPw = null;      // آخر كلمة مرور صحيحة (تسريع الطلبات المتتالية)
    private int fails = 0;
    private long lockUntil = 0;
    public volatile int port = 0;

    public RemoteServer(Host host, File mediaDir) {
        this.host = host;
        this.mediaDir = mediaDir;
        mediaDir.mkdirs();
        setDaemon(true);
    }

    public void setConfig(String json) {
        config = json;
        synchronized (this) {
            okPw = null;
            try {
                JSONObject o = new JSONObject(json).optJSONObject("pw");
                if (o != null && o.optString("s").length() > 0 && o.optString("h").length() > 0) {
                    salt = o.getString("s");
                    hash = o.getString("h");
                } else {
                    salt = DEF_SALT;
                    hash = DEF_HASH;
                }
            } catch (Exception ignored) {
            }
        }
    }

    static String hashPw(String salt, String pw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest((salt + ":" + pw).getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 5000; i++) h = md.digest(h);
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 0 = صحيحة، 1 = خاطئة، 2 = محظور مؤقتاً بعد محاولات كثيرة */
    private synchronized int auth(String pw) {
        long now = System.currentTimeMillis();
        if (now < lockUntil) return 2;
        if (pw == null || pw.isEmpty()) return 1;
        if (pw.equals(okPw)) return 0;
        if (hashPw(salt, pw).equals(hash)) {
            okPw = pw;
            fails = 0;
            return 0;
        }
        if (++fails >= 5) {
            fails = 0;
            lockUntil = now + 300000;
            return 2;
        }
        return 1;
    }

    @Override
    public void run() {
        for (int p = 8080; p < 8090 && server == null; p++) {
            try {
                server = new ServerSocket(p);
                port = p;
            } catch (IOException ignored) {
            }
        }
        if (server == null) return;
        while (!server.isClosed()) {
            try {
                final Socket s = server.accept();
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        handle(s);
                    }
                }).start();
            } catch (IOException e) {
                break;
            }
        }
    }

    public void close() {
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            String reqLine = readLine(in);
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0], target = parts[1];

            Map<String, String> h = new HashMap<String, String>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int i = line.indexOf(':');
                if (i > 0) h.put(line.substring(0, i).trim().toLowerCase(Locale.ROOT), line.substring(i + 1).trim());
            }
            int len = 0;
            if (h.containsKey("content-length")) {
                try {
                    len = Integer.parseInt(h.get("content-length"));
                } catch (Exception ignored) {
                }
            }
            if (len > 40 * 1024 * 1024) {
                send(s, 413, "text/plain", "too large".getBytes());
                return;
            }
            byte[] body = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(body, off, len - off);
                if (n < 0) break;
                off += n;
            }

            String path = target, query = "";
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                query = target.substring(q + 1);
            }

            if (method.equals("GET") && (path.equals("/") || path.equals("/index.html"))) {
                serveIndex(s);
            } else if (path.startsWith("/api/")) {
                int a = auth(h.get("x-pin"));
                if (a == 2) {
                    send(s, 429, "text/plain", "locked".getBytes());
                } else if (a == 1) {
                    send(s, 401, "text/plain", "pw".getBytes());
                } else {
                    route(s, method, path, query, body);
                }
            } else {
                send(s, 404, "text/plain", "not found".getBytes());
            }
        } catch (Exception ignored) {
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void route(Socket s, String method, String path, String query, byte[] body) throws IOException {
        if (path.equals("/api/config")) {
            if (method.equals("GET")) {
                send(s, 200, "application/json; charset=utf-8", config.getBytes(StandardCharsets.UTF_8));
            } else {
                String j = new String(body, StandardCharsets.UTF_8);
                setConfig(j);
                host.applyConfig(j);
                send(s, 200, "text/plain", "ok".getBytes());
            }
        } else if (path.equals("/api/cmd")) {
            host.command(param(query, "c"));
            send(s, 200, "text/plain", "ok".getBytes());
        } else if (path.equals("/api/upload")) {
            String name = param(query, "name");
            String ext = "bin";
            int d = name.lastIndexOf('.');
            if (d >= 0) {
                String e = name.substring(d + 1).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
                if (e.length() > 0 && e.length() <= 5) ext = e;
            }
            String fn = Long.toString(System.currentTimeMillis(), 36) + new Random().nextInt(9999) + "." + ext;
            FileOutputStream f = new FileOutputStream(new File(mediaDir, fn));
            try {
                f.write(body);
            } finally {
                f.close();
            }
            send(s, 200, "application/json", ("{\"url\":\"/files/media/" + fn + "\"}").getBytes());
        } else {
            send(s, 404, "text/plain", "not found".getBytes());
        }
    }

    private void serveIndex(Socket s) throws IOException {
        InputStream a = host.assets().open("index.html");
        try {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = a.read(buf)) > 0) o.write(buf, 0, n);
            send(s, 200, "text/html; charset=utf-8", o.toByteArray());
        } finally {
            a.close();
        }
    }

    private static void send(Socket s, int code, String type, byte[] data) throws IOException {
        String head = "HTTP/1.1 " + code + " X\r\nContent-Type: " + type + "\r\nContent-Length: " + data.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        OutputStream o = s.getOutputStream();
        o.write(head.getBytes(StandardCharsets.UTF_8));
        o.write(data);
        o.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString("UTF-8");
    }

    private static String param(String q, String k) {
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0 && kv.substring(0, i).equals(k)) {
                try {
                    return URLDecoder.decode(kv.substring(i + 1), "UTF-8");
                } catch (Exception e) {
                    return "";
                }
            }
        }
        return "";
    }
}
