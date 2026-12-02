import java.io.ByteArrayInputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.UUID;
import a509.sai42.integration.storage.*;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** 배포된 구현으로 실제 AWS를 점검한다. 이번에 생성한 정확한 키만 사용한다. */
class S3Smoke {
    public static void main(String[] args) throws Exception {
        byte[] bytes = "A509 Java S3 connection check".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var pending = new ArrayList<StorageArea>();
        String key = "deployment067/" + UUID.randomUUID() + ".txt";
        int checks = 0;
        try (var client = S3Client.builder().region(Region.AP_NORTHEAST_2).build();
             var presigner = S3Presigner.builder().region(Region.AP_NORTHEAST_2).build()) {
            var storage = new S3FileStorage(client, presigner,
                new S3StorageProperties(System.getenv("S3_BUCKET"), "ap-northeast-2", null), Duration.ofMinutes(10));
            try {
                for (var area : StorageArea.values()) {
                    if (storage.exists(area, key)) throw new IllegalStateException("Unexpected test key collision");
                    checks++;
                    pending.add(area);
                    var stored = storage.store(area, key, new ByteArrayInputStream(bytes), "text/plain");
                    if (stored.size() != bytes.length || !storage.exists(area, key)) throw new IllegalStateException("Store verification failed");
                    checks++;
                    try (var in = storage.open(area, key)) {
                        if (!Arrays.equals(in.readAllBytes(), bytes)) throw new IllegalStateException("Read mismatch");
                    }
                    checks++;
                    boolean conflict = false;
                    try { storage.store(area, key, new ByteArrayInputStream(new byte[]{0}), "text/plain"); }
                    catch (StorageException expected) { conflict = true; }
                    if (!conflict) throw new IllegalStateException("Overwrite was allowed");
                    try (var in = storage.open(area, key)) {
                        if (!Arrays.equals(in.readAllBytes(), bytes)) throw new IllegalStateException("Original content was replaced");
                    }
                    checks++;
                    if (area.signedUrlAllowed()) {
                        var uri = storage.createSignedReadUrl(area, key, Duration.ofSeconds(60));
                        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                        if (response.statusCode() != 200 || !Arrays.equals(response.body(), bytes)) throw new IllegalStateException("Signed read failed");
                    } else {
                        boolean denied = false;
                        try { storage.createSignedReadUrl(area, key, Duration.ofSeconds(60)); }
                        catch (IllegalArgumentException expected) { denied = true; }
                        if (!denied) throw new IllegalStateException("Affiliation signed URL was allowed");
                    }
                    checks++;
                    if (!storage.delete(area, key) || storage.exists(area, key) || storage.delete(area, key)) throw new IllegalStateException("Delete verification failed");
                    pending.remove(area);
                    checks++;
                }
            } finally {
                for (var area : pending) storage.delete(area, key);
            }
        }
        System.out.println("JAVA_S3_SMOKE_SUCCESS checks=" + checks + " test_objects_remaining=0");
    }
}
