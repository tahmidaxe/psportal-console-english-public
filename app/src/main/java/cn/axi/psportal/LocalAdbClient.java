package cn.axi.psportal;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * Minimal pure-Java loopback ADB-over-TLS client connecting to 127.0.0.1:<tlsPort>.
 * Enables real process listing (ps) and real app termination (am force-stop) on Android 13
 * without root or third-party dependencies.
 */
final class LocalAdbClient {
    private static final String TAG = "PortalConsole";

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_STLS = 0x534c5453;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;

    private static final int ADB_AUTH_TOKEN = 1;
    private static final int ADB_AUTH_PUBLICKEY = 3;
    private static final int STLS_VERSION = 0x01000000;

    private static final int ADB_VERSION = 0x01000001;
    private static final int ADB_MAXDATA = 256 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 2500;
    private static final int READ_TIMEOUT_MS = 4500;
    private static final int INSTALL_TIMEOUT_MS = 120_000;

    interface InstallProgressListener {
        void onInstallProgress(int percent);
    }

    static final class ShellResult {
        final boolean ok;
        final String output;
        final String error;

        ShellResult(boolean ok, String output, String error) {
            this.ok = ok;
            this.output = output;
            this.error = error;
        }
    }

    private static final class AdbPacket {
        final int cmd;
        final int arg0;
        final int arg1;
        final byte[] data;

        AdbPacket(int cmd, int arg0, int arg1, byte[] data) {
            this.cmd = cmd;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.data = data;
        }
    }

    private LocalAdbClient() {
    }

    static String ensureAndLogPublicKey(Context context) {
        try {
            LocalAdbKeyStore ks = LocalAdbKeyStore.loadOrCreate(context);
            Log.i(TAG, "PORTAL_ADB_PUBKEY=" + ks.adbPublicKey);
            return ks.adbPublicKey;
        } catch (Exception e) {
            Log.w(TAG, "Failed to initialize local ADB keystore", e);
            return null;
        }
    }

    /**
     * Initiates a one-time plain TCP ADB handshake to 127.0.0.1:5555 so AdbDebuggingManager
     * sees our app's public key and allows one-shot authorization via `service call adb`.
     */
    static void triggerTcp5555PublicKeyRegistration(Context context, int tcpPort) {
        if (tcpPort <= 0) {
            return;
        }
        try {
            LocalAdbKeyStore ks = LocalAdbKeyStore.loadOrCreate(context);
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", tcpPort), 2000);
                socket.setSoTimeout(4500);
                OutputStream out = socket.getOutputStream();
                DataInputStream in = new DataInputStream(socket.getInputStream());
                writePacket(out, A_CNXN, ADB_VERSION, ADB_MAXDATA, "host::\0".getBytes(StandardCharsets.UTF_8));
                AdbPacket reply = readPacket(in);
                if (reply.cmd == A_AUTH && reply.arg0 == ADB_AUTH_TOKEN) {
                    byte[] pubBytes = (ks.adbPublicKey + "\0").getBytes(StandardCharsets.UTF_8);
                    writePacket(out, A_AUTH, ADB_AUTH_PUBLICKEY, 0, pubBytes);
                    // Briefly keep socket open while system processes key registration
                    try {
                        readPacket(in);
                    } catch (IOException ignored) {
                    }
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "TCP5555 pubkey probe ended: " + e.getMessage());
        }
    }

