package com.pvelogserver.api;

import com.pvelogserver.db.DbConfig;
import com.pvelogserver.storage.CsvLogWriter;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HexFormat;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * API CHI DOC (GET) de nguoi train AI lay du lieu da luu, thay vi doc thang MySQL.
 * Dung HTTP server co san cua JDK (khong them thu vien). Chay tren cong rieng, tach biet
 * voi cong nhan log (TCP 9000).
 *
 * Duong dan (tat ca can header X-API-Key, tru /health):
 *   GET /api/v1/health
 *   GET /api/v1/matches?from=&to=&order=&limit=&offset=
 *   GET /api/v1/matches/{match_id}
 *   GET /api/v1/matches/{match_id}/file        (tra NGUYEN file CSV goc cua tran, khong doi 1 byte)
 *
 * Bao mat: fail-closed (khong co api.keys hop le thi API khong chay), chi doc, khoa so sanh
 * bang bam SHA-256 khong dung so sanh chuoi thuong, moi tham so deu duoc kiem tra chat,
 * loi tra ve khong lo chi tiet ben trong. Co the bat HTTPS (api.tls.keystore).
 */
public class ApiServer {
    private static final Logger LOGGER = Logger.getLogger(ApiServer.class.getName());

    private static final int MIN_KEY_LENGTH = 16;
    private static final String HEALTH_PATH = "/api/v1/health";
    private static final Pattern MATCH_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern DATE_TIME =
            Pattern.compile("^(\\d{4}-\\d{2}-\\d{2})(?:[T ](\\d{2}:\\d{2})(?::(\\d{2}))?)?$");
    private static final DateTimeFormatter SQL_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final Set<String> LIST_PARAMS = new HashSet<>(Arrays.asList("from", "to", "order", "limit", "offset"));
    private static final Set<String> NO_PARAMS = new HashSet<>();

    private static final int DEFAULT_PAGE_SIZE = 100;

    private final HttpServer server;
    private final boolean tls;
    private final int port;
    private final List<byte[]> keyHashes;
    private final int maxPageSize;
    private final ApiQueries queries = new ApiQueries();

    private ApiServer(HttpServer server, boolean tls, int port, List<byte[]> keyHashes, int maxPageSize) {
        this.server = server;
        this.tls = tls;
        this.port = port;
        this.keyHashes = keyHashes;
        this.maxPageSize = maxPageSize;
    }

    /** Doc cau hinh va tao API. Tra ve null neu API khong duoc bat (khong co api.keys hop le). */
    public static ApiServer fromConfig() throws Exception {
        List<byte[]> hashes = new ArrayList<>();
        for (String key : DbConfig.getApiKeys()) {
            if (key.length() < MIN_KEY_LENGTH) {
                LOGGER.warning("API: bo qua 1 khoa trong api.keys vi qua ngan (toi thieu " + MIN_KEY_LENGTH + " ky tu)");
                continue;
            }
            hashes.add(sha256(key));
        }
        if (hashes.isEmpty()) {
            LOGGER.info("API lay du lieu: TAT (chua co api.keys hop le trong application.properties)");
            return null;
        }

        int port = DbConfig.getApiPort();
        InetSocketAddress addr = new InetSocketAddress(DbConfig.getApiBindAddress(), port);
        HttpServer srv;
        boolean tls = false;
        String keystore = DbConfig.getApiTlsKeystore();
        if (keystore != null && !keystore.isEmpty()) {
            HttpsServer https = HttpsServer.create(addr, 0);
            https.setHttpsConfigurator(new HttpsConfigurator(buildSslContext(keystore, DbConfig.getApiTlsKeystorePassword())));
            srv = https;
            tls = true;
        } else {
            srv = HttpServer.create(addr, 0);
        }

        ApiServer api = new ApiServer(srv, tls, port, hashes, DbConfig.getApiMaxPageSize());
        srv.createContext("/", api::handle);
        srv.setExecutor(Executors.newFixedThreadPool(DbConfig.getApiThreads(), r -> {
            Thread t = new Thread(r, "api-worker");
            t.setDaemon(true);
            return t;
        }));
        return api;
    }

