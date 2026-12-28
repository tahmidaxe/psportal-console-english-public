package cn.axi.psportal;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight zero-dependency LAN HTTP server for uploading APK files from any phone/PC browser
 * and installing them silently via LocalAdbClient (`exec:cmd package install -r -S <size>`).
 * Opens only on the displayed LAN interface. Each open requires a fresh private URL.
 * This local transport is HTTP and should be used only on a trusted LAN.
 */
final class PortalApkWebServer {
    private static final String TAG = "PortalApkServer";
    private static final int START_PORT = 8088;
    private static final int MAX_PORT_TRIES = 10;
    private static final int MAX_HTTP_HEADERS = 40;
    private static final int MAX_HTTP_HEADER_BYTES = 16_384;
    private static final int MAX_HTTP_WORKERS = 4;
    private static final int MAX_HTTP_QUEUE = 8;
    private static final long MAX_TEMP_FILE_AGE_MS = TimeUnit.DAYS.toMillis(1);
    private static final long MAX_APK_BYTES = 1024L * 1024L * 1024L; // 1 GiB safety cap

    interface TlsPortProvider {
        int getEffectiveTlsPort();
    }

    interface Callback {
        void onStatusChanged(String statusText, boolean isError, boolean isSuccess);
        boolean confirmInstall(String fileName, String packageName);
        void onAppInstalled(String fileName);
    }

    private final Context appContext;
    private final TlsPortProvider tlsPortProvider;
    private final Callback callback;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean busyInstalling = new AtomicBoolean(false);

    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();

    private volatile ServerSocket serverSocket;
    private ExecutorService workerPool;
    private Thread acceptThread;
    private int boundPort = -1;
    private volatile String sessionPath = "";
    private volatile String expectedOrigin = "";

    private volatile String statusJobId = "";
    private volatile String statusPhase = "idle";
    private volatile int statusPercent = 0;
    private volatile String statusText = "";

    PortalApkWebServer(Context context, TlsPortProvider tlsPortProvider, Callback callback) {
        this.appContext = context.getApplicationContext();
        this.tlsPortProvider = tlsPortProvider;
        this.callback = callback;
    }

