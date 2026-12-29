package imsng.player_to_player.env;

import imsng.player_to_player.env.EnvironmentManifest.Entry;
import imsng.player_to_player.util.Sha256;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;

class WorldSavedDataTest {
    @TempDir Path save;
    private static final String WORLD = "saves/custom";
    private static final String FILE = WORLD + "/data/mod.dat";

    @Test void worldIdentityCreatedAfterPreflightWinsOnPromotionWithoutAnyUploadRights() throws Exception {
        var key = WORLD + "/xaeromap.txt";
        // 预检时中心还没有文件，第一次物理登录后才产生 ID。旧计算目录可能已经另选了编号。
        WorldSavedData.recordInitial(save);
        write(save.resolve("xaeromap.txt"), "id:-101");
        var source = Map.of(key, "id:202");
        WorldSavedData.refresh(save, WORLD, manifest(source), () -> true, prepare(source),
                List.of(), List.of(WORLD), false);
        assertEquals("id:202", read("xaeromap.txt"));
        assertEquals("id:-101", read(WorldSavedData.CONFLICTS + "/" + Sha256.hex("id:-101") + "/xaeromap.txt"));
        assertFalse(WorldSavedData.isManaged(key, WORLD), "主端不得通过整个世界的白名单修改身份");
        assertFalse(WorldSavedData.startupFiles(save, WORLD).containsKey(key));
        WorldSavedData.refresh(save, WORLD, manifest(source), () -> true,
                (folder, files) -> fail("相同的身份不必重复下载"));
        update(Map.of());
        assertEquals("id:202", read("xaeromap.txt"), "未发布本项的快照不能作为删除本机身份的依据");
    }

    @Test void explicitReadOnlyWorldMarkersUseExactRootFilesAndDoNotAdoptOtherTextOrCode() throws Exception {
        String id = WORLD + "/other.id", text = WORLD + "/realm.txt";
        var files = Map.of(id, "123", text, "abc", WORLD + "/notes.txt", "private",
                WORLD + "/world.jar", "code", WORLD + "/hook.js", "code", WORLD + "/.hidden.txt", "hidden",
                WORLD + "/playerdata/user.txt", "player");
        WorldSavedData.refresh(save, WORLD, manifest(files), () -> true, prepare(files),
                List.of(WORLD, text, id, WORLD + "/world.jar", WORLD + "/hook.js",
                        WORLD + "/.hidden.txt", WORLD + "/playerdata/user.txt"), List.of(), false);
        assertEquals("123", read("other.id"));
        assertEquals("abc", read("realm.txt"));
        for (var extra : List.of("notes.txt", "world.jar", "hook.js", ".hidden.txt", "playerdata/user.txt"))
            assertFalse(Files.exists(save.resolve(extra)), extra);
        assertTrue(WorldSavedData.startupFiles(save, WORLD).isEmpty());
    }

    @Test void damagedMarkerDownloadCannotChangeTheInstalledWorldId() throws Exception {
        write(save.resolve("xaeromap.txt"), "id:old");
        assertThrows(IOException.class, () -> WorldSavedData.refresh(save, WORLD,
                manifest(Map.of(WORLD + "/xaeromap.txt", "id:new")), () -> true,
                (folder, changes) -> write(folder.resolve(WORLD + "/xaeromap.txt"), "wrong")));
        assertEquals("id:old", read("xaeromap.txt"));
    }

