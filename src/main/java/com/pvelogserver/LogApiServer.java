package com.pvelogserver;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.bson.Document;
import org.bson.json.JsonMode;
import org.bson.json.JsonWriterSettings;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * POST /api/v1/logs    (header X-API-Key) - nhan goi Start / Action / End
 * GET  /api/v1/matches?from=&to=&limit=&offset=   (key doc) - danh sach tran
 * GET  /api/v1/matches/{user_id}/{match_id}       (key doc) - toan bo 1 tran
 * GET  /api/v1/health
 *
 * Chi tra 200 SAU KHI MongoDB da xac nhan ghi. Game nhan 503 hoac mat ket noi
 * thi gui lai dung goi do (an toan, khong bi trung).
 */
public class LogApiServer {
    private static final Logger LOGGER = Logger.getLogger(LogApiServer.class.getName());
    private static final int MAX_BODY_BYTES = 1024 * 1024;

    private final HttpServer server;
    private final ExecutorService pool;
    private final LogStore store;
    private final List<byte[]> keyHashes;
    private final List<byte[]> readKeyHashes;

    public LogApiServer(Config config, LogStore store) throws Exception {
        // Cat cac client gui/nhan qua cham de khong giu thread mai (phai dat truoc khi tao server)
        System.setProperty("sun.net.httpserver.maxReqTime", "30");
        System.setProperty("sun.net.httpserver.maxRspTime", "60");

        this.store = store;
        this.keyHashes = config.apiKeys().stream().map(LogApiServer::sha256).toList();
        this.readKeyHashes = config.readKeys().stream().map(LogApiServer::sha256).toList();

        InetSocketAddress address = new InetSocketAddress(config.bindAddress(), config.port());
        if (config.tlsKeystore().isEmpty()) {
            server = HttpServer.create(address, 0);
        } else {
            HttpsServer https = HttpsServer.create(address, 0);
            https.setHttpsConfigurator(new HttpsConfigurator(
                    sslContext(config.tlsKeystore(), config.tlsKeystorePassword())));
            server = https;
        }
        pool = Executors.newFixedThreadPool(config.threads());
        server.setExecutor(pool);
        server.createContext("/", this::handle);
    }

    public void start() {
        server.start();
        LOGGER.info("Dang nhan log tren " + (server instanceof HttpsServer ? "HTTPS" : "HTTP (sau reverse proxy)")
                + " cong " + port());
    }

    public void stop() {
        server.stop(1);
        pool.shutdown();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange ex) {
        try (ex) {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            if (path.equals("/api/v1/health") && method.equals("GET")) {
                reply(ex, 200, "{\"status\":\"OK\"}");
            } else if (path.equals("/api/v1/matches") || path.startsWith("/api/v1/matches/")) {
                read(ex, path);
            } else if (!path.equals("/api/v1/logs")) {
                error(ex, 404, "Duong dan khong ton tai");
            } else if (!method.equals("POST")) {
                error(ex, 405, "Chi ho tro POST");
            } else if (!authorized(ex.getRequestHeaders().getFirst("X-API-Key"), keyHashes)) {
                error(ex, 401, "Thieu hoac sai X-API-Key");
            } else {
                receive(ex);
            }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Loi ket noi voi client", e);
        }
    }

