import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;

/** Gui 1 tran gia: Start, 2 goi Action (30 + 15 frame), End.  java SendTestMatch.java <url> <api_key> */
public class SendTestMatch {
    static HttpClient HTTP;

    /** Co server.crt trong thu muc dang chay thi chi tin dung chung chi do (chung chi tu ky). */
    static HttpClient client() throws Exception {
        Path cert = Path.of("server.crt");
        if (!Files.exists(cert)) {
            return HttpClient.newHttpClient();
        }
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        try (InputStream in = Files.newInputStream(cert)) {
            trust.setCertificateEntry("server", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, tmf.getTrustManagers(), null);
        System.out.println("Dung chung chi " + cert.toAbsolutePath());
        return HttpClient.newBuilder().sslContext(ssl).build();
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.out.println("Cach dung: java SendTestMatch.java https://ten-mien:8443 <api_key>");
            return;
        }
        HTTP = client();
        String match = "test-" + System.currentTimeMillis();
        String stats = "{\"atk\":10,\"def\":5,\"speed\":3,\"jump\":2}";
        send(args, packet("Start", match, "{\"Player\":" + stats + ",\"Bot\":" + stats + "}"));
        send(args, packet("Action", match, frames(1, 30)));
        send(args, packet("Action", match, frames(31, 45)));
        send(args, packet("End", match, "{\"Player\":{\"score\":10},\"Bot\":{\"score\":5}}"));
        System.out.println("match_id = " + match);
    }

    static String packet(String type, String match, String data) {
        return "{\"TypeMsg\":\"" + type + "\",\"user_id\":\"1235\",\"match_id\":\"" + match
                + "\",\"Data\":" + data + "}";
    }

    static String frames(int from, int to) {
        String e = "{\"Action\":\"Bump\",\"Move\":\"None\"}";
        StringBuilder sb = new StringBuilder("[");
        for (int i = from; i <= to; i++) {
            if (i > from) sb.append(',');
            sb.append("{\"Frame\":").append(i).append(",\"Player\":").append(e).append(",\"Bot\":").append(e).append('}');
        }
        return sb.append(']').toString();
    }

    static void send(String[] args, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(args[0] + "/api/v1/logs"))
                .header("Content-Type", "application/json")
                .header("X-API-Key", args[1])
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        System.out.println(res.statusCode() + " " + res.body());
    }
}
