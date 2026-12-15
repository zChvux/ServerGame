package com.pvelogserver;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Doc cau hinh tu file application.properties trong thu muc dang chay.
 * Khong dong goi mat khau / API key vao jar.
 */
public record Config(
        String bindAddress,
        int port,
        int threads,
        String tlsKeystore,
        String tlsKeystorePassword,
        List<String> apiKeys,
        List<String> readKeys,
        String mongoUri,
        String mongoDatabase) {

    private static final int MIN_KEY_LENGTH = 16;

    public static Config load(Path file) throws IOException {
        if (!Files.exists(file)) {
            throw new IllegalStateException("Khong tim thay " + file.toAbsolutePath()
                    + " (copy tu application.example.properties roi dien thong tin that)");
        }
        Properties p = new Properties();
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            p.load(in);
        }
        return from(p);
    }

    static Config from(Properties p) {
        List<String> keys = keys(p, "api.keys");
        List<String> readKeys = keys(p, "api.readKeys"); // de trong = tat API doc
        if (keys.isEmpty()) {
            throw new IllegalStateException("api.keys phai co it nhat 1 khoa dai tu " + MIN_KEY_LENGTH + " ky tu");
        }

        if (readKeys.stream().anyMatch(keys::contains)) {
            throw new IllegalStateException("api.readKeys phai khac api.keys (key nam trong game khong duoc doc du lieu)");
        }

        Config c = new Config(
                p.getProperty("server.bindAddress", "0.0.0.0").trim(),
                Integer.parseInt(p.getProperty("server.port", "8443").trim()),
                Integer.parseInt(p.getProperty("server.threads", "20").trim()),
                p.getProperty("tls.keystore", "").trim(),
                p.getProperty("tls.keystorePassword", ""),
                keys,
                readKeys,
                p.getProperty("mongo.uri", "").trim(),
                p.getProperty("mongo.database", "pve_logs").trim());

        if (c.mongoUri.isEmpty()) {
            throw new IllegalStateException("Thieu mongo.uri");
        }
        // HTTP thuong chi duoc phep khi nam sau reverse proxy tren cung may
        if (c.tlsKeystore.isEmpty() && !c.bindAddress.equals("127.0.0.1")) {
            throw new IllegalStateException("Thieu tls.keystore. Neu dung reverse proxy (Caddy/Nginx) "
                    + "lo phan HTTPS thi dat server.bindAddress=127.0.0.1");
        }
        return c;
    }

    private static List<String> keys(Properties p, String name) {
        List<String> keys = new ArrayList<>();
        for (String k : p.getProperty(name, "").split(",")) {
            if (k.trim().length() >= MIN_KEY_LENGTH) {
                keys.add(k.trim());
            }
        }
        return List.copyOf(keys);
    }
}