    synchronized int start(String host) throws IOException {
        if (running.get() && boundPort > 0) {
            return boundPort;
        }
        cleanupOldTempApks();

        InetAddress address = InetAddress.getByName(host);
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isMulticastAddress()) {
            throw new IOException("No LAN address is available for wireless install");
        }
        IOException lastEx = null;
        for (int p = START_PORT; p < START_PORT + MAX_PORT_TRIES; p++) {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(address, p));
                serverSocket = ss;
                boundPort = p;
                break;
            } catch (IOException e) {
                lastEx = e;
                if (ss != null) {
                    try {
                        ss.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        if (serverSocket == null) {
            throw (lastEx != null ? lastEx : new IOException("Could not open a LAN port"));
        }

        sessionPath = "/" + UUID.randomUUID().toString().replace("-", "") + "/";
        expectedOrigin = "http://" + host + ":" + boundPort;
        final ServerSocket listeningSocket = serverSocket;
        running.set(true);
        workerPool = new ThreadPoolExecutor(
                MAX_HTTP_WORKERS, MAX_HTTP_WORKERS, 0L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(MAX_HTTP_QUEUE));
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop(listeningSocket);
            }
        }, "PortalApkWebAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "LAN APK upload server started on port " + boundPort);
        return boundPort;
    }

    synchronized String getInstallUrl(String host, int port) {
        String origin = "http://" + host + ":" + port;
        if (!running.get() || !origin.equals(expectedOrigin)) {
            throw new IllegalStateException("Wireless install is unavailable");
        }
        return origin + sessionPath;
    }

    synchronized void stop() {
        running.set(false);
        sessionPath = "";
        expectedOrigin = "";
        boundPort = -1;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        for (Socket client : clients) {
            closeSocket(client);
        }
        clients.clear();
        if (workerPool != null) {
            workerPool.shutdownNow();
            workerPool = null;
        }
        acceptThread = null;
        Log.i(TAG, "LAN APK upload server stopped");
    }

    private void acceptLoop(ServerSocket ss) {
        while (!ss.isClosed()) {
            try {
                final Socket client = ss.accept();
                synchronized (this) {
                    if (serverSocket != ss || workerPool == null) {
                        closeSocket(client);
                        break;
                    }
                    clients.add(client);
                    try {
                        workerPool.execute(() -> handleClient(client));
                    } catch (RejectedExecutionException ignored) {
                        clients.remove(client);
                        closeSocket(client);
                    }
                }
            } catch (IOException e) {
                if (!ss.isClosed()) {
                    Log.w(TAG, "Accept error", e);
                }
                break;
            }
        }
    }

    private static void closeSocket(Socket client) {
        try {
            client.close();
        } catch (IOException ignored) {
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(60_000);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 32 * 1024);
            OutputStream out = s.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", "Bad Request");
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String rawTarget = parts[1];

            String path = rawTarget;
            String query = "";
            int qIdx = rawTarget.indexOf('?');
            if (qIdx >= 0) {
                path = rawTarget.substring(0, qIdx);
                query = rawTarget.substring(qIdx + 1);
            }
            String activePath = sessionPath;
            int firstSlash = path.indexOf('/', 1);
            if (activePath.isEmpty() || firstSlash < 0 || !MessageDigest.isEqual(
                    activePath.getBytes(StandardCharsets.US_ASCII),
                    path.substring(0, firstSlash + 1).getBytes(StandardCharsets.US_ASCII))) {
                sendText(out, 403, "Forbidden", "text/plain; charset=utf-8",
                        "Open the private install link shown on the PS Portal.");
                return;
            }
            path = path.substring(firstSlash);

            Map<String, String> headers = new HashMap<>();
            int headerCount = 0;
            int headerBytes = 0;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                headerBytes += line.length();
                if (++headerCount > MAX_HTTP_HEADERS || headerBytes > MAX_HTTP_HEADER_BYTES) {
                    sendText(out, 431, "Request Header Fields Too Large", "text/plain; charset=utf-8",
                            "Request headers are too large.");
                    return;
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String name = line.substring(0, colon).trim().toLowerCase(Locale.US);
                    if ("content-length".equals(name) && headers.containsKey(name)) {
                        sendText(out, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid file size.");
                        return;
                    }
                    headers.put(name, line.substring(colon + 1).trim());
                }
            }

            if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
                sendText(out, 200, "OK", "text/html; charset=utf-8", buildUploadHtml());
                return;
            }
            if ("GET".equals(method) && "/status".equals(path)) {
                handleStatusQuery(out, query);
                return;
            }
            if ("GET".equals(method) && "/favicon.ico".equals(path)) {
                sendText(out, 204, "No Content", "text/plain", "");
                return;
            }
            if ("POST".equals(method) && "/upload".equals(path)) {
                String origin = headers.get("origin");
                if (origin != null && !expectedOrigin.equals(origin)) {
                    sendJson(out, 403, false, "Open the install page directly on this device.");
                    return;
                }
                if (!"application/octet-stream".equalsIgnoreCase(headers.get("content-type"))
                        || headers.containsKey("transfer-encoding")) {
                    sendJson(out, 415, false, "Send an APK using the install page.");
                    return;
                }
                handleApkUpload(in, out, headers, query, activePath);
                return;
            }
            sendText(out, 404, "Not Found", "text/plain; charset=utf-8", "Not Found");
        } catch (IOException ignored) {
            // Do not log request URLs or headers, which may contain the install token.
        } finally {
            clients.remove(socket);
        }
    }

    private void handleApkUpload(
            BufferedInputStream in,
            OutputStream out,
            Map<String, String> headers,
            String query,
            String activePath) throws IOException {
        if (!running.get() || !activePath.equals(sessionPath)) {
            sendJson(out, 410, false, "The wireless install session has closed.");
            return;
        }
        if (!busyInstalling.compareAndSet(false, true)) {
            sendJson(out, 409, false, "Another app is being installed. Try again shortly.");
            return;
        }
        File tempApk = null;
        try {
            String expect = headers.get("expect");
            if (expect != null && expect.toLowerCase(Locale.US).contains("100-continue")) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }

            long contentLength = -1L;
            String clHeader = headers.get("content-length");
            if (clHeader != null) {
                try {
                    contentLength = Long.parseLong(clHeader);
                } catch (NumberFormatException ignored) {
                }
            }
            if (contentLength <= 0 || contentLength > MAX_APK_BYTES) {
                sendJson(out, 400, false, "The file size is invalid or exceeds the 1 GiB limit.");
                return;
            }

            String fileName = sanitizeFileName(extractQueryParam(query, "name"));
            if (fileName.isEmpty()) {
                fileName = "app.apk";
            }
            final String jobId = extractQueryParam(query, "id");
            updateWebProgress(jobId, "receiving", 0, "Receiving (0%)");

            int tlsPort = tlsPortProvider != null ? tlsPortProvider.getEffectiveTlsPort() : -1;
            if (tlsPort <= 0) {
                updateWebProgress(jobId, "error", 0, "Wireless ADB is unavailable");
                notifyStatus("Wireless ADB is unavailable. Could not install " + fileName, true, false);
                sendJson(out, 503, false, "Turn on wireless ADB from the Quick Menu before installing an APK.");
                return;
            }

            tempApk = File.createTempFile("portal_upload_", ".apk", appContext.getCacheDir());
            notifyStatus("Receiving " + fileName + " (0%)", false, false);

            byte[] buf = new byte[32 * 1024];
            long remaining = contentLength;
            long received = 0;
            int lastPct = 0;
            try (FileOutputStream fos = new FileOutputStream(tempApk)) {
                while (remaining > 0) {
                    if (!running.get() || !activePath.equals(sessionPath)) {
                        throw new IOException("The wireless install session has closed.");
                    }
                    int toRead = (int) Math.min(buf.length, remaining);
                    int n = in.read(buf, 0, toRead);
                    if (n < 0) {
                        throw new IOException("The upload connection closed unexpectedly");
                    }
                    fos.write(buf, 0, n);
                    remaining -= n;
                    received += n;
                    int pct = (int) ((received * 100L) / contentLength);
                    if (pct >= lastPct + 2 || pct == 100) {
                        lastPct = pct;
                        updateWebProgress(jobId, "receiving", pct, "Receiving (" + pct + "%)");
                        notifyStatus("Receiving " + fileName + " (" + pct + "%)", false, false);
                    }
                }
            }

            if (!isZipMagic(tempApk)) {
                updateWebProgress(jobId, "error", 0, "The file is not a valid APK");
                notifyStatus("Invalid APK: " + fileName, true, false);
                sendJson(out, 400, false, "The file is not a valid APK. Check the extension and try downloading it again.");
                return;
            }

            if (!running.get() || !activePath.equals(sessionPath)) {
                sendJson(out, 410, false, "The wireless install session has closed.");
                return;
            }

            PackageInfo apk = appContext.getPackageManager().getPackageArchiveInfo(tempApk.getPath(), 0);
            if (apk == null || apk.packageName == null) {
                updateWebProgress(jobId, "error", 0, "Android could not read the APK");
                sendJson(out, 400, false, "Android could not read the APK. The file may be damaged.");
                return;
            }

            updateWebProgress(jobId, "confirming", 0, "Approve this APK on the PS Portal to continue.");
            if (callback == null || !callback.confirmInstall(fileName, apk.packageName)) {
                if (activePath.equals(sessionPath)) {
                    String message = "The PS Portal did not approve installation.";
                    updateWebProgress(jobId, "error", 0, message);
                    notifyStatus(message, true, false);
                    sendJson(out, 403, false, message);
                }
                return;
            }

            if (!running.get() || !activePath.equals(sessionPath)) {
                return;
            }
            // Discovery and authorization can change while waiting for confirmation.
            tlsPort = tlsPortProvider != null ? tlsPortProvider.getEffectiveTlsPort() : -1;
            if (tlsPort <= 0) {
                String message = "Wireless ADB is no longer available.";
                updateWebProgress(jobId, "error", 0, message);
                notifyStatus(message, true, false);
                sendJson(out, 503, false, message);
                return;
            }

            final String displayFile = fileName;
            updateWebProgress(jobId, "installing", 0, "Installing (0%)");
            notifyStatus("Installing " + displayFile + " (0%)", false, false);
            LocalAdbClient.ShellResult res = LocalAdbClient.installApkFile(
                    appContext,
                    tlsPort,
                    tempApk,
                    new LocalAdbClient.InstallProgressListener() {
                        private int prev = -1;

                        @Override
                        public void onInstallProgress(int percent) {
                            if (activePath.equals(sessionPath) && (percent >= prev + 3 || percent >= 99)) {
                                prev = percent;
                                String shortText = percent >= 99
                                        ? "Android is verifying the APK and completing installation…"
                                        : ("Installing (" + percent + "%)");
                                String portalText = percent >= 99
                                        ? ("Verifying and installing " + displayFile + "...")
                                        : ("Installing " + displayFile + " (" + percent + "%)");
                                updateWebProgress(jobId, percent >= 99 ? "committing" : "installing", percent, shortText);
                                notifyStatus(portalText, false, false);
                            }
                        }
                    });

            if (!activePath.equals(sessionPath)) {
                return;
            }
            if (res.ok) {
                updateWebProgress(jobId, "done", 100, "Installed successfully");
                notifyStatus("✓ " + displayFile + " installed. You can upload another APK.", false, true);
                if (callback != null) {
                    callback.onAppInstalled(displayFile);
                }
                sendJson(out, 200, true, "Installed successfully");
            } else {
                String reason = simplifyInstallError(res.error);
                updateWebProgress(jobId, "error", 0, reason);
                notifyStatus("✕ Installation failed: " + reason, true, false);
                sendJson(out, 500, false, "Installation failed: " + reason);
            }
        } catch (Exception e) {
            if (!activePath.equals(sessionPath)) {
                return;
            }
            String msg = e.getMessage() != null ? e.getMessage() : "Transfer failed";
            updateWebProgress(statusJobId, "error", 0, msg);
            notifyStatus("✕ Upload interrupted: " + msg, true, false);
            try {
                sendJson(out, 500, false, msg);
            } catch (IOException ignored) {
            }
        } finally {
            if (tempApk != null && tempApk.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tempApk.delete();
            }
            busyInstalling.set(false);
        }
    }

    private void updateWebProgress(String jobId, String phase, int percent, String text) {
        statusJobId = jobId != null ? jobId : "";
        statusPhase = phase;
        statusPercent = percent;
        statusText = text != null ? text : "";
    }

    private void handleStatusQuery(OutputStream out, String query) throws IOException {
        String reqId = extractQueryParam(query, "id");
        String curId = statusJobId;
        if (!reqId.isEmpty() && !reqId.equals(curId)) {
            sendText(out, 200, "OK", "application/json; charset=utf-8",
                    "{\"matched\":false,\"phase\":\"idle\",\"percent\":0,\"text\":\"\"}");
            return;
        }
        String body = "{\"matched\":true,\"phase\":\"" + escapeJson(statusPhase)
                + "\",\"percent\":" + statusPercent
                + ",\"text\":\"" + escapeJson(statusText) + "\"}";
        sendText(out, 200, "OK", "application/json; charset=utf-8", body);
    }

    private static String escapeJson(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", " ")
                .replace("\r", "");
    }

    private void notifyStatus(String text, boolean isError, boolean isSuccess) {
        if (callback != null) {
            callback.onStatusChanged(text, isError, isSuccess);
        }
    }

    private void cleanupOldTempApks() {
        File cacheDir = appContext.getCacheDir();
        if (cacheDir == null || !cacheDir.isDirectory()) {
            return;
        }
        File[] files = cacheDir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (f != null && f.isFile() && f.getName().startsWith("portal_upload_")
                    && f.getName().endsWith(".apk")
                    && System.currentTimeMillis() - f.lastModified() > MAX_TEMP_FILE_AGE_MS) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    private static boolean isZipMagic(File f) {
        if (f == null || f.length() < 4) {
            return false;
        }
        byte[] magic = new byte[4];
        try (InputStream fis = new FileInputStream(f)) {
            int n = fis.read(magic);
            return n == 4 && magic[0] == 'P' && magic[1] == 'K' && magic[2] == 3 && magic[3] == 4;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static String simplifyInstallError(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "Unknown error";
        }
        String s = raw.trim();
        if (s.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE")) {
            return "The installed app uses a different signing key. Back up its data before replacing it.";
        }
        if (s.contains("INSTALL_FAILED_VERSION_DOWNGRADE")) {
            return "A newer version of the app is already installed";
        }
        if (s.contains("INSTALL_FAILED_NO_MATCHING_ABIS")) {
            return "This APK does not support the device architecture";
        }
        if (s.contains("INSTALL_FAILED_INSUFFICIENT_STORAGE")) {
            return "Not enough free space on the PS Portal";
        }
        if (s.contains("INSTALL_PARSE_FAILED")) {
            return "Android could not read the APK. The file may be damaged.";
        }
        return s.length() > 120 ? s.substring(0, 120) : s;
    }

    private static String extractQueryParam(String query, String key) {
        if (query == null || query.isEmpty()) {
            return "";
        }
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq > 0 && key.equals(pair.substring(0, eq))) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (Exception ignored) {
                    return pair.substring(eq + 1);
                }
            }
        }
        return "";
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null) {
            return "";
        }
        String name = raw.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replaceAll("[\\p{Cc}\\p{Cf}]", "").trim();
        return name.length() <= 120 ? name : name.substring(0, 120);
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) {
                return baos.size() == 0 ? null : baos.toString("UTF-8");
            }
            if (b == '\n') {
                byte[] bytes = baos.toByteArray();
                int len = (prev == '\r' && bytes.length > 0) ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, len, StandardCharsets.UTF_8);
            }
            baos.write(b);
            prev = b;
            if (baos.size() > 8192) {
                throw new IOException("HTTP header line too long");
            }
        }
    }

    private static void sendJson(OutputStream out, int code, boolean ok, String message) throws IOException {
        String escaped = message == null ? "" : message
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", " ")
                .replace("\r", "");
        String body = "{\"ok\":" + ok + ",\"message\":\"" + escaped + "\"}";
        sendText(out, code, code == 200 ? "OK" : "Error", "application/json; charset=utf-8", body);
    }

    private static void sendText(OutputStream out, int code, String reason, String contentType, String body)
            throws IOException {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + payload.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Referrer-Policy: no-referrer\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; "
                + "style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        if (payload.length > 0) {
            out.write(payload);
        }
        out.flush();
    }

    private static String buildUploadHtml() {
        return "<!doctype html>\n"
                + "<html lang=\"en\">\n"
                + "<head>\n"
                + "<meta charset=\"utf-8\">\n"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,maximum-scale=1\">\n"
                + "<title>Portal Console · Wireless APK install</title>\n"
                + "<style>\n"
                + "*{box-sizing:border-box;margin:0;padding:0}\n"
                + "body{font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,'PingFang SC','Microsoft YaHei',sans-serif;"
                + "background:radial-gradient(circle at 20% 10%,#252830 0%,#121317 55%,#0b0c0f 100%);"
                + "color:#f5f6f8;min-height:100vh;display:flex;align-items:center;justify-content:center;padding:20px}\n"
                + ".card{width:100%;max-width:460px;background:rgba(255,255,255,.06);border:1px solid rgba(255,255,255,.14);"
                + "border-radius:22px;padding:26px 22px;backdrop-filter:blur(18px);-webkit-backdrop-filter:blur(18px);"
                + "box-shadow:0 20px 50px rgba(0,0,0,.45)}\n"
                + "h1{font-size:20px;font-weight:700;letter-spacing:.2px}\n"
                + ".sub{font-size:13px;color:#989ea9;margin-top:6px;line-height:1.5}\n"
                + ".drop{display:flex;flex-direction:column;align-items:center;justify-content:center;width:100%;"
                + "margin-top:20px;border:1.5px dashed rgba(255,255,255,.24);border-radius:16px;"
                + "padding:32px 18px;text-align:center;cursor:pointer;transition:.18s ease;background:rgba(255,255,255,.03)}\n"
                + ".drop:hover,.drop.over,.drop:active{border-color:rgba(255,255,255,.75);background:rgba(255,255,255,.08)}\n"
                + ".drop-icon{width:44px;height:44px;border-radius:50%;background:rgba(255,255,255,.10);"
                + "display:flex;align-items:center;justify-content:center;font-size:24px;line-height:1;margin-bottom:12px}\n"
                + ".drop-title{font-size:15px;font-weight:600}\n"
                + ".drop-hint{font-size:12px;color:#8a909e;margin-top:6px}\n"
                + "input[type=file]{display:none}\n"
                + ".list{margin-top:16px;display:flex;flex-direction:column;gap:10px}\n"
                + ".item{background:rgba(255,255,255,.05);border:1px solid rgba(255,255,255,.10);border-radius:14px;padding:13px 14px}\n"
                + ".row{display:flex;justify-content:space-between;align-items:center;gap:10px;font-size:13px}\n"
                + ".meta{min-width:0;display:flex;align-items:baseline;gap:6px;flex:1}\n"
                + ".name{font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}\n"
                + ".size{font-size:11px;color:#7a808d;white-space:nowrap}\n"
                + ".st{font-size:12px;color:#b8beca;white-space:nowrap;flex-shrink:0}\n"
                + ".st.ok{color:#34d399;font-weight:600}.st.err{color:#f87171;font-weight:600}\n"
                + ".bar{height:6px;border-radius:99px;background:rgba(255,255,255,.12);margin-top:10px;overflow:hidden}\n"
                + ".fill{height:100%;width:0;background:#fff;border-radius:99px;transition:width .18s ease}\n"
                + ".fill.pulse{animation:pulse 1.1s ease-in-out infinite}\n"
                + ".fill.ok{background:#34d399;animation:none}.fill.err{background:#f87171;animation:none}\n"
                + "@keyframes pulse{0%,100%{opacity:1}50%{opacity:.45}}\n"
                + "</style>\n"
                + "</head>\n"
                + "<body>\n"
                + "<div class=\"card\">\n"
                + "  <h1>Portal Console · Wireless APK install</h1>\n"
                + "  <p class=\"sub\">Choose or drop APK files, then approve each installation on your PS Portal. Use this page only on a trusted local network.</p>\n"
                + "  <label class=\"drop\" id=\"drop\" for=\"picker\">\n"
                + "    <div class=\"drop-icon\">＋</div>\n"
                + "    <div class=\"drop-title\">Choose APK files</div>\n"
                + "    <div class=\"drop-hint\">APKs install in order. Temporary files are removed after each installation.</div>\n"
                + "  </label>\n"
                + "  <input id=\"picker\" type=\"file\" accept=\".apk,application/vnd.android.package-archive\" multiple>\n"
                + "  <div class=\"list\" id=\"list\"></div>\n"
                + "</div>\n"
                + "<script>\n"
                + "const drop=document.getElementById('drop'),picker=document.getElementById('picker'),list=document.getElementById('list');\n"
                + "let queue=[],running=false,seq=0;\n"
                + "picker.addEventListener('change',e=>{enqueue(e.target.files);picker.value='';});\n"
                + "drop.addEventListener('dragover',e=>{e.preventDefault();drop.classList.add('over');});\n"
                + "drop.addEventListener('dragleave',()=>drop.classList.remove('over'));\n"
                + "drop.addEventListener('drop',e=>{e.preventDefault();drop.classList.remove('over');enqueue(e.dataTransfer.files);});\n"
                + "function fmtSize(b){return b>=1048576?(b/1048576).toFixed(1)+' MB':Math.max(1,Math.round(b/1024))+' KB';}\n"
                + "function enqueue(files){for(const f of Array.from(files||[])){const ui=makeRow(f.name,f.size);list.prepend(ui.box);queue.push({file:f,st:ui.st,fill:ui.fill});}runNext();}\n"
                + "function makeRow(name,size){const box=document.createElement('div');box.className='item';"
                + "box.innerHTML='<div class=\"row\"><div class=\"meta\"><span class=\"name\"></span><span class=\"size\"></span></div><span class=\"st\">Queued…</span></div>"
                + "<div class=\"bar\"><div class=\"fill\"></div></div>';"
                + "box.querySelector('.name').textContent=name;box.querySelector('.size').textContent=fmtSize(size);"
                + "return{box:box,st:box.querySelector('.st'),fill:box.querySelector('.fill')};}\n"
                + "function runNext(){if(running||!queue.length)return;running=true;const job=queue.shift();"
                + "uploadOne(job).catch(err=>{job.fill.classList.add('err');job.st.className='st err';"
                + "job.st.textContent='✕ '+(err&&err.message?err.message:'Upload failed');}).finally(()=>{running=false;runNext();});}\n"
                + "function uploadOne(job){return new Promise(resolve=>{\n"
                + "  const id='j'+(++seq)+'_'+Date.now();\n"
                + "  let uploadDone=false,finished=false,pollTimer=null;\n"
                + "  job.st.textContent='Starting upload…';job.fill.style.width='2%';\n"
                + "  function poll(){\n"
                + "    if(finished)return;\n"
                + "    fetch('status?id='+encodeURIComponent(id),{cache:'no-store'}).then(r=>r.json()).then(s=>{\n"
                + "      if(finished||!s||!s.matched)return;\n"
                + "      if(s.phase==='receiving'&&!uploadDone){\n"
                + "        const w=Math.max(2,Math.round(s.percent*0.5));\n"
                + "        job.fill.style.width=w+'%';job.st.textContent='Uploading '+s.percent+'%';\n"
                + "      }else if(s.phase==='confirming'){job.st.textContent=s.text;\n"
                + "      }else if(s.phase==='installing'){\n"
                + "        const w=50+Math.round(s.percent*0.44);\n"
                + "        job.fill.classList.remove('pulse');job.fill.style.width=w+'%';job.st.textContent=s.text||('Installing '+s.percent+'%');\n"
                + "      }else if(s.phase==='committing'){\n"
                + "        job.fill.style.width='96%';job.fill.classList.add('pulse');job.st.textContent=s.text||'Android is verifying the APK and completing installation…';\n"
                + "      }\n"
                + "    }).catch(()=>{});\n"
                + "  }\n"
                + "  pollTimer=setInterval(poll,300);\n"
                + "  const xhr=new XMLHttpRequest();\n"
                + "  xhr.open('POST','upload?id='+encodeURIComponent(id)+'&name='+encodeURIComponent(job.file.name));\n"
                + "  xhr.setRequestHeader('Content-Type','application/octet-stream');\n"
                + "  xhr.upload.onprogress=e=>{if(e.lengthComputable&&!finished){const p=Math.round(e.loaded*100/e.total);"
                + "    if(p<100){job.fill.style.width=Math.max(2,Math.round(p*0.5))+'%';job.st.textContent='Uploading '+p+'%';}"
                + "    else{uploadDone=true;job.fill.style.width='50%';job.st.textContent='Upload complete. Waiting for approval…';poll();}}};\n"
                + "  function finish(ok,msg){if(finished)return;finished=true;if(pollTimer)clearInterval(pollTimer);"
                + "    job.fill.classList.remove('pulse');job.fill.style.width='100%';job.fill.classList.add(ok?'ok':'err');"
                + "    job.st.className='st '+(ok?'ok':'err');job.st.textContent=ok?'✓ Installed successfully':('✕ '+msg);resolve();}\n"
                + "  xhr.onload=()=>{let ok=false,msg='The server did not respond';try{const j=JSON.parse(xhr.responseText);ok=!!j.ok;msg=j.message||msg;}catch(_){}"
                + "    finish(ok,msg);};\n"
                + "  xhr.onerror=()=>finish(false,'The network connection was interrupted');\n"
                + "  xhr.send(job.file);\n"
                + "});}\n"
                + "</script>\n"
                + "</body>\n"
                + "</html>\n";
    }
}