    @Test void managedWorldDocumentsUseSegmentBoundariesAndKeepDimensionIdentity() throws Exception {
        var files = new TreeMap<String, String>();
        for (String path : List.of("data.dat", "data/quests.json", "data/map_widgets.dat",
                "data/example/scoreboard.dat", "data/example/map_42.dat", "data/command_storage_meta.json",
                "DIM1/data/state.dat", "DIM-1/data/state.dat", "dimensions/example/sky/island/data/state.dat")) {
            files.put(WORLD + "/" + path, path);
            assertTrue(WorldSavedData.isManaged(WORLD + "/" + path, WORLD), path);
        }
        update(files);
        for (String value : files.values()) assertEquals(value, read(value));
        WorldSavedData.recordInitial(save);
        assertEquals(manifest(files).files(), WorldSavedData.startupFiles(save, WORLD));
        update(Map.of());
        for (String value : files.values()) assertFalse(Files.exists(save.resolve(value)));
        for (String path : List.of("level.dat", "level77.dat", "data/map_12.dat", "data/map_-1.dat",
                "data/command_storage_demo.dat", "DIM1/data/chunks.dat", "DIM1/data/raids_end.dat",
                "DIM-1/region/a.mca", "dimensions/foo/bar/poi/data/record.dat", "dimensions/x/data/mod.dat",
                "dimensions/foo/bar/data/../../evil.dat", "DIM1/data/side.db", "DIM1/data/secret.key",
                "DIM1/data/.priv.dat", "data/data.dat.tmp", "dimensions/foo/bar/data/logic.js")) {
            assertFalse(WorldSavedData.isManaged(WORLD + "/" + path, WORLD), path);
        }
    }

    @Test void readOnlySubtreesQuarantineUnindexedStraysWithoutTouchingWritableOrVanillaFiles() throws Exception {
        for (String path : List.of("data/local.dat", "DIM-1/data/new.dat", "data/chunks.dat",
                "data/writable/keep.dat", "other/pending.json", "dimensions/demo/moon/region/keep.mca"))
            write(save.resolve(path), "local");
        WorldSavedData.refresh(save, WORLD, manifest(Map.of()), () -> true, prepare(Map.of()),
                List.of(WORLD + "/data", WORLD + "/DIM-1/data"), List.of(WORLD + "/data/writable"));
        for (String path : List.of("data/local.dat", "DIM-1/data/new.dat")) {
            assertFalse(Files.exists(save.resolve(path)), path);
            assertEquals("local", read(WorldSavedData.CONFLICTS + "/" + Sha256.hex("local") + "/" + path));
        }
        for (String path : List.of("data/chunks.dat", "data/writable/keep.dat", "other/pending.json",
                "dimensions/demo/moon/region/keep.mca")) assertEquals("local", read(path));
    }

    @Test void explicitlyReadOnlySavedDataCannotCarryAnUnuploadedLocalChangeIntoPromotion() throws Exception {
        write(save.resolve("data/mod.dat"), "authority");
        write(save.resolve("data/other.dat"), "baseline");
        WorldSavedData.recordInitial(save);
        write(save.resolve("data/mod.dat"), "stray");
        write(save.resolve("data/other.dat"), "player");
        var files = Map.of(FILE,"authority",WORLD+"/data/other.dat","baseline");
        WorldSavedData.refresh(save,WORLD,manifest(files),()->true,prepare(files),
                java.util.List.of(WORLD+"/data"),java.util.List.of(WORLD+"/data/other.dat"));
        assertEquals("authority",read("data/mod.dat"));
        assertEquals("player",read("data/other.dat"));
        assertEquals("stray",read(WorldSavedData.CONFLICTS+"/"+Sha256.hex("stray")+"/data/mod.dat"));
    }

    @Test void reusingWorldTracksCustomFoldersButNeverTouchesPlayerOrDimensionFiles() throws Exception {
        String name = "ExampleMod/子目录/progress.json";
        write(save.resolve(name), "v1");
        write(save.resolve("ExampleMod/deleted.nbt"), "old");
        write(save.resolve("mod.conf"), "before");
        WorldSavedData.recordInitial(save);
        update(Map.of(WORLD + "/" + name, "v2", WORLD + "/ExampleMod/new.bin", "created", WORLD + "/mod.conf", "after"));
        assertEquals("after", read("mod.conf"));
        assertEquals("v2", read(name));
        assertEquals("created", read("ExampleMod/new.bin"));
        assertFalse(Files.exists(save.resolve("ExampleMod/deleted.nbt")));
        write(save.resolve(name), "local");
        update(Map.of(WORLD + "/" + name, "v3"));
        assertEquals("v3", read(name));
        assertEquals("local", read(WorldSavedData.CONFLICTS + "/" + Sha256.hex("local") + "/" + name));
        for (String path : List.of("level.dat", "entities/r.mca", "region/r.mca", "datapacks/test/data.json",
                "serverconfig/test.json", "playerdata/player.dat", "advancements/user.json", "stats/user.json",
                "dimensions/mod/moon/data/chunks.dat", "DIM1/data/raids_end.dat", "ExampleMod/test.db", "mod/hook.js")) {
            assertFalse(WorldSavedData.isManaged(WORLD + "/" + path, WORLD), path);
        }
    }

