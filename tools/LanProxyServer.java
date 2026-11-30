package io.github.ghostplane;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class LanProxyServer {
    private static final ExecutorService POOL = Executors.newCachedThreadPool();

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 7890;
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress("0.0.0.0", port));
        System.out.println("LanProxyServer mixed (HTTP+SOCKS5) listening on 0.0.0.0:" + port);
        while (true) {
            final Socket client = server.accept();
            POOL.execute(() -> handleClient(client));
        }
    }

    private static void handleClient(Socket client) {
        try {
            client.setSoTimeout(30000);
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();
            int first = in.read();
            if (first == -1) {
                client.close();
                return;
            }
            if (first == 0x05) {
                handleSocks5(client, in, out);
            } else {
                handleHttp(client, in, out, first);
            }
        } catch (Exception e) {
            closeQuietly(client);
        }
    }

    private static void handleSocks5(Socket client, InputStream in, OutputStream out) throws IOException {
        int nMethods = in.read();
        if (nMethods <= 0) {
            closeQuietly(client);
            return;
        }
        byte[] methods = new byte[nMethods];
        readFully(in, methods);
        out.write(new byte[]{0x05, 0x00}); // NO AUTH
        out.flush();

        byte[] req = new byte[4];
        readFully(in, req);
        if (req[0] != 0x05 || req[1] != 0x01) { // Only CONNECT
            out.write(new byte[]{0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
            out.flush();
            closeQuietly(client);
            return;
        }
        String host;
        int atyp = req[3] & 0xFF;
        if (atyp == 0x01) {
            byte[] addr = new byte[4];
            readFully(in, addr);
            host = InetAddress.getByAddress(addr).getHostAddress();
        } else if (atyp == 0x03) {
            int len = in.read();
            byte[] dom = new byte[len];
            readFully(in, dom);
            host = new String(dom, StandardCharsets.UTF_8);
        } else if (atyp == 0x04) {
            byte[] addr = new byte[16];
            readFully(in, addr);
            host = InetAddress.getByAddress(addr).getHostAddress();
        } else {
            closeQuietly(client);
            return;
        }
        int p1 = in.read();
        int p2 = in.read();
        int port = ((p1 & 0xFF) << 8) | (p2 & 0xFF);

        Socket remote = new Socket();
        remote.connect(new InetSocketAddress(host, port), 10000);
        remote.setSoTimeout(0);
        client.setSoTimeout(0);
        out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
        out.flush();
        relay(client, remote);
    }

    private static void handleHttp(Socket client, InputStream in, OutputStream out, int firstByte) throws IOException {
        StringBuilder headerBuf = new StringBuilder();
        headerBuf.append((char) firstByte);
        int prev = 0;
        int b;
        while ((b = in.read()) != -1) {
            headerBuf.append((char) b);
            if (headerBuf.length() > 16384) {
                closeQuietly(client);
                return;
            }
            int len = headerBuf.length();
            if (len >= 4 && headerBuf.charAt(len - 4) == '\r' && headerBuf.charAt(len - 3) == '\n'
                    && headerBuf.charAt(len - 2) == '\r' && headerBuf.charAt(len - 1) == '\n') {
                break;
            }
            prev = b;
        }
        String raw = headerBuf.toString();
        int lineEnd = raw.indexOf("\r\n");
        if (lineEnd <= 0) {
            closeQuietly(client);
            return;
        }
        String firstLine = raw.substring(0, lineEnd);
        String[] parts = firstLine.split(" ");
        if (parts.length < 3) {
            closeQuietly(client);
            return;
        }
        String method = parts[0];
        String target = parts[1];
        if ("CONNECT".equalsIgnoreCase(method)) {
            int colon = target.lastIndexOf(':');
            String host = colon > 0 ? target.substring(0, colon) : target;
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            int port = colon > 0 ? Integer.parseInt(target.substring(colon + 1)) : 443;
            Socket remote = new Socket();
            remote.connect(new InetSocketAddress(host, port), 10000);
            remote.setSoTimeout(0);
            client.setSoTimeout(0);
            out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            relay(client, remote);
        } else {
            // Plain HTTP proxy request: http://host[:port]/path
            String host = null;
            int port = 80;
            String restUrl = target;
            if (target.startsWith("http://")) {
                String noScheme = target.substring(7);
                int slash = noScheme.indexOf('/');
                String hostPort = slash >= 0 ? noScheme.substring(0, slash) : noScheme;
                restUrl = slash >= 0 ? noScheme.substring(slash) : "/";
                int colon = hostPort.lastIndexOf(':');
                host = colon > 0 ? hostPort.substring(0, colon) : hostPort;
                if (colon > 0) port = Integer.parseInt(hostPort.substring(colon + 1));
            } else {
                for (String ln : raw.split("\r\n")) {
                    if (ln.regionMatches(true, 0, "Host:", 0, 5)) {
                        String hp = ln.substring(5).trim();
                        int colon = hp.lastIndexOf(':');
                        host = colon > 0 ? hp.substring(0, colon) : hp;
                        if (colon > 0) port = Integer.parseInt(hp.substring(colon + 1));
                        break;
                    }
                }
            }
            if (host == null || host.isEmpty()) {
                closeQuietly(client);
                return;
            }
            Socket remote = new Socket();
            remote.connect(new InetSocketAddress(host, port), 10000);
            remote.setSoTimeout(0);
            client.setSoTimeout(0);
            String rewritten = method + " " + restUrl + " " + parts[2] + raw.substring(lineEnd);
            OutputStream rOut = remote.getOutputStream();
            rOut.write(rewritten.getBytes(StandardCharsets.ISO_8859_1));
            rOut.flush();
            relay(client, remote);
        }
    }

    private static void relay(Socket a, Socket b) {
        POOL.execute(() -> copyStream(a, b));
        copyStream(b, a);
    }

    private static void copyStream(Socket src, Socket dst) {
        byte[] buf = new byte[16384];
        try (InputStream in = src.getInputStream(); OutputStream out = dst.getOutputStream()) {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (Exception ignored) {
        } finally {
            closeQuietly(src);
            closeQuietly(dst);
        }
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int r = in.read(buf, off, buf.length - off);
            if (r < 0) throw new IOException("EOF");
            off += r;
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }
}
