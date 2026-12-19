package dev.sdg.server.jobs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Zero-dependency pure-Java Redis RESP2 Pub/Sub relay for instant cross-replica SSE fan-out on
 * non-PostgreSQL metadata databases (Oracle, IBM DB2, SQL Server, MySQL) or hybrid deployments.
 *
 * <p>Supports {@code redis://[user:pass@]host[:port][/db]} and TLS {@code rediss://...} URLs.</p>
 */
public final class RedisRunEventRelay implements Closeable {

    private static final Logger log = LoggerFactory.getLogger(RedisRunEventRelay.class);
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int PUBLISH_SO_TIMEOUT_MS = 5_000;

    private final String host;
    private final int port;
    private final boolean tls;
    private final String username;
    private final String password;
    private final int dbIndex;
    private final String channel;
    private final Consumer<String> onMessage;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final Object publishLock = new Object();

    private Socket pubSocket;
    private BufferedInputStream pubIn;
    private OutputStream pubOut;
    private volatile Socket subSocket;
    private final Thread subscriberThread;

    public RedisRunEventRelay(String redisUrl, String channel, Consumer<String> onMessage) {
        URI uri = URI.create(redisUrl.trim());
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase() : "redis";
        if (!"redis".equals(scheme) && !"rediss".equals(scheme)) {
            throw new IllegalArgumentException("Unsupported Redis URL scheme: " + scheme + " (expected redis:// or rediss://)");
        }
        this.tls = "rediss".equals(scheme);
        this.host = uri.getHost() != null ? uri.getHost() : "127.0.0.1";
        this.port = uri.getPort() > 0 ? uri.getPort() : 6379;

        String rawUserInfo = uri.getRawUserInfo();
        String u = null;
        String p = null;
        if (rawUserInfo != null && !rawUserInfo.isEmpty()) {
            int colon = rawUserInfo.indexOf(':');
            if (colon >= 0) {
                String rawU = rawUserInfo.substring(0, colon);
                String rawP = rawUserInfo.substring(colon + 1);
                u = rawU.isEmpty() ? null : URLDecoder.decode(rawU, StandardCharsets.UTF_8);
                p = rawP.isEmpty() ? null : URLDecoder.decode(rawP, StandardCharsets.UTF_8);
            } else {
                p = URLDecoder.decode(rawUserInfo, StandardCharsets.UTF_8);
            }
        }
        this.username = u;
        this.password = p;

        int db = 0;
        String path = uri.getPath();
        if (path != null && path.length() > 1) {
            try {
                db = Integer.parseInt(path.substring(1).split("/")[0]);
            } catch (NumberFormatException ignored) {
                db = 0;
            }
        }
        this.dbIndex = Math.max(0, db);
        this.channel = channel;
        this.onMessage = onMessage;
        this.subscriberThread = Thread.ofVirtual().name("sdg-redis-sse-subscriber").start(this::subscribeLoop);
    }

    public String describeEndpoint() {
        return (tls ? "rediss://" : "redis://") + host + ":" + port + (dbIndex > 0 ? "/" + dbIndex : "");
    }

    public void publish(String payload) {
        if (!running.get() || payload == null) return;
        synchronized (publishLock) {
            try {
                ensurePublishConnected();
                writeCommand(pubOut, "PUBLISH", channel, payload);
                readRespValue(pubIn);
            } catch (Exception e) {
                log.debug("Redis PUBLISH failed on {} (will reconnect on next event): {}", describeEndpoint(), e.getMessage());
                closePublishSocket();
            }
        }
    }

    @Override
    public void close() {
        running.set(false);
        Socket s = subSocket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
        subscriberThread.interrupt();
        synchronized (publishLock) {
            closePublishSocket();
        }
    }

    private void subscribeLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try (Socket sock = openSocket(0)) {
                this.subSocket = sock;
                BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
                OutputStream out = sock.getOutputStream();
                authenticateAndSelect(in, out);
                writeCommand(out, "SUBSCRIBE", channel);

                while (running.get() && !Thread.currentThread().isInterrupted()) {
                    Object frame = readRespValue(in);
                    if (frame instanceof List<?> arr && arr.size() >= 3 && "message".equals(arr.get(0))) {
                        Object payload = arr.get(2);
                        if (payload instanceof String msg) {
                            onMessage.accept(msg);
                        }
                    }
                }
            } catch (Exception e) {
                if (!running.get() || Thread.currentThread().isInterrupted()) break;
                log.debug("Redis SSE subscriber reconnecting to {}: {}", describeEndpoint(), e.getMessage());
                try {
                    Thread.sleep(2_000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            } finally {
                this.subSocket = null;
            }
        }
    }

    private void ensurePublishConnected() throws IOException {
        if (pubSocket != null && pubSocket.isConnected() && !pubSocket.isClosed()) {
            return;
        }
        closePublishSocket();
        pubSocket = openSocket(PUBLISH_SO_TIMEOUT_MS);
        pubIn = new BufferedInputStream(pubSocket.getInputStream());
        pubOut = pubSocket.getOutputStream();
        authenticateAndSelect(pubIn, pubOut);
    }

    private void closePublishSocket() {
        if (pubSocket != null) {
            try { pubSocket.close(); } catch (IOException ignored) {}
        }
        pubSocket = null;
        pubIn = null;
        pubOut = null;
    }

    private Socket openSocket(int soTimeoutMs) throws IOException {
        Socket sock;
        if (tls) {
            sock = SSLSocketFactory.getDefault().createSocket();
        } else {
            sock = new Socket();
        }
        sock.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        sock.setTcpNoDelay(true);
        if (soTimeoutMs > 0) {
            sock.setSoTimeout(soTimeoutMs);
        }
        return sock;
    }

    private void authenticateAndSelect(BufferedInputStream in, OutputStream out) throws IOException {
        if (password != null) {
            if (username != null) {
                writeCommand(out, "AUTH", username, password);
            } else {
                writeCommand(out, "AUTH", password);
            }
            Object resp = readRespValue(in);
            if (resp instanceof RespError err) {
                throw new IOException("Redis AUTH rejected: " + err.message());
            }
        }
        if (dbIndex > 0) {
            writeCommand(out, "SELECT", String.valueOf(dbIndex));
            Object resp = readRespValue(in);
            if (resp instanceof RespError err) {
                throw new IOException("Redis SELECT failed: " + err.message());
            }
        }
    }

    static void writeCommand(OutputStream out, String... args) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        buf.write(('*' + String.valueOf(args.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        for (String arg : args) {
            byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
            buf.write(('$' + String.valueOf(bytes.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            buf.write(bytes);
            buf.write('\r');
            buf.write('\n');
        }
        out.write(buf.toByteArray());
        out.flush();
    }

    record RespError(String message) {}

    static Object readRespValue(InputStream in) throws IOException {
        int prefix = in.read();
        if (prefix < 0) throw new EOFException("Redis connection closed");
        return switch (prefix) {
            case '+' -> readLine(in);
            case '-' -> new RespError(readLine(in));
            case ':' -> Long.parseLong(readLine(in));
            case '$' -> {
                int len = Integer.parseInt(readLine(in));
                if (len < 0) yield null;
                byte[] data = in.readNBytes(len);
                if (data.length < len) throw new EOFException("Truncated RESP bulk string");
                int cr = in.read();
                int lf = in.read();
                if (cr != '\r' || lf != '\n') throw new IOException("Invalid RESP bulk string terminator");
                yield new String(data, StandardCharsets.UTF_8);
            }
            case '*' -> {
                int count = Integer.parseInt(readLine(in));
                if (count < 0) yield null;
                List<Object> list = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    list.add(readRespValue(in));
                }
                yield list;
            }
            default -> throw new IOException("Unexpected RESP type byte: " + (char) prefix);
        };
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(64);
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) throw new EOFException("Unexpected EOF reading RESP line");
            if (prev == '\r' && b == '\n') {
                byte[] bytes = line.toByteArray();
                return new String(bytes, 0, bytes.length - 1, StandardCharsets.UTF_8);
            }
            line.write(b);
            prev = b;
        }
    }
}