    static ShellResult runShellViaTls(Context context, int tlsPort, String shellCommand) {
        if (tlsPort <= 0) {
            return new ShellResult(false, "", context.getString(R.string.no_port));
        }
        try {
            LocalAdbKeyStore ks = LocalAdbKeyStore.loadOrCreate(context);
            SSLContext sslContext = buildSslContext(ks);

            try (Socket raw = new Socket()) {
                raw.connect(new InetSocketAddress("127.0.0.1", tlsPort), CONNECT_TIMEOUT_MS);
                raw.setSoTimeout(READ_TIMEOUT_MS);

                OutputStream plainOut = raw.getOutputStream();
                DataInputStream plainIn = new DataInputStream(raw.getInputStream());

                // 1. Plain TCP CNXN -> expect STLS upgrade from adbd
                writePacket(plainOut, A_CNXN, ADB_VERSION, ADB_MAXDATA, "host::\0".getBytes(StandardCharsets.UTF_8));
                AdbPacket firstReply = readPacket(plainIn);

                OutputStream out;
                DataInputStream in;
                SSLSocket ssl = null;
                if (firstReply.cmd == A_STLS) {
                    writePacket(plainOut, A_STLS, STLS_VERSION, 0, null);
                    ssl = (SSLSocket) sslContext.getSocketFactory()
                            .createSocket(raw, "127.0.0.1", tlsPort, true);
                    ssl.setSoTimeout(READ_TIMEOUT_MS);
                    ssl.startHandshake();
                    out = ssl.getOutputStream();
                    in = new DataInputStream(ssl.getInputStream());
                    AdbPacket tlsCnxn = readPacket(in);
                    if (tlsCnxn.cmd != A_CNXN) {
                        return new ShellResult(false, "", context.getString(R.string.no_cnxn, tlsCnxn.cmd));
                    }
                } else if (firstReply.cmd == A_CNXN) {
                    out = plainOut;
                    in = plainIn;
                } else {
                    return new ShellResult(false, "", context.getString(R.string.no_handshake, firstReply.cmd));
                }

                int localId = 1;
                byte[] openPayload = ("shell:" + shellCommand + "\0").getBytes(StandardCharsets.UTF_8);
                writePacket(out, A_OPEN, localId, 0, openPayload);

                int remoteId = 0;
                ByteArrayOutputStream captured = new ByteArrayOutputStream();
                while (true) {
                    AdbPacket pkt;
                    try {
                        pkt = readPacket(in);
                    } catch (EOFException eof) {
                        break;
                    }
                    if (pkt.cmd == A_OKAY && pkt.arg1 == localId) {
                        remoteId = pkt.arg0;
                    } else if (pkt.cmd == A_WRTE && pkt.arg1 == localId) {
                        if (remoteId == 0) {
                            remoteId = pkt.arg0;
                        }
                        if (pkt.data.length > 0) {
                            captured.write(pkt.data, 0, pkt.data.length);
                        }
                        writePacket(out, A_OKAY, localId, remoteId, null);
                    } else if (pkt.cmd == A_CLSE && pkt.arg1 == localId) {
                        if (remoteId != 0) {
                            try {
                                writePacket(out, A_CLSE, localId, remoteId, null);
                            } catch (IOException ignored) {
                            }
                        }
                        break;
                    }
                }
                if (ssl != null) {
                    try {
                        ssl.close();
                    } catch (IOException ignored) {
                    }
                }
                return new ShellResult(true, captured.toString("UTF-8"), null);
            }
        } catch (Exception e) {
            Log.w(TAG, "Local ADB-TLS command failed (port=" + tlsPort + ")", e);
            return new ShellResult(false, "", e.getMessage());
        }
    }

    static Set<String> queryRunningPackages(Context context, int tlsPort) {
        ShellResult res = runShellViaTls(context, tlsPort, "ps -A -o NAME");
        if (!res.ok) {
            return null;
        }
        Set<String> running = new HashSet<>();
        String[] lines = res.output.split("\\r?\\n");
        for (String raw : lines) {
            String name = raw.trim();
            if (name.isEmpty() || "NAME".equals(name)) {
                continue;
            }
            int colon = name.indexOf(':');
            if (colon > 0) {
                name = name.substring(0, colon);
            }
            running.add(name);
        }
        return running;
    }

    static ShellResult forceStopPackage(Context context, int tlsPort, String packageName) {
        if (!isSafePackageName(packageName)) {
            return new ShellResult(false, "", context.getString(R.string.invalid_package));
        }
        return runShellViaTls(context, tlsPort, "am force-stop " + packageName);
    }

    static ShellResult uninstallPackage(Context context, int tlsPort, String packageName) {
        if (!isSafePackageName(packageName)) {
            return new ShellResult(false, "", context.getString(R.string.invalid_package));
        }
        if (packageName.equals(context.getPackageName())) {
            return new ShellResult(false, "", context.getString(R.string.self_uninstall));
        }
        return runShellViaTls(context, tlsPort, "pm uninstall " + packageName);
    }

