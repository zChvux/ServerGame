package com.pvelogserver;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.bson.Document;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 1 goi tin game gui len, da duoc kiem tra hop le.
 * Start/End: data = { Player, Bot }. Action: frames = danh sach frame.
 */
public record Packet(Type type, String userId, String matchId, Document data, List<Document> frames) {

    public enum Type { Start, Action, End }

    /** Game gui 30 frame/goi; gioi han rong hon de khong mat du lieu neu game doi moc gui. */
    public static final int MAX_FRAMES = 1000;

    static final Pattern ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Set<String> MOVES = Set.of("None", "Left", "Right");
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    public static class Invalid extends Exception {
        private static final long serialVersionUID = 1L;

        Invalid(String message) {
            super(message);
        }
    }

    public static Packet parse(byte[] body) throws Invalid {
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (JsonProcessingException e) {
            throw new Invalid("JSON khong hop le: " + e.getOriginalMessage());
        } catch (IOException e) {
            throw new Invalid("Khong doc duoc noi dung goi tin");
        }
        require(root != null && root.isObject(), "Goi tin phai la 1 JSON object");

        Type type = switch (root.path("TypeMsg").asText("")) {
            case "Start" -> Type.Start;
            case "Action" -> Type.Action;
            case "End" -> Type.End;
            default -> throw new Invalid("TypeMsg phai la Start, Action hoac End");
        };
        String userId = id(root, "user_id");
        String matchId = id(root, "match_id");
        JsonNode data = root.path("Data");

        if (type == Type.Action) {
            require(data.isArray() && !data.isEmpty(), "Data cua goi Action phai la mang frame, khong rong");
            require(data.size() <= MAX_FRAMES, "Toi da " + MAX_FRAMES + " frame moi goi");
            List<Document> frames = new ArrayList<>(data.size());
            Set<Long> seen = new HashSet<>();
            for (JsonNode f : data) {
                require(f.isObject(), "Moi phan tu trong Data phai la object");
                JsonNode n = f.path("Frame");
                require(n.isIntegralNumber() && n.canConvertToLong() && n.asLong() >= 0
                                && n.asLong() < Long.MAX_VALUE,
                        "Frame phai la so nguyen >= 0");
                require(seen.add(n.asLong()), "Frame " + n.asLong() + " bi lap trong cung 1 goi");
                for (String who : new String[] {"Player", "Bot"}) {
                    JsonNode e = f.path(who);
                    require(e.path("Action").isTextual(), who + ".Action phai la chuoi (Frame " + n.asLong() + ")");
                    require(MOVES.contains(e.path("Move").asText("")),
                            who + ".Move phai la None, Left hoac Right (Frame " + n.asLong() + ")");
                }
                Document d = toDocument(f);
                d.put("Frame", n.asLong());
                frames.add(d);
            }
            return new Packet(type, userId, matchId, null, frames);
        }

        // Start / End: chap nhan object, hoac mang co dung 1 object
        if (data.isArray() && data.size() == 1) {
            data = data.get(0);
        }
        String[] fields = type == Type.Start
                ? new String[] {"atk", "def", "speed", "jump"}
                : new String[] {"score"};
        for (String who : new String[] {"Player", "Bot"}) {
            for (String field : fields) {
                require(data.path(who).path(field).isNumber(), "Data." + who + "." + field + " phai la so");
            }
        }
        return new Packet(type, userId, matchId, toDocument(data), List.of());
    }

    private static String id(JsonNode root, String field) throws Invalid {
        JsonNode n = root.path(field);
        require(n.isTextual() && ID.matcher(n.asText()).matches(),
                field + " phai la chuoi 1-64 ky tu a-z A-Z 0-9 _ -");
        return n.asText();
    }

    private static Document toDocument(JsonNode node) throws Invalid {
        try {
            return Document.parse(JSON.writeValueAsString(checkKeys(node)));
        } catch (JsonProcessingException | RuntimeException e) {
            throw new Invalid("Du lieu trong Data khong luu duoc");
        }
    }

    /** Ten truong bat dau bang $ hoac co dau cham se gay loi / hieu sai trong MongoDB. */
    private static JsonNode checkKeys(JsonNode node) throws Invalid {
        if (node.isObject()) {
            var names = node.fieldNames();
            while (names.hasNext()) {
                String name = names.next();
                require(!name.startsWith("$") && !name.contains("."), "Ten truong khong hop le trong Data");
            }
        }
        for (JsonNode child : node) {
            checkKeys(child);
        }
        return node;
    }

    private static void require(boolean ok, String message) throws Invalid {
        if (!ok) {
            throw new Invalid(message);
        }
    }
}