    @Test void newLocalFileWithNoCenterCopySurvivesRepeatedPromotion() throws Exception {
        // 未明确授权 data/ 上传时，模组只在本机新建的文件不会有中心记录。
        // 即使其他受管文件反复更新，也不能移动或丢弃本机独有的数据。
        update(Map.of(FILE, "first"));
        write(save.resolve("data/extension/local.dat"), "local");
        update(Map.of(FILE, "second"));
        update(Map.of());
        update(Map.of());
        assertEquals("local", read("data/extension/local.dat"));
        assertFalse(Files.exists(save.resolve(WorldSavedData.CONFLICTS)));
        assertTrue(WorldSavedData.startupFiles(save, WORLD).isEmpty());
    }

    @Test void updatesAndDeletesKnownFilesWithoutReplacingVanillaOrUnknownState() throws Exception {
        write(save.resolve("data/mod.dat"), "old");
        write(save.resolve("data/mod/removed.dat"), "gone");
        write(save.resolve("data/chunks.dat"), "vanilla");
        WorldSavedData.recordInitial(save);
        write(save.resolve("data/private.dat"), "local-only");
        update(Map.of(FILE, "new", WORLD + "/data/chunks.dat", "remote", "config/other.json", "not-installed"));
        assertEquals("new", read("data/mod.dat"));
        assertFalse(Files.exists(save.resolve("data/mod/removed.dat")));
        assertEquals("vanilla", read("data/chunks.dat"));
        assertEquals("local-only", read("data/private.dat"));
        assertEquals(Map.of(FILE, entry("new")), WorldSavedData.startupFiles(save, WORLD));
        assertFalse(Files.exists(save.resolve(WorldSavedData.CONFLICTS)));
    }

    @Test void unconfirmedChangesSurviveRestartAndDivergenceHasARecoverableCopy() throws Exception {
        update(Map.of(FILE, "base"));
        write(save.resolve("data/mod.dat"), "pending");
        update(Map.of(FILE, "base"));
        assertEquals("pending", read("data/mod.dat"));
        assertEquals(entry("base"), WorldSavedData.startupFiles(save, WORLD).get(FILE));
        update(Map.of(FILE, "other-group"));
        assertEquals("other-group", read("data/mod.dat"));
        assertEquals("pending", preserved("pending"));
        write(save.resolve("data/mod.dat"), "edited");
        update(Map.of());
        assertFalse(Files.exists(save.resolve("data/mod.dat")));
        assertEquals("edited", preserved("edited"));
        assertTrue(WorldSavedData.startupFiles(save, WORLD).isEmpty());
    }

    @Test void legacySaveWithoutIndexPreservesLocalCopyAndRepairsMissingCache() throws Exception {
        write(save.resolve("data/mod.dat"), "legacy");
        update(Map.of(FILE, "authority"));
        assertEquals("legacy", preserved("legacy"));
        assertEquals("authority", read("data/mod.dat"));
        Files.delete(save.resolve("data/mod.dat"));
        update(Map.of(FILE, "authority"));
        assertEquals("authority", read("data/mod.dat"));
    }

    @Test void acknowledgesOnlyConfirmedBytesEvenIfAnotherSaveRacedTheReply() throws Exception {
        update(Map.of(FILE, "base"));
        write(save.resolve("data/mod.dat"), "second");
        WorldSavedData.acknowledge(save, WORLD, FILE, entry("first"));
        update(Map.of(FILE, "first"));
        assertEquals("second", read("data/mod.dat"));
        assertEquals(entry("first"), WorldSavedData.startupFiles(save, WORLD).get(FILE));
        WorldSavedData.acknowledge(save, WORLD, FILE, null);
        assertTrue(WorldSavedData.startupFiles(save, WORLD).isEmpty());
    }