    /**
     * Streams a local APK file directly into Android PackageManager over loopback ADB-TLS
     * using `exec:cmd package install -r -S <size>` (8-bit clean binary pipe, no PTY mangling,
     * zero temp files on /sdcard or /data/local/tmp).
     */
    static ShellResult installApkFile(
            Context context,
            int tlsPort,
            File apkFile,
            InstallProgressListener progressListener) {
        if (tlsPort <= 0) {
            return new ShellResult(false, "", context.getString(R.string.no_port));
        }
        if (apkFile == null || !apkFile.exists() || apkFile.length() <= 0) {
            return new ShellResult(false, "", "The APK file is invalid");
        }
        final long totalBytes = apkFile.length();
        try {
            LocalAdbKeyStore ks = LocalAdbKeyStore.loadOrCreate(context);
            SSLContext sslContext = buildSslContext(ks);

            try (Socket raw = new Socket()) {
                raw.connect(new InetSocketAddress("127.0.0.1", tlsPort), CONNECT_TIMEOUT_MS);
                raw.setSoTimeout(INSTALL_TIMEOUT_MS);

                OutputStream plainOut = raw.getOutputStream();
                DataInputStream plainIn = new DataInputStream(raw.getInputStream());

                writePacket(plainOut, A_CNXN, ADB_VERSION, ADB_MAXDATA, "host::\0".getBytes(StandardCharsets.UTF_8));
                AdbPacket firstReply = readPacket(plainIn);

                OutputStream out;
                DataInputStream in;
                SSLSocket ssl = null;
                int peerMaxData;
                if (firstReply.cmd == A_STLS) {
                    writePacket(plainOut, A_STLS, STLS_VERSION, 0, null);
                    ssl = (SSLSocket) sslContext.getSocketFactory()
                            .createSocket(raw, "127.0.0.1", tlsPort, true);
                    ssl.setSoTimeout(INSTALL_TIMEOUT_MS);
                    ssl.startHandshake();
                    out = ssl.getOutputStream();
                    in = new DataInputStream(ssl.getInputStream());
                    AdbPacket tlsCnxn = readPacket(in);
                    if (tlsCnxn.cmd != A_CNXN) {
                        return new ShellResult(false, "", context.getString(R.string.no_cnxn, tlsCnxn.cmd));
                    }
                    peerMaxData = tlsCnxn.arg1;
                } else if (firstReply.cmd == A_CNXN) {
                    out = plainOut;
                    in = plainIn;
                    peerMaxData = firstReply.arg1;
                } else {
                    return new ShellResult(false, "", context.getString(R.string.no_handshake, firstReply.cmd));
                }

                int chunkCap = Math.min(64 * 1024, Math.max(4096, peerMaxData > 0 ? peerMaxData : 64 * 1024));
                int localId = 1;
                String execCmd = "exec:cmd package install -r -S " + totalBytes + "\0";
                writePacket(out, A_OPEN, localId, 0, execCmd.getBytes(StandardCharsets.UTF_8));

                int remoteId = 0;
                ByteArrayOutputStream captured = new ByteArrayOutputStream();
                while (remoteId == 0) {
                    AdbPacket pkt = readPacket(in);
                    if (pkt.cmd == A_OKAY && pkt.arg1 == localId) {
                        remoteId = pkt.arg0;
                    } else if (pkt.cmd == A_CLSE && pkt.arg1 == localId) {
                        return new ShellResult(false, "", "Android closed the installation channel");
                    }
                }

                boolean remoteClosed = false;
                byte[] buf = new byte[chunkCap];
                long sent = 0;
                int lastPct = -1;
                try (InputStream fis = new FileInputStream(apkFile)) {
                    int n;
                    while (!remoteClosed && (n = fis.read(buf)) > 0) {
                        byte[] chunk;
                        if (n == buf.length) {
                            chunk = buf;
                        } else {
                            chunk = new byte[n];
                            System.arraycopy(buf, 0, chunk, 0, n);
                        }
                        writePacket(out, A_WRTE, localId, remoteId, chunk);
                        sent += n;

                        // Wait for flow-control OKAY while draining any stdout WRTE packets
                        while (true) {
                            AdbPacket pkt = readPacket(in);
                            if (pkt.cmd == A_OKAY && pkt.arg1 == localId) {
                                break;
                            } else if (pkt.cmd == A_WRTE && pkt.arg1 == localId) {
                                if (pkt.data.length > 0) {
                                    captured.write(pkt.data, 0, pkt.data.length);
                                }
                                writePacket(out, A_OKAY, localId, remoteId, null);
                            } else if (pkt.cmd == A_CLSE && pkt.arg1 == localId) {
                                remoteClosed = true;
                                break;
                            }
                        }

                        if (progressListener != null) {
                            int pct = (int) Math.min(99L, (sent * 100L) / totalBytes);
                            if (pct != lastPct) {
                                lastPct = pct;
                                progressListener.onInstallProgress(pct);
                            }
                        }
                    }
                }

                // Drain remaining installer output until CLSE
                while (!remoteClosed) {
                    AdbPacket pkt;
                    try {
                        pkt = readPacket(in);
                    } catch (EOFException eof) {
                        break;
                    }
                    if (pkt.cmd == A_WRTE && pkt.arg1 == localId) {
                        if (pkt.data.length > 0) {
                            captured.write(pkt.data, 0, pkt.data.length);
                        }
                        writePacket(out, A_OKAY, localId, remoteId, null);
                    } else if (pkt.cmd == A_CLSE && pkt.arg1 == localId) {
                        try {
                            writePacket(out, A_CLSE, localId, remoteId, null);
                        } catch (IOException ignored) {
                        }
                        break;
                    }
                }

                if (ssl != null) {
                    try {
                        ssl.close();
                    } catch (IOException ignored) {
                    }
                }
                if (progressListener != null) {
                    progressListener.onInstallProgress(100);
                }
                String output = captured.toString("UTF-8").trim();
                boolean success = output.contains("Success");
                return new ShellResult(success, output, success ? null : (output.isEmpty() ? "Android did not return an installation result" : output));
            }
        } catch (Exception e) {
            Log.w(TAG, "Local ADB-TLS APK install failed (port=" + tlsPort + ")", e);
            return new ShellResult(false, "", e.getMessage());
        }
    }