    private void receive(HttpExchange ex) throws IOException {
        byte[] body = ex.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            error(ex, 413, "Goi tin qua lon (toi da 1 MB)");
            return;
        }
        Packet packet;
        try {
            packet = Packet.parse(body);
        } catch (Packet.Invalid e) {
            LOGGER.warning("Tu choi goi tin: " + e.getMessage());
            error(ex, 400, e.getMessage());
            return;
        }
        try {
            store.save(packet);
        } catch (RuntimeException e) {
            LOGGER.log(Level.SEVERE, "Khong ghi duoc MongoDB (match " + packet.matchId() + ")", e);
            error(ex, 503, "Chua luu duoc, hay gui lai");
            return;
        }
        LOGGER.info("Da luu " + packet.type() + " user=" + packet.userId() + " match=" + packet.matchId()
                + (packet.type() == Packet.Type.Action ? " frames=" + packet.frames().size() : ""));
        reply(ex, 200, "{\"status\":\"OK\",\"saved_frames\":" + packet.frames().size() + "}");
    }

    private void read(HttpExchange ex, String path) throws IOException {
        if (!authorized(ex.getRequestHeaders().getFirst("X-API-Key"), readKeyHashes)) {
            error(ex, 401, "Thieu hoac sai X-API-Key");
            return;
        }
        if (!ex.getRequestMethod().equals("GET")) {
            error(ex, 405, "Chi ho tro GET");
            return;
        }
        Document result;
        try {
            String[] seg = path.split("/"); // "", api, v1, matches, user_id, match_id
            if (seg.length == 4) {
                Map<String, String> q = query(ex.getRequestURI().getRawQuery());
                int limit = Math.min(number(q, "limit", 100, 1), 1000);
                int offset = number(q, "offset", 0, 0);
                LogStore.MatchPage page = store.list(day(q, "from"), day(q, "to"), limit, offset);
                result = new Document("total", page.total()).append("limit", limit)
                        .append("offset", offset).append("items", page.items());
            } else if (seg.length == 6 && Packet.ID.matcher(seg[4]).matches() && Packet.ID.matcher(seg[5]).matches()) {
                result = store.get(seg[4], seg[5]);
                if (result == null) {
                    error(ex, 404, "Khong co tran nay");
                    return;
                }
            } else {
                error(ex, 404, "Duong dan khong ton tai");
                return;
            }
        } catch (IllegalArgumentException | DateTimeException e) {
            error(ex, 400, "Tham so khong hop le (from, to: yyyy-MM-dd; limit >= 1; offset >= 0)");
            return;
        } catch (RuntimeException e) {
            LOGGER.log(Level.SEVERE, "Khong doc duoc MongoDB", e);
            error(ex, 503, "Khong doc duoc du lieu, thu lai sau");
            return;
        }
        reply(ex, 200, result.toJson(JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).build()));
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> q = new HashMap<>();
        if (raw == null || raw.isEmpty()) {
            return q;
        }
        for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length != 2 || !Set.of("from", "to", "limit", "offset").contains(kv[0])) {
                throw new IllegalArgumentException(pair);
            }
            q.put(kv[0], kv[1]);
        }
        return q;
    }

    private static int number(Map<String, String> q, String name, int fallback, int min) {
        int n = q.containsKey(name) ? Integer.parseInt(q.get(name)) : fallback;
        if (n < min) {
            throw new IllegalArgumentException(name);
        }
        return n;
    }

    /** yyyy-MM-dd, tinh tu 00:00 UTC. */
    private static Date day(Map<String, String> q, String name) {
        return q.containsKey(name)
                ? Date.from(LocalDate.parse(q.get(name)).atStartOfDay(ZoneOffset.UTC).toInstant())
                : null;
    }

    private static boolean authorized(String key, List<byte[]> hashes) {
        if (key == null) {
            return false;
        }
        byte[] hash = sha256(key);
        boolean ok = false;
        for (byte[] k : hashes) {
            ok |= MessageDigest.isEqual(k, hash);
        }
        return ok;
    }

    private static void error(HttpExchange ex, int status, String message) throws IOException {
        String safe = message.replaceAll("[\"\\\\\\p{Cntrl}]", " ");
        reply(ex, status, "{\"status\":\"ERROR\",\"message\":\"" + safe + "\"}");
    }

    private static void reply(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static SSLContext sslContext(String keystore, String password) throws Exception {
        char[] pw = password.toCharArray();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(Path.of(keystore))) {
            ks.load(in, pw);
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pw);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }
}