    public void start() {
        server.start();
        LOGGER.info("API lay du lieu dang chay (" + (tls ? "HTTPS" : "HTTP") + ") tren cong " + port
                + ", toi da " + maxPageSize + " tran moi lan goi");
        if (!tls) {
            LOGGER.warning("API dang chay HTTP KHONG ma hoa: API key va du lieu di duoi dang chu thuong tren mang. "
                    + "Nen bat HTTPS (api.tls.keystore) hoac gioi han IP truy cap bang firewall.");
        }
    }

    // ------------------------------------------------------------------ xu ly request

    private void handle(HttpExchange ex) {
        long t0 = System.nanoTime();
        String path = ex.getRequestURI().getRawPath();
        int status = 500;
        try {
            status = route(ex, path);
        } catch (ApiException e) {
            status = e.status;
            sendErrorIfPossible(ex, e.status, e.code, e.getMessage(), e.allow);
        } catch (SQLException e) {
            status = 503;
            LOGGER.log(Level.WARNING, "API: loi database khi xu ly " + path, e);
            sendErrorIfPossible(ex, 503, "database_unavailable", "Khong truy van duoc co so du lieu, thu lai sau", null);
        } catch (Throwable t) {
            status = 500;
            LOGGER.log(Level.SEVERE, "API: loi khong du kien khi xu ly " + path, t);
            sendErrorIfPossible(ex, 500, "internal_error", "Loi may chu", null);
        } finally {
            ex.close();
            if (!HEALTH_PATH.equals(path)) {
                long ms = (System.nanoTime() - t0) / 1_000_000;
                LOGGER.info("API " + ex.getRequestMethod() + " " + path + " -> " + status + " (" + ms + " ms) tu "
                        + ex.getRemoteAddress().getAddress().getHostAddress());
            }
        }
    }

    private int route(HttpExchange ex, String path) throws Exception {
        String method = ex.getRequestMethod();

        if (HEALTH_PATH.equals(path)) { // khong can key, khong tra du lieu nao
            if (!"GET".equals(method)) {
                throw new ApiException(405, "method_not_allowed", "Chi ho tro GET", "GET");
            }
            parseQuery(ex.getRequestURI().getRawQuery(), NO_PARAMS);
            sendJson(ex, 200, "{\"status\":\"ok\"}");
            return 200;
        }

        authenticate(ex); // moi duong dan khac deu can key (ke ca duong dan khong ton tai)
        if (!"GET".equals(method)) {
            throw new ApiException(405, "method_not_allowed", "API chi ho tro GET (chi doc)", "GET");
        }

        String[] seg = path.split("/"); // "", "api", "v1", "matches", ...
        if (seg.length >= 4 && seg[1].equals("api") && seg[2].equals("v1") && seg[3].equals("matches")) {
            if (seg.length == 4) {
                return listMatches(ex);
            }
            String matchId = seg[4];
            if (!MATCH_ID.matcher(matchId).matches()) {
                throw new ApiException(400, "bad_match_id", "match_id chi gom a-z A-Z 0-9 _ - va toi da 64 ky tu");
            }
            if (seg.length == 5) {
                return getMatch(ex, matchId);
            }
            if (seg.length == 6 && seg[5].equals("file")) {
                return getFile(ex, matchId);
            }
        }
        throw new ApiException(404, "not_found", "Duong dan khong ton tai");
    }

    private void authenticate(HttpExchange ex) throws ApiException {
        String provided = ex.getRequestHeaders().getFirst("X-API-Key");
        boolean ok = false;
        if (provided != null) {
            byte[] h = sha256(provided);
            for (byte[] k : keyHashes) { // khong thoat som, tranh lo thong tin qua thoi gian xu ly
                ok |= MessageDigest.isEqual(k, h);
            }
        }
        if (!ok) {
            throw new ApiException(401, "unauthorized", "Thieu hoac sai API key (gui qua header X-API-Key)");
        }
    }

    // ------------------------------------------------------------------ cac endpoint

    private int listMatches(HttpExchange ex) throws Exception {
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery(), LIST_PARAMS);

        int limit = Math.min(DEFAULT_PAGE_SIZE, maxPageSize);
        if (q.containsKey("limit")) {
            limit = Math.min(parseInt("limit", q.get("limit"), 1), maxPageSize); // qua lon thi tu cat xuong toi da
        }
        int offset = q.containsKey("offset") ? parseInt("offset", q.get("offset"), 0) : 0;
        String from = q.containsKey("from") ? parseTimestamp("from", q.get("from")) : null;
        String to = q.containsKey("to") ? parseTimestamp("to", q.get("to")) : null;
        String order = q.getOrDefault("order", "desc").toLowerCase(Locale.ROOT);
        if (!order.equals("asc") && !order.equals("desc")) {
            throw new ApiException(400, "bad_parameter", "order chi nhan asc hoac desc");
        }

