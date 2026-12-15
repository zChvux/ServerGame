package com.pvelogserver;

import java.nio.file.Path;

public class Main {
    public static void main(String[] args) throws Exception {
        Config config = Config.load(Path.of("application.properties"));
        LogStore store = new LogStore(config.mongoUri(), config.mongoDatabase());
        store.init(); // loi ket noi MongoDB -> dung luon, systemd se khoi dong lai
        LogApiServer server = new LogApiServer(config, store);
        server.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            store.close();
        }));
    }
}
