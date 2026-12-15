package com.pvelogserver;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import de.bwaldvogel.mongo.MongoServer;
import de.bwaldvogel.mongo.backend.memory.MemoryBackend;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Chay HTTP noi bo voi MongoDB gia lap (khong phai MongoDB that). */
class LogFlowTest {
    private static final String KEY = "test-key-0123456789abcdef";
    private static final String READ_KEY = "read-key-0123456789abcdef";
    private final HttpClient http = HttpClient.newHttpClient();
    private MongoServer mongo;
    private MongoClient client;
    private MongoDatabase db;
    private LogStore store;
    private LogApiServer server;

    @BeforeEach
    void setUp() throws Exception {
        mongo = new MongoServer(new MemoryBackend());
        String uri = mongo.bindAndGetConnectionString();
        store = new LogStore(uri, "pve_logs");
        store.init();
        client = MongoClients.create(uri);
        db = client.getDatabase("pve_logs");

        Properties p = new Properties();
        p.setProperty("server.bindAddress", "127.0.0.1");
        p.setProperty("server.port", "0");
        p.setProperty("api.keys", KEY);
        p.setProperty("api.readKeys", READ_KEY);
        p.setProperty("mongo.uri", uri);
        server = new LogApiServer(Config.from(p), store);
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop();
        store.close();
        client.close();
        mongo.shutdown();
    }

    private HttpRequest request(String key, String body) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/v1/logs"))
                .header("X-API-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private int post(String key, String body) throws Exception {
        return http.send(request(key, body), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private static String packet(String type, String match, String data) {
        return "{\"TypeMsg\":\"" + type + "\",\"user_id\":\"1235\",\"match_id\":\"" + match + "\",\"Data\":" + data + "}";
    }

    private static String frames(int from, int to, String move) {
        String e = "{\"Action\":\"Bump\",\"Move\":\"" + move + "\"}";
        return IntStream.rangeClosed(from, to)
                .mapToObj(i -> "{\"Frame\":" + i + ",\"Player\":" + e + ",\"Bot\":" + e + "}")
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
    }

    private static final String STATS = "{\"atk\":10,\"def\":5,\"speed\":3,\"jump\":2}";
    private static final String START = "{\"Player\":" + STATS + ",\"Bot\":" + STATS + "}";
    private static final String END = "{\"Player\":{\"score\":10},\"Bot\":{\"score\":5}}";

    @Test
    void savesWholeMatchAndIgnoresResend() throws Exception {
        assertEquals(200, post(KEY, packet("Start", "0987654321", START)));
        assertEquals(200, post(KEY, packet("Action", "0987654321", frames(1, 30, "Left"))));
        assertEquals(200, post(KEY, packet("Action", "0987654321", frames(1, 30, "Left")))); // gui lai
        assertEquals(200, post(KEY, packet("Action", "0987654321", frames(31, 40, "Right"))));
        assertEquals(200, post(KEY, packet("End", "0987654321", END)));

        var match = db.getCollection("match.1235.0987654321");
        assertEquals(42, match.countDocuments()); // Start + 40 frame + End
        List<Document> docs = match.find().sort(new Document("_id", 1)).into(new java.util.ArrayList<>());
        assertEquals("Start", docs.get(0).getString("TypeMsg"));
        assertEquals("End", docs.get(41).getString("TypeMsg"));
        assertEquals(10, docs.get(0).get("Data", Document.class).get("Player", Document.class).getInteger("atk"));
        assertEquals(5, docs.get(41).get("Data", Document.class).get("Bot", Document.class).getInteger("score"));
    }

    @Test
    void keepsDataWhenPacketsArriveOutOfOrder() throws Exception {
        assertEquals(200, post(KEY, packet("End", "m1", "[" + END + "]")));
        assertEquals(200, post(KEY, packet("Action", "m1", frames(1, 2, "None"))));
        assertEquals(200, post(KEY, packet("Start", "m1", START)));
        assertEquals(4, db.getCollection("match.1235.m1").countDocuments());
    }

    @Test
    void rejectsBadRequestsWithoutWriting() throws Exception {
        String ok = packet("Action", "m2", frames(1, 1, "None"));
        assertEquals(401, post("sai-key", ok));
        for (String bad : List.of(
                "khong phai json",
                ok + "x",
                packet("Action", "m2", "{}"),
                packet("Action", "m2", frames(1, 1, "Up")),
                packet("Action", "../etc", frames(1, 1, "None")),
                packet("Start", "m2", "{\"Player\":" + STATS + "}"),
                packet("Pause", "m2", END))) {
            assertEquals(400, post(KEY, bad), bad);
        }
        assertEquals(413, post(KEY, " ".repeat(1024 * 1024 + 1)));
        assertEquals(0, db.listCollectionNames().into(new java.util.ArrayList<>()).size());
    }

    @Test
    void handlesTwentyMatchesAtOnce() {
        List<CompletableFuture<Integer>> calls = IntStream.range(0, 20)
                .mapToObj(i -> http.sendAsync(request(KEY, packet("Action", "c" + i, frames(1, 30, "None"))),
                        HttpResponse.BodyHandlers.ofString()).thenApply(HttpResponse::statusCode))
                .toList();
        calls.forEach(c -> assertEquals(200, c.join()));
        IntStream.range(0, 20)
                .forEach(i -> assertEquals(30, db.getCollection("match.1235.c" + i).countDocuments()));
    }

    private HttpResponse<String> get(String key, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("X-API-Key", key).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void readsMatchesWithReadKeyOnly() throws Exception {
        post(KEY, packet("Start", "r1", START));
        post(KEY, packet("Action", "r1", frames(1, 3, "Left")));
        post(KEY, packet("End", "r1", END));

        assertEquals(401, get(KEY, "/api/v1/matches").statusCode()); // key cua game khong doc duoc
        assertEquals(401, post(READ_KEY, packet("End", "r2", END))); // key doc khong ghi duoc

        Document list = Document.parse(get(READ_KEY, "/api/v1/matches").body());
        assertEquals(1, list.getInteger("total"));
        Document one = Document.parse(get(READ_KEY, "/api/v1/matches/1235/r1").body());
        assertEquals(3, one.getList("frames", Document.class).size());
        assertEquals(10, one.get("start", Document.class).get("Player", Document.class).getInteger("atk"));

        assertEquals(404, get(READ_KEY, "/api/v1/matches/1235/khong_co").statusCode());
        assertEquals(400, get(READ_KEY, "/api/v1/matches?limit=0").statusCode());
    }

    @Test
    void returns503WhenDatabaseIsDown() throws Exception {
        mongo.shutdownNow();
        assertEquals(503, post(KEY, packet("End", "m3", END)));
    }
}