    @Test void partialDownloadAndCorruptIndexCannotDeleteData() throws Exception {
        update(Map.of(FILE, "base"));
        assertThrows(IOException.class, () -> WorldSavedData.refresh(save, WORLD,
                manifest(Map.of(WORLD + "/data/new.dat", "value")), () -> true, (staging, changed) -> { }));
        assertEquals("base", read("data/mod.dat"));
        write(save.resolve(WorldSavedData.INDEX), "{");
        assertThrows(IOException.class, () -> update(Map.of()));
        assertEquals("base", read("data/mod.dat"));
    }

    @Test void cancelledPartialInstallCanReturnToOriginalVersion() throws Exception {
        String other = WORLD + "/data/next.dat";
        Map<String, String> before = Map.of(FILE, "old", other, "old");
        update(before);
        var after = Map.of(FILE, "new", other, "new");
        // 第一个文件发布之后取消，模拟整个子服启动中断，随后中心回滚。
        assertThrows(CancellationException.class, () -> WorldSavedData.refresh(save, WORLD,
                manifest(after), () -> {
                    try { return read("data/mod.dat").equals("old"); }
                    catch (IOException e) { throw new AssertionError(e); }
                }, prepare(after)));
        assertEquals("new", read("data/mod.dat"));
        assertThrows(IOException.class, () -> WorldSavedData.startupFiles(save, WORLD));
        update(before);
        assertEquals("old", read("data/mod.dat"));
        assertEquals("old", read("data/next.dat"));
        assertEquals(manifest(before).files(), WorldSavedData.startupFiles(save, WORLD));
    }

    @Test void uploadClassDoesNotIncludeVanillaOrLocalBookkeeping() {
        assertTrue(WorldSavedData.isManaged(FILE, WORLD));
        assertTrue(WorldSavedData.isManaged(WORLD + "/data/mod/nested.dat", WORLD));
        for (String name : List.of("chunks.dat", "raids.dat", "raids_end.dat", "scoreboard.dat", "random_sequences.dat",
                "command_storage_test.dat", "idcounts.dat", "MAP_42.DAT", "../mod.dat", "sub//mod.dat",
                "mod.dat.tmp", "mod.jar", "config.js")) {
            assertFalse(WorldSavedData.isManaged(WORLD + "/data/" + name, WORLD), name);
        }
        assertFalse(WorldSavedData.isManaged("world/data/mod.dat", WORLD));
        var policy = EnvironmentPathPolicy.create(EnvironmentPathPolicy.worldMetadataExclusions(WORLD));
        assertFalse(policy.includes(WORLD + "/" + WorldSavedData.INDEX));
        assertFalse(policy.includes(WORLD + "/" + WorldSavedData.CONFLICTS + "/old.dat"));
        assertTrue(policy.includes(FILE));
    }

    private void update(Map<String, String> files) throws IOException {
        WorldSavedData.refresh(save, WORLD, manifest(files), () -> true, prepare(files));
    }

    private static WorldSavedData.Download prepare(Map<String, String> files) {
        return (staging, changes) -> {
            for (String path : changes.files().keySet()) write(staging.resolve(path), files.get(path));
        };
    }

    private static EnvironmentManifest manifest(Map<String, String> files) {
        Map<String, Entry> entries = new TreeMap<>();
        files.forEach((path, value) -> entries.put(path, entry(value)));
        return new EnvironmentManifest(entries);
    }

    private static Entry entry(String value) {
        return new Entry(Sha256.hex(value), value.getBytes(StandardCharsets.UTF_8).length);
    }

    private String read(String relative) throws IOException { return Files.readString(save.resolve(relative)); }

    private String preserved(String value) throws IOException {
        return read(WorldSavedData.CONFLICTS + "/" + Sha256.hex(value) + "/data/mod.dat");
    }

    private static void write(Path path, String value) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, value);
    }
}