        long total = queries.count(from, to);
        List<ApiQueries.MatchInfo> items = queries.list(from, to, order.equals("asc"), limit, offset);

        StringBuilder sb = new StringBuilder(256 + items.size() * 110);
        sb.append("{\"total\":").append(total)
          .append(",\"limit\":").append(limit)
          .append(",\"offset\":").append(offset)
          .append(",\"order\":\"").append(order).append("\",\"items\":[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(',');
            ApiQueries.MatchInfo m = items.get(i);
            appendMatchJson(sb, m, fileSize(m), null, false);
        }
        sb.append("]}");
        sendJson(ex, 200, sb.toString());
        return 200;
    }

    private int getMatch(HttpExchange ex, String matchId) throws Exception {
        parseQuery(ex.getRequestURI().getRawQuery(), NO_PARAMS);
        ApiQueries.MatchInfo m = queries.find(matchId);
        if (m == null) {
            throw new ApiException(404, "match_not_found", "Khong co tran nay");
        }
        Long size = null;
        Long rows = null;
        Path file = resolveLogFile(m.csvPath);
        if (file != null) {
            try {
                byte[] data = Files.readAllBytes(file);
                size = (long) data.length;
                rows = countRows(data);
            } catch (IOException ignored) {
                // file vua bi xoa: de null
            }
        }
        StringBuilder sb = new StringBuilder(200);
        appendMatchJson(sb, m, size, rows, true);
        sendJson(ex, 200, sb.toString());
        return 200;
    }

    /** Tra ve NGUYEN file CSV goc (tung byte nhu game da ghi) - nguoi train AI doc dung file nay. */
    private int getFile(HttpExchange ex, String matchId) throws Exception {
        parseQuery(ex.getRequestURI().getRawQuery(), NO_PARAMS);
        ApiQueries.MatchInfo m = queries.find(matchId);
        if (m == null) {
            throw new ApiException(404, "match_not_found", "Khong co tran nay");
        }
        byte[] data;
        try {
            Path file = resolveLogFile(m.csvPath);
            if (file == null) {
                throw new NoSuchFileException(String.valueOf(m.csvPath));
            }
            data = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            throw new ApiException(404, "file_not_found", "File log cua tran nay khong con tren server");
        }

        Headers h = ex.getResponseHeaders();
        h.set("X-Row-Count", String.valueOf(countRows(data)));      // so dong du lieu (khong tinh dong tieu de)
        h.set("X-Content-SHA256", sha256Hex(data));                 // client doi chieu de chac file khong bi hong
        h.set("Content-Disposition", "attachment; filename=\"" + matchId + ".csv\"");
        send(ex, 200, "text/csv; charset=utf-8", data);
        return 200;
    }

    // ------------------------------------------------------------------ kiem tra tham so

    private static Map<String, String> parseQuery(String raw, Set<String> allowed) throws ApiException {
        Map<String, String> out = new HashMap<>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            String v = eq < 0 ? "" : pair.substring(eq + 1);
            try {
                k = URLDecoder.decode(k, "UTF-8");
                v = URLDecoder.decode(v, "UTF-8");
            } catch (IllegalArgumentException | UnsupportedEncodingException e) {
                throw new ApiException(400, "bad_query", "Chuoi tham so khong hop le");
            }
            if (!allowed.contains(k)) {
                throw new ApiException(400, "unknown_parameter",
                        "Tham so khong ho tro: " + safeEcho(k) + (allowed.isEmpty() ? " (duong dan nay khong nhan tham so)"
                                : ". Tham so hop le: " + new java.util.TreeSet<>(allowed)));
            }
            out.put(k, v);
        }
        return out;
    }

    private static int parseInt(String name, String value, int min) throws ApiException {
        try {
            int n = Integer.parseInt(value);
            if (n >= min) return n;
        } catch (NumberFormatException ignored) {
            // roi xuong throw ben duoi
        }
        throw new ApiException(400, "bad_parameter", name + " phai la so nguyen >= " + min);
    }

    /** Nhan yyyy-MM-dd hoac yyyy-MM-ddTHH:mm[:ss]; chuan hoa thanh 'yyyy-MM-dd HH:mm:ss'. */
    private static String parseTimestamp(String name, String value) throws ApiException {
        Matcher m = DATE_TIME.matcher(value);
        if (m.matches()) {
            try {
                LocalDate d = LocalDate.parse(m.group(1));
                LocalTime t = m.group(2) == null
                        ? LocalTime.MIDNIGHT
                        : LocalTime.parse(m.group(2) + ":" + (m.group(3) == null ? "00" : m.group(3)));
                return LocalDateTime.of(d, t).format(SQL_TS);
            } catch (DateTimeException ignored) {
                // roi xuong throw ben duoi
            }
        }
        throw new ApiException(400, "bad_parameter", name + " phai co dang yyyy-MM-dd hoac yyyy-MM-ddTHH:mm:ss");
    }

    // ------------------------------------------------------------------ gui phan hoi / tien ich

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        send(ex, status, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange ex, int status, String contentType, byte[] body) throws IOException {
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", contentType);
        h.set("Cache-Control", "no-store");
        h.set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        }
    }

    private static void sendErrorIfPossible(HttpExchange ex, int status, String code, String message, String allow) {
        if (ex.getResponseCode() != -1) {
            return; // tieu de da gui roi, khong the doi
        }
        try {
            if (allow != null) {
                ex.getResponseHeaders().set("Allow", allow);
            }
            sendJson(ex, status, "{\"error\":" + jsonStr(code) + ",\"message\":" + jsonStr(message) + "}");
        } catch (IOException ignored) {
            // client da ngat ket noi
        }
    }

    private static void appendMatchJson(StringBuilder sb, ApiQueries.MatchInfo m, Long size, Long rows, boolean detail) {
        sb.append("{\"match_id\":").append(jsonStr(m.matchId))
          .append(",\"received_at\":").append(jsonStr(m.receivedAt))
          .append(",\"size_bytes\":").append(size == null ? "null" : size.toString());
        if (detail) {
            sb.append(",\"row_count\":").append(rows == null ? "null" : rows.toString());
        }
        sb.append('}');
    }

    /**
     * Doi duong dan file luu trong DB thanh file that, CHI chap nhan file nam trong thu muc log cua server.
     * Dung toRealPath nen ca "../" lan symlink tro ra ngoai deu bi loai. Tra ve null neu khong hop le / khong ton tai.
     */
    private static Path resolveLogFile(String csvPath) {
        if (csvPath == null || csvPath.isEmpty()) {
            return null;
        }
        try {
            Path root = Paths.get(CsvLogWriter.LOG_DIR).toRealPath();
            Path file = Paths.get(csvPath).toRealPath();
            return file.startsWith(root) && Files.isRegularFile(file) ? file : null;
        } catch (IOException | InvalidPathException e) {
            return null;
        }
    }

    private static Long fileSize(ApiQueries.MatchInfo m) {
        Path file = resolveLogFile(m.csvPath);
        if (file == null) {
            return null;
        }
        try {
            return Files.size(file);
        } catch (IOException e) {
            return null;
        }
    }

    /** So dong du lieu = so dong - 1 (dong tieu de); dem ca khi dong cuoi khong co xuong dong. */
    private static long countRows(byte[] data) {
        long lines = 0;
        for (byte b : data) {
            if (b == '\n') lines++;
        }
        if (data.length > 0 && data[data.length - 1] != '\n') lines++;
        return Math.max(0, lines - 1);
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String jsonStr(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    /** Cat ngan + bo ky tu dieu khien khi in lai gia tri nguoi dung gui len trong thong bao loi. */
    private static String safeEcho(String s) {
        String t = s.length() > 40 ? s.substring(0, 40) + "..." : s;
        return t.replaceAll("[^\\x20-\\x7E]", "?");
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // SHA-256 luon co san trong JDK
        }
    }

    private static SSLContext buildSslContext(String keystorePath, String password) throws Exception {
        char[] pw = password.toCharArray();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(keystorePath)) {
            ks.load(in, pw);
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pw);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    private static final class ApiException extends Exception {
        private static final long serialVersionUID = 1L;
        final int status;
        final String code;
        final String allow;

        ApiException(int status, String code, String message) {
            this(status, code, message, null);
        }

        ApiException(int status, String code, String message, String allow) {
            super(message);
            this.status = status;
            this.code = code;
            this.allow = allow;
        }
    }
}
