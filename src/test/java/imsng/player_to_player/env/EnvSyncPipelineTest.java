package imsng.player_to_player.env;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.Sha256;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** 用可控制回包顺序的连接验证真实同步流程，包含 SHA-256 和目录事务。 */
class EnvSyncPipelineTest {
    @TempDir Path temp;

    @Test
    void bundlesAreReadOnlyForMatchingDeclaredLibrariesAndVersions() throws Exception {
        String server = ".fabric/server/1.20.4-server.jar";
        String lib = "libraries/org/test/lib.jar";
        String version = "versions/1.20.4/server.jar";
        String damaged = "libraries/org/test/other.jar";
        String mod = "mods/example.jar";
        var jar = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(jar)) {
            put(zip, "META-INF/libraries.list", Sha256.hex("lib") + "\tlib\torg/test/lib.jar\n"
                    + Sha256.hex("good") + "\tother\torg/test/other.jar\n");
            put(zip, "META-INF/versions.list", Sha256.hex("version") + "\t1.20.4\t1.20.4/server.jar\n");
            put(zip, "META-INF/" + lib, "lib");
            put(zip, "META-INF/" + version, "version");
            put(zip, "META-INF/" + damaged, "evil");
            put(zip, "META-INF/" + mod, "mod");
            put(zip, "META-INF/libraries/../../escape.jar", "unlisted");
        }
        Source source = new Source(Map.of(server, jar.toByteArray(), lib, bytes("lib"), version, bytes("version"),
                damaged, bytes("good"), mod, bytes("mod")));
        new EnvSyncClient(source, new GlobalConfig()).syncWorld(temp, "v1", false, () -> true)
                .get(5, TimeUnit.SECONDS);
        assertEquals(List.of(server, damaged, mod), source.requests);
        for (var file : source.files.entrySet()) {
            assertArrayEquals(file.getValue(), Files.readAllBytes(temp.resolve("primary/environment").resolve(file.getKey())));
        }
        assertFalse(Files.exists(temp.resolve("primary/escape.jar")));
    }

    @Test
    void overlapsDifferentSmallFilesAndDeduplicatesInFlightContent() throws Exception {
        Map<String, byte[]> files = new HashMap<>();
        for (int i = 0; i < 27; i++) files.put("config/" + i, bytes("small-" + i));
        files.put("config/copy", files.get("config/1"));
        Source source = new Source(files);
        source.reverseGroups = true;
        new EnvSyncClient(source, new GlobalConfig()).syncTo(temp.resolve("out"), null).get(5, TimeUnit.SECONDS);
        assertTrue(source.peak >= 3 && source.peak <= 8);
        assertEquals(27, source.requests.size());
        for (var file : files.entrySet()) {
            assertArrayEquals(file.getValue(), Files.readAllBytes(temp.resolve("out").resolve(file.getKey())));
        }
    }

    @Test
    void infersRemoteStrideAndWritesOutOfOrderBlocksInOrder() throws Exception {
        byte[] jar = new byte[18 * Source.CHUNK + 71];
        new java.util.Random(17).nextBytes(jar);
        Source source = new Source(Map.of("mods/demo.jar", jar));
        source.reverseGroups = true;
        new EnvSyncClient(source, new GlobalConfig()).syncTo(temp.resolve("out"), null).get(5, TimeUnit.SECONDS);
        assertTrue(source.peak >= 3 && source.peak <= 8);
        assertEquals(19, source.requests.size());
        assertArrayEquals(jar, Files.readAllBytes(temp.resolve("out/mods/demo.jar")));
    }

    @Test
    void prefetchRespectsMemoryAndSlowFirstBlock() {
        // 延迟越高或单块越大，可提前排队的请求越少。首块耗时内含实际传输时间。
        assertEquals(8, EnvSyncClient.prefetchSlots(1024 * 1024, 0));
        assertEquals(2, EnvSyncClient.prefetchSlots(4 * 1024 * 1024, 10));
        assertEquals(1, EnvSyncClient.prefetchSlots(12 * 1024 * 1024, 10));
        assertEquals(3, EnvSyncClient.prefetchSlots(1024 * 1024, 2500));
        assertEquals(1, EnvSyncClient.prefetchSlots(1024 * 1024, 10000));
    }

    @Test
    void variableServerChunkLengthsFallBackToOrderedRetry() throws Exception {
        byte[] jar = new byte[5 * Source.CHUNK + 41];
        new java.util.Random(17).nextBytes(jar);
        Source source = new Source(Map.of("mods/changing.jar", jar));
        source.variable = true;
        new EnvSyncClient(source, new GlobalConfig()).syncTo(temp.resolve("out"), null).get(5, TimeUnit.SECONDS);
        assertEquals(2, source.starts);
        assertArrayEquals(jar, Files.readAllBytes(temp.resolve("out/mods/changing.jar")));
    }

    @Test
    void cancellationAbandonsRequestsAndKeepsPublishedFiles() throws Exception {
        var current = new AtomicBoolean(true);
        Source source = new Source(Map.of("a", bytes("value1"), "b", bytes("value2"), "c", bytes("value3")));
        source.cancel = current;
        Path old = temp.resolve("primary/environment/keep");
        Files.createDirectories(old.getParent());
        Files.writeString(old, "old");
        var sync = new EnvSyncClient(source, new GlobalConfig()).syncWorld(temp, "v1", false, current::get);
        assertThrows(java.util.concurrent.ExecutionException.class, () -> sync.get(3, TimeUnit.SECONDS));
        assertEquals(List.of("a", "b"), source.requests);
        assertTrue(source.waiting.stream().allMatch(CompletableFuture::isCancelled));
        assertEquals("old", Files.readString(old));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void put(ZipOutputStream zip, String path, String value) throws IOException {
        zip.putNextEntry(new ZipEntry(path));
        zip.write(bytes(value));
        zip.closeEntry();
    }

    private static final class Source implements ControlConnection {
        static final int CHUNK = 64 * 1024;
        final Map<String, byte[]> files;
        final List<String> requests = new ArrayList<>();
        final List<CompletableFuture<ControlMessage>> waiting = new ArrayList<>();
        final List<ControlMessage> responses = new ArrayList<>();
        boolean reverseGroups;
        boolean variable;
        int starts;
        AtomicBoolean cancel;
        int peak;

        Source(Map<String, byte[]> files) { this.files = files; }

        @Override public CompletableFuture<ControlMessage> request(ControlMessage request) {
            JsonObject json = new JsonObject();
            json.addProperty("snapshotId", "v1");
            if (request.type() == MessageType.ENV_MANIFEST_REQUEST) {
                var entries = new HashMap<String, EnvironmentManifest.Entry>();
                files.forEach((name, data) -> entries.put(name, new EnvironmentManifest.Entry(Sha256.hex(data), data.length)));
                EnvironmentManifest manifest = new EnvironmentManifest(entries);
                json.addProperty("filteredHash", manifest.globalHash());
                json.add("manifest", manifest.toJson());
                return CompletableFuture.completedFuture(ControlMessage.of(MessageType.ENV_MANIFEST, json));
            }
            assertEquals("v1", request.json().get("snapshotId").getAsString());
            String path = request.json().get("path").getAsString();
            int offset = request.json().get("offset").getAsInt();
            byte[] data = files.get(path);
            if (offset == 0) starts++;
            int length = variable && offset == CHUNK ? CHUNK / 2 : CHUNK;
            int end = Math.min(offset + length, data.length);
            requests.add(path);
            json.addProperty("path", path);
            json.addProperty("offset", offset);
            json.addProperty("total", data.length);
            json.addProperty("last", end == data.length);
            ControlMessage reply = ControlMessage.of(MessageType.ENV_FILE_DATA, json, Arrays.copyOfRange(data, offset, end));
            if (cancel == null && (!reverseGroups || offset == 0 && end < data.length))
                return CompletableFuture.completedFuture(reply);
            var future = new CompletableFuture<ControlMessage>();
            waiting.add(future);
            responses.add(reply);
            peak = Math.max(peak, waiting.size());
            if (cancel != null && waiting.size() == 2) cancel.set(false);
            if (waiting.size() == 3) {
                for (int i = 2; i >= 0; i--) waiting.get(i).complete(responses.get(i));
                waiting.clear();
                responses.clear();
            }
            return future;
        }
        @Override public void send(ControlMessage message) { }
        @Override public SocketAddress remoteAddress() { return null; }
        @Override public UUID peerId() { return null; }
        @Override public void setPeerId(UUID peerId) { }
        @Override public boolean isOpen() { return true; }
        @Override public void close() { }
    }
}
