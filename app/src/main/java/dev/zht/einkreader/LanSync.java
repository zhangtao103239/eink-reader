package dev.zht.einkreader;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 局域网双机同步（同一 Wi-Fi，无需服务器/账号）：
 *  - 一台手机开启「共享」→ 启动临时 HTTP(默认 45872) + UDP 发现应答(45871)
 *  - 另一台点「发现并同步」→ UDP 广播找设备 → 选中后 POST /sync 双向合并进度与缺失书籍 */
final class LanSync {
    static final int DISCOVERY_PORT = 45871;
    static final int HTTP_PORT = 45872;
    private static final String MAGIC = "EINKREADER_DISCOVER/1";
    private static final String TAG = "LanSync";

    static final class Device {
        final String ip;
        final String name;
        final int port;
        final int books;

        Device(String ip, String name, int port, int books) {
            this.ip = ip;
            this.name = name;
            this.port = port;
            this.books = books;
        }

        @Override public String toString() {
            return name + "（" + ip + ":" + port + "，" + books + " 本）";
        }
    }

    private static volatile boolean running;
    private static volatile int httpPort = HTTP_PORT;
    private static ServerSocket serverSocket;
    private static DatagramSocket discoverySocket;
    private static Thread serverThread, discoveryThread;
    private static Context appCtx;

    private LanSync() {}

    static boolean isRunning() { return running; }

    static int activePort() { return httpPort; }

    static synchronized String start(Context c) {
        appCtx = c.getApplicationContext();
        if (running) return localIp() + ":" + httpPort;
        try {
            ServerSocket ss = null;
            int port = HTTP_PORT;
            for (int i = 0; i < 10; i++) {
                try {
                    ss = new ServerSocket(port);
                    break;
                } catch (Throwable t) {
                    port++;
                }
            }
            if (ss == null) return null;
            serverSocket = ss;
            httpPort = port;
            running = true;
            final int usePort = port;
            serverThread = new Thread(new Runnable() {
                @Override public void run() { acceptLoop(serverSocket, usePort); }
            }, "LanSync-HTTP");
            serverThread.setDaemon(true);
            serverThread.start();
            discoveryThread = new Thread(new Runnable() {
                @Override public void run() { discoveryLoop(); }
            }, "LanSync-UDP");
            discoveryThread.setDaemon(true);
            discoveryThread.start();
            Log.i(TAG, "server started ip=" + localIp() + " port=" + port);
            return localIp() + ":" + port;
        } catch (Throwable t) {
            Log.e(TAG, "start failed", t);
            stop();
            return null;
        }
    }

