package com.pvelogserver;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.WriteModel;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.set;
import static com.mongodb.client.model.Updates.setOnInsert;

/**
 * Moi tran la 1 collection ten "match.<user_id>.<match_id>", gom:
 *   _id = -1              : goi Start
 *   _id = so frame        : 1 document / frame
 *   _id = Long.MAX_VALUE  : goi End
 * Sap xep {_id: 1} se ra dung thu tu Start -> cac frame -> End.
 *
 * Moi thao tac la upsert theo _id, nen game gui lai 1 goi (do mat mang)
 * khong tao du lieu trung. Goi den sai thu tu van duoc luu.
 */
public class LogStore implements AutoCloseable {
    static final long START_ID = -1L;
    static final long END_ID = Long.MAX_VALUE;

    private final MongoClient client;
    private final MongoDatabase db;

    public LogStore(String uri, String database) {
        client = MongoClients.create(MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(uri))
                .applyToClusterSettings(b -> b.serverSelectionTimeout(5, TimeUnit.SECONDS))
                .applyToSocketSettings(b -> b.readTimeout(15, TimeUnit.SECONDS))
                .build());
        db = client.getDatabase(database).withWriteConcern(WriteConcern.ACKNOWLEDGED);
    }

    /** Chay luc khoi dong: dung som neu khong ket noi / dang nhap duoc MongoDB. */
    public void init() {
        db.listCollectionNames().first();
    }

    /** ID khong chua dau cham nen 2 tran khac nhau khong the trung ten collection. */
    static String collectionName(String userId, String matchId) {
        return "match." + userId + "." + matchId;
    }

    public void save(Packet p) {
        MongoCollection<Document> match = db.getCollection(collectionName(p.userId(), p.matchId()));
        Date now = new Date();
        UpdateOptions upsert = new UpdateOptions().upsert(true);

        switch (p.type()) {
            case Start, End -> {
                long id = p.type() == Packet.Type.Start ? START_ID : END_ID;
                match.updateOne(eq("_id", id), combine(
                        common(p, now), set("Data", p.data())), upsert);
            }
            case Action -> {
                List<WriteModel<Document>> writes = new ArrayList<>(p.frames().size());
                for (Document f : p.frames()) {
                    Object frame = f.get("Frame");
                    writes.add(new UpdateOneModel<>(eq("_id", frame), combine(
                            common(p, now), set("Frame", frame),
                            set("Player", f.get("Player")), set("Bot", f.get("Bot"))), upsert));
                }
                match.bulkWrite(writes);
            }
        }
    }

    private static Bson common(Packet p, Date now) {
        return combine(set("TypeMsg", p.type().name()), set("user_id", p.userId()),
                set("match_id", p.matchId()), setOnInsert("receivedAt", now));
    }

    public record MatchPage(int total, List<Document> items) {}

    /** Danh sach tran, cu truoc moi sau (tran moi nam cuoi nen chia trang khong bi lech). */
    public MatchPage list(Date from, Date to, int limit, int offset) {
        List<Map.Entry<Date, String>> all = new ArrayList<>();
        for (String name : db.listCollectionNames()) {
            if (!name.startsWith("match.")) {
                continue;
            }
            Document first = db.getCollection(name).find().sort(new Document("receivedAt", 1)).first();
            if (first == null) {
                continue;
            }
            Date at = first.getDate("receivedAt");
            if ((from == null || !at.before(from)) && (to == null || at.before(to))) {
                all.add(Map.entry(at, name));
            }
        }
        all.sort(Map.Entry.<Date, String>comparingByKey().thenComparing(Map.Entry.comparingByValue()));

        List<Document> items = new ArrayList<>();
        for (int i = offset; i < all.size() && items.size() < limit; i++) {
            MongoCollection<Document> match = db.getCollection(all.get(i).getValue());
            Document first = match.find().first();
            Document start = match.find(eq("_id", START_ID)).first();
            Document end = match.find(eq("_id", END_ID)).first();
            items.add(new Document("user_id", first.getString("user_id"))
                    .append("match_id", first.getString("match_id"))
                    .append("received_at", all.get(i).getKey().toInstant().toString())
                    .append("frame_count", match.countDocuments(eq("TypeMsg", "Action")))
                    .append("finished", end != null)
                    .append("start", start == null ? null : start.get("Data"))
                    .append("end", end == null ? null : end.get("Data")));
        }
        return new MatchPage(all.size(), items);
    }

    /** Toan bo 1 tran; null neu khong co. */
    public Document get(String userId, String matchId) {
        Object start = null;
        Object end = null;
        List<Document> frames = new ArrayList<>();
        boolean found = false;
        for (Document d : db.getCollection(collectionName(userId, matchId)).find().sort(new Document("_id", 1))) {
            found = true;
            switch (d.getString("TypeMsg")) {
                case "Start" -> start = d.get("Data");
                case "End" -> end = d.get("Data");
                default -> frames.add(new Document("Frame", d.get("Frame"))
                        .append("Player", d.get("Player")).append("Bot", d.get("Bot")));
            }
        }
        return !found ? null : new Document("user_id", userId).append("match_id", matchId)
                .append("start", start).append("end", end).append("frames", frames);
    }

    @Override
    public void close() {
        client.close();
    }
}
