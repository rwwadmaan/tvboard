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
    private volatile String pin = "1234";
    public volatile int port = 0;

    public RemoteServer(Host host, File mediaDir) {
        this.host = host;
        this.mediaDir = mediaDir;
        mediaDir.mkdirs();
        setDaemon(true);
    }

    public void setConfig(String json) {
        config = json;
        try {
            pin = new JSONObject(json).optString("remotePin", "1234");
        } catch (Exception ignored) {
        }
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
                if (!pin.equals(h.get("x-pin"))) {
                    send(s, 401, "text/plain", "pin".getBytes());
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