    static ShellResult forceStopPackages(Context context, int tlsPort, List<String> packageNames) {
        StringBuilder sb = new StringBuilder();
        for (String pkg : packageNames) {
            if (!isSafePackageName(pkg)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append("am force-stop ").append(pkg);
        }
        if (sb.length() == 0) {
            return new ShellResult(true, "", null);
        }
        return runShellViaTls(context, tlsPort, sb.toString());
    }

    private static boolean isSafePackageName(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        for (int i = 0; i < pkg.length(); i++) {
            char c = pkg.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static SSLContext buildSslContext(final LocalAdbKeyStore ks) throws Exception {
        KeyManager km = new X509ExtendedKeyManager() {
            @Override
            public String[] getClientAliases(String keyType, Principal[] issuers) {
                return new String[]{"portal"};
            }

            @Override
            public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
                return "portal";
            }

            @Override
            public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
                return "portal";
            }

            @Override
            public String[] getServerAliases(String keyType, Principal[] issuers) {
                return null;
            }

            @Override
            public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
                return null;
            }

            @Override
            public X509Certificate[] getCertificateChain(String alias) {
                return new X509Certificate[]{ks.certificate};
            }

            @Override
            public PrivateKey getPrivateKey(String alias) {
                return ks.privateKey;
            }
        };

        TrustManager tm = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };

        SSLContext ctx;
        try {
            ctx = SSLContext.getInstance("TLSv1.3");
        } catch (Exception e) {
            ctx = SSLContext.getInstance("TLS");
        }
        ctx.init(new KeyManager[]{km}, new TrustManager[]{tm}, new SecureRandom());
        return ctx;
    }

    private static void writePacket(OutputStream out, int cmd, int arg0, int arg1, byte[] data) throws IOException {
        byte[] payload = data != null ? data : new byte[0];
        int crc = 0;
        for (byte b : payload) {
            crc += (b & 0xFF);
        }
        ByteBuffer hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(cmd);
        hdr.putInt(arg0);
        hdr.putInt(arg1);
        hdr.putInt(payload.length);
        hdr.putInt(crc);
        hdr.putInt(cmd ^ 0xffffffff);
        out.write(hdr.array());
        if (payload.length > 0) {
            out.write(payload);
        }
        out.flush();
    }

    private static AdbPacket readPacket(DataInputStream in) throws IOException {
        byte[] hdrBytes = new byte[24];
        in.readFully(hdrBytes);
        ByteBuffer hdr = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN);
        int cmd = hdr.getInt();
        int arg0 = hdr.getInt();
        int arg1 = hdr.getInt();
        int len = hdr.getInt();
        hdr.getInt(); // crc
        hdr.getInt(); // magic
        if (len < 0 || len > ADB_MAXDATA * 2) {
            throw new IOException("Invalid ADB packet length: " + len);
        }
        byte[] payload = new byte[len];
        if (len > 0) {
            in.readFully(payload);
        }
        return new AdbPacket(cmd, arg0, arg1, payload);
    }
}