    static synchronized void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Throwable ignored) {}
        try { if (discoverySocket != null) discoverySocket.close(); } catch (Throwable ignored) {}
        serverSocket = null;
        discoverySocket = null;
    }

    static String deviceName() {
        String m = Build.MODEL == null ? "Android" : Build.MODEL.trim();
        return m.isEmpty() ? "Android" : m;
    }

    static String localIp() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;
                String n = ni.getName() == null ? "" : ni.getName().toLowerCase();
                if (n.startsWith("rmnet") || n.startsWith("tun") || n.startsWith("utun") || n.startsWith("dummy")) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress() && a.getAddress().length == 4) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "0.0.0.0";
    }

    // ---------------- UDP 发现 ----------------

    private static void discoveryLoop() {
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket(null);
            ds.setReuseAddress(true);
            ds.bind(new java.net.InetSocketAddress(DISCOVERY_PORT));
            ds.setSoTimeout(1000);
            discoverySocket = ds;
            byte[] buf = new byte[512];
            while (running) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    ds.receive(p);
                } catch (SocketTimeoutException te) {
                    continue;
                } catch (Throwable t) {
                    if (!running) break;
                    continue;
                }
                String req = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8).trim();
                if (!MAGIC.equals(req)) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("app", "einkreader");
                    o.put("name", deviceName());
                    o.put("port", httpPort);
                    o.put("books", ShelfStore.count());
                    byte[] out = o.toString().getBytes(StandardCharsets.UTF_8);
                    DatagramPacket rp = new DatagramPacket(out, out.length, p.getAddress(), p.getPort());
                    ds.send(rp);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (ds != null) ds.close(); } catch (Throwable ignored) {}
        }
    }

    /** 在后台线程调用：UDP 广播发现同一 Wi-Fi 上已开启共享的墨水阅读设备 */
    static List<Device> discover(int timeoutMs) {
        Map<String, Device> found = new LinkedHashMap<>();
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            sock.setBroadcast(true);
            sock.setSoTimeout(300);
            byte[] data = MAGIC.getBytes(StandardCharsets.UTF_8);
            List<InetAddress> targets = new ArrayList<>();
            try { targets.add(InetAddress.getByName("255.255.255.255")); } catch (Throwable ignored) {}
            try {
                Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
                while (nis != null && nis.hasMoreElements()) {
                    NetworkInterface ni = nis.nextElement();
                    if (ni.isLoopback() || !ni.isUp()) continue;
                    for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        InetAddress b = ia.getBroadcast();
                        if (b != null && !targets.contains(b)) targets.add(b);
                    }
                }
            } catch (Throwable ignored) {}
            for (InetAddress t : targets) {
                try {
                    DatagramPacket p = new DatagramPacket(data, data.length, t, DISCOVERY_PORT);
                    sock.send(p);
                } catch (Throwable ignored) {
                }
            }
            long deadline = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[1024];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(p);
                } catch (SocketTimeoutException te) {
                    continue;
                } catch (Throwable t) {
                    break;
                }
                try {
                    String s = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8);
                    JSONObject o = new JSONObject(s);
                    String ip = p.getAddress().getHostAddress();
                    if (ip.equals(localIp())) continue; // 自己应答自己的广播，忽略
                    String name = o.optString("name", "Android");
                    int port = o.optInt("port", HTTP_PORT);
                    int books = o.optInt("books", 0);
                    found.put(ip + ":" + port, new Device(ip, name, port, books));
                    deadline = Math.min(deadline, System.currentTimeMillis() + 600); // 收到后再等一小会
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "discover failed", t);
        } finally {
            try { if (sock != null) sock.close(); } catch (Throwable ignored) {}
        }
        Log.i(TAG, "discover found=" + found.size());
        return new ArrayList<>(found.values());
    }

    // ---------------- HTTP 服务端 ----------------

    private static void acceptLoop(ServerSocket ss, int port) {
        while (running && ss != null && !ss.isClosed()) {
            Socket s = null;
            try {
                s = ss.accept();
            } catch (Throwable t) {
                if (!running) break;
                continue;
            }
            final Socket client = s;
            Thread t = new Thread(new Runnable() {
                @Override public void run() { handleClient(client, port); }
            }, "LanSync-Conn");
            t.setDaemon(true);
            t.start();
        }
    }

    private static void handleClient(Socket s, int port) {
        try {
            s.setSoTimeout(20000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            // 读请求行+头
            ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
            int prev3 = 0, r;
            while ((r = in.read()) >= 0) {
                headBuf.write(r);
                int n = headBuf.size();
                if (n >= 4) {
                    byte[] hb = headBuf.toByteArray();
                    if (hb[n - 4] == '\r' && hb[n - 3] == '\n' && hb[n - 2] == '\r' && hb[n - 1] == '\n') break;
                }
                if (headBuf.size() > 16384) break;
            }
            String head = new String(headBuf.toByteArray(), StandardCharsets.ISO_8859_1);
            String[] lines = head.split("\r\n");
            if (lines.length == 0) return;
            String[] first = lines[0].split(" ");
            if (first.length < 2) return;
            String method = first[0];
            String rawPath = first[1];
            Map<String, String> headers = new LinkedHashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) headers.put(lines[i].substring(0, c).trim().toLowerCase(), lines[i].substring(c + 1).trim());
            }
            String path = rawPath;
            Map<String, String> query = new LinkedHashMap<>();
            int q = rawPath.indexOf('?');
            if (q >= 0) {
                path = rawPath.substring(0, q);
                for (String kv : rawPath.substring(q + 1).split("&")) {
                    int e = kv.indexOf('=');
                    if (e > 0) query.put(kv.substring(0, e), URLDecoder.decode(kv.substring(e + 1), "UTF-8"));
                    else if (e == 0) query.put("", URLDecoder.decode(kv.substring(1), "UTF-8"));
                    else if (!kv.isEmpty()) query.put(URLDecoder.decode(kv, "UTF-8"), "");
                }
            }
            int contentLen = 0;
            try { contentLen = Integer.parseInt(headers.containsKey("content-length") ? headers.get("content-length") : "0"); } catch (Throwable ignored) {}
            byte[] body = new byte[Math.max(0, contentLen)];
            int off = 0;
            while (off < contentLen) {
                int k = in.read(body, off, contentLen - off);
                if (k < 0) break;
                off += k;
            }

            if ("/ping".equals(path)) {
                JSONObject o = new JSONObject();
                o.put("app", "einkreader");
                o.put("name", deviceName());
                o.put("port", port);
                o.put("books", ShelfStore.count());
                sendJson(out, 200, o.toString());
            } else if ("/progress".equals(path) && "GET".equals(method)) {
                sendJson(out, 200, progressJson());
            } else if ("/progress".equals(path) && "POST".equals(method)) {
                int merged = mergeProgressBody(new String(body, StandardCharsets.UTF_8));
                JSONObject o = new JSONObject();
                o.put("merged", merged);
                sendJson(out, 200, o.toString());
            } else if ("/sync".equals(path) && "POST".equals(method)) {
                String resp = handleSync(new String(body, StandardCharsets.UTF_8), port);
                sendJson(out, 200, resp);
            } else if ("/book".equals(path) && "GET".equals(method)) {
                String p = query.get("path");
                File f = p == null ? null : new File(p);
                if (f == null || !f.isFile() || !isBookFile(f)) {
                    sendJson(out, 404, "{\"error\":\"not found\"}");
                } else {
                    sendFile(out, f);
                }
            } else if ("/book".equals(path) && "POST".equals(method)) {
                String p = query.get("path");
                String name = query.get("name");
                String title = query.get("title");
                int offset = parseInt(query.get("offset"), 0);
                int chars = parseInt(query.get("chars"), 0);
                long lastRead = parseLong(query.get("lastRead"), 0);
                File saved = saveReceived(p, name, body);
                if (saved == null) {
                    sendJson(out, 500, "{\"error\":\"save failed\"}");
                } else {
                    ShelfStore.upsertBook(appCtx, saved.getAbsolutePath(), title, saved.getName(),
                            saved.length(), saved.lastModified(), offset, chars, lastRead);
                    JSONObject o = new JSONObject();
                    o.put("saved", saved.getAbsolutePath());
                    o.put("size", saved.length());
                    sendJson(out, 200, o.toString());
                }
            } else {
                sendJson(out, 404, "{\"error\":\"unknown\"}");
            }
        } catch (Throwable t) {
            Log.w(TAG, "handle client error", t);
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private static boolean isBookFile(File f) {
        String n = f.getName().toLowerCase();
        return (n.endsWith(".txt") || n.endsWith(".epub")) && f.length() <= 128L * 1024 * 1024;
    }

    private static int parseInt(String s, int def) {
        try { return s == null ? def : Integer.parseInt(s); } catch (Throwable t) { return def; }
    }

    private static long parseLong(String s, long def) {
        try { return s == null ? def : Long.parseLong(s); } catch (Throwable t) { return def; }
    }

    private static String progressJson() throws Exception {
        JSONObject root = new JSONObject();
        root.put("schema", 1);
        root.put("exportedAt", System.currentTimeMillis());
        root.put("books", ShelfStore.exportJson());
        return root.toString();
    }

    private static int mergeProgressBody(String body) throws Exception {
        JSONObject root = new JSONObject(body);
        JSONArray arr = root.optJSONArray("books");
        if (arr == null) return 0;
        return ShelfStore.mergeJson(appCtx, arr);
    }

    /** 对端发起同步：合并它的进度，返回它缺的书（我们从它拉）、我们有的书（它来拉）以及合并后的进度 */
    private static String handleSync(String body, int port) throws Exception {
        JSONObject req = new JSONObject(body);
        JSONArray books = req.optJSONArray("progress");
        int merged = 0;
        if (books != null) merged = ShelfStore.mergeJson(appCtx, books);
        JSONArray have = req.optJSONArray("have");
        Map<String, Object[]> haveMap = new LinkedHashMap<>();
        Map<String, Boolean> haveTitle = new LinkedHashMap<>();
        if (have != null) {
            for (int i = 0; i < have.length(); i++) {
                JSONObject h = have.optJSONObject(i);
                if (h == null) continue;
                String path = h.optString("path");
                String title = h.optString("title", "");
                long size = h.optLong("size");
                haveMap.put(path, new Object[]{title, size});
                haveTitle.put(title + "|" + size, true);
            }
        }
        JSONArray want = new JSONArray();   // 对端有而我们没有 → 对端会推给我们
        JSONArray offer = new JSONArray();  // 我们有而对端没有 → 对端来拉
        List<Book> local = ShelfStore.books();
        Map<String, Boolean> localTitle = new LinkedHashMap<>();
        for (Book b : local) {
            File f = new File(b.path);
            if (!f.isFile()) continue;
            localTitle.put(b.title + "|" + b.size, true);
            boolean peerHas = haveMap.containsKey(b.path) || haveTitle.containsKey(b.title + "|" + b.size);
            if (!peerHas) {
                JSONObject o = new JSONObject();
                o.put("path", b.path);
                o.put("title", b.title);
                o.put("name", b.name);
                o.put("size", b.size);
                o.put("offset", b.offset);
                o.put("chars", b.chars);
                o.put("lastRead", b.lastRead);
                offer.put(o);
            }
        }
        if (have != null) {
            for (int i = 0; i < have.length(); i++) {
                JSONObject h = have.optJSONObject(i);
                if (h == null) continue;
                String path = h.optString("path");
                String title = h.optString("title", "");
                long size = h.optLong("size");
                if (new File(path).isFile()) continue;
                if (localTitle.containsKey(title + "|" + size)) continue;
                JSONObject wantObj = new JSONObject();
                wantObj.put("path", path);
                wantObj.put("title", title);
                wantObj.put("size", size);
                want.put(wantObj);
            }
        }
        JSONObject resp = new JSONObject();
        resp.put("name", deviceName());
        resp.put("port", port);
        resp.put("merged", merged);
        resp.put("progress", progressJsonArray());
        resp.put("offer", offer);
        resp.put("want", want);
        return resp.toString();
    }

    private static JSONArray progressJsonArray() throws Exception {
        return ShelfStore.exportJson();
    }

    private static File saveReceived(String path, String name, byte[] data) {
        try {
            File target = null;
            if (path != null && path.startsWith("/") && (path.contains("/sdcard/") || path.startsWith("/storage/"))) {
                File t = new File(path);
                File parent = t.getParentFile();
                if (parent != null && (parent.isDirectory() || parent.mkdirs())) target = t;
            }
            if (target == null || target.getParentFile() == null || !target.getParentFile().isDirectory()) {
                File dl = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS);
                File dir = new File(dl, "墨水阅读/接收");
                if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) return null;
                String n = (name == null || name.isEmpty()) ? "book.txt" : name.replaceAll("[\\\\/:*?\"<>|]", "_");
                target = new File(dir, n);
            }
            File tmp = new File(target.getPath() + ".part");
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                fos.write(data);
                fos.getFD().sync();
            } finally {
                fos.close();
            }
            if (!tmp.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
                if (!tmp.renameTo(target)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    return null;
                }
            }
            return target;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void sendJson(OutputStream out, int code, String json) throws Exception {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "Error") + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(b);
        out.flush();
    }

    private static void sendFile(OutputStream out, File f) throws Exception {
        long len = f.length();
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + len + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        InputStream in = new java.io.FileInputStream(f);
        try {
            byte[] buf = new byte[65536];
            int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
        } finally {
            in.close();
        }
        out.flush();
    }

    // ---------------- 客户端：发现 + 同步 ----------------

    static final class SyncResult {
        final boolean ok;
        final String message;

        SyncResult(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    /** 后台线程调用：与指定设备双向同步（进度合并 + 缺失书籍互传） */
    static SyncResult syncWith(Context ctx, Device dev) {
        try {
            // 1) 准备本地摘要
            JSONObject req = new JSONObject();
            req.put("name", deviceName());
            req.put("port", httpPort);
            req.put("progress", ShelfStore.exportJson());
            JSONArray have = new JSONArray();
            List<Book> local = ShelfStore.books();
            for (Book b : local) {
                File f = new File(b.path);
                if (!f.isFile()) continue;
                JSONObject h = new JSONObject();
                h.put("path", b.path);
                h.put("title", b.title);
                h.put("size", b.size);
                have.put(h);
            }
            req.put("have", have);

            // 2) POST /sync
            String respStr = httpPost("http://" + dev.ip + ":" + dev.port + "/sync", req.toString().getBytes(StandardCharsets.UTF_8));
            if (respStr == null) return new SyncResult(false, "连接失败：请确认同一 Wi-Fi / 对方已开启共享");
            JSONObject resp = new JSONObject(respStr);

            // 3) 合并对方进度
            int merged = 0;
            JSONArray peerProgress = resp.optJSONArray("progress");
            if (peerProgress != null) merged = ShelfStore.mergeJson(ctx, peerProgress);

            // 4) 拉取对方有、我们没有的书
            int pulled = 0;
            JSONArray offer = resp.optJSONArray("offer");
            if (offer != null) {
                for (int i = 0; i < offer.length(); i++) {
                    JSONObject o = offer.optJSONObject(i);
                    if (o == null) continue;
                    String path = o.optString("path");
                    String title = o.optString("title");
                    String name = o.optString("name");
                    long size = o.optLong("size");
                    int offset = o.optInt("offset");
                    int chars = o.optInt("chars");
                    long lastRead = o.optLong("lastRead");
                    File dst = new File(path);
                    if (dst.isFile() && dst.length() == size) continue;
                    byte[] data = httpGetBytes("http://" + dev.ip + ":" + dev.port + "/book?path=" + URLEncoder.encode(path, "UTF-8"));
                    if (data == null) continue;
                    File saved = saveReceived(path, name, data);
                    if (saved != null) {
                        ShelfStore.upsertBook(ctx, saved.getAbsolutePath(), title, saved.getName(),
                                saved.length(), saved.lastModified(), offset, chars, lastRead);
                        pulled++;
                    }
                }
            }

            // 5) 推送对方缺、我们有的书
            int pushed = 0;
            JSONArray want = resp.optJSONArray("want");
            if (want != null) {
                for (int i = 0; i < want.length(); i++) {
                    JSONObject o = want.optJSONObject(i);
                    if (o == null) continue;
                    String path = o.optString("path");
                    String title = o.optString("title");
                    String name = o.optString("name");
                    Book b = ShelfStore.find(path);
                    if (b == null) {
                        for (Book x : ShelfStore.books()) {
                            if (x.title.equals(title) && x.size == o.optLong("size")) { b = x; break; }
                        }
                    }
                    if (b == null) continue;
                    File f = new File(b.path);
                    if (!f.isFile()) continue;
                    byte[] data = readFileBytes(f);
                    if (data == null) continue;
                    String url = "http://" + dev.ip + ":" + dev.port + "/book?path=" + URLEncoder.encode(b.path, "UTF-8")
                            + "&name=" + URLEncoder.encode(b.name == null ? f.getName() : b.name, "UTF-8")
                            + "&title=" + URLEncoder.encode(b.title == null ? "" : b.title, "UTF-8")
                            + "&offset=" + b.offset + "&chars=" + b.chars + "&lastRead=" + b.lastRead;
                    if (httpPost(url, data) != null) pushed++;
                }
            }
            String msg = "同步完成：进度合并 " + merged + " 项，拉取书籍 " + pulled + " 本，推送书籍 " + pushed + " 本";
            SyncStore.export(ctx);
            return new SyncResult(true, msg);
        } catch (Throwable t) {
            Log.w(TAG, "sync failed with " + dev.ip + ":" + dev.port, t);
            String m = t.getMessage();
            return new SyncResult(false, "同步失败：" + t.getClass().getSimpleName() + (m == null ? "" : "：" + m));
        }
    }

    private static byte[] readFileBytes(File f) {
        try {
            long len = f.length();
            if (len > 128L * 1024 * 1024) return null;
            byte[] data = new byte[(int) len];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try {
                int off = 0, r;
                while (off < data.length && (r = in.read(data, off, data.length - off)) > 0) off += r;
                if (off < data.length) {
                    byte[] d2 = new byte[off];
                    System.arraycopy(data, 0, d2, 0, off);
                    return d2;
                }
                return data;
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static String httpPost(String url, byte[] body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(60000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/octet-stream");
        conn.setFixedLengthStreamingMode(body.length);
        OutputStream out = conn.getOutputStream();
        try {
            out.write(body);
            out.flush();
        } finally {
            out.close();
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String text = in == null ? null : new String(readAll(in), StandardCharsets.UTF_8);
        conn.disconnect();
        if (code != 200) {
            Log.w(TAG, "POST " + url + " -> HTTP " + code + " " + text);
            throw new java.io.IOException("HTTP " + code + (text == null ? "" : " " + text));
        }
        return text;
    }

    private static byte[] httpGetBytes(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(120000);
        conn.setRequestMethod("GET");
        int code = conn.getResponseCode();
        if (code != 200) {
            Log.w(TAG, "GET " + url + " -> HTTP " + code);
            conn.disconnect();
            return null;
        }
        InputStream in = conn.getInputStream();
        try {
            return readAll(in);
        } finally {
            in.close();
            conn.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
        return bos.toByteArray();
    }
}
