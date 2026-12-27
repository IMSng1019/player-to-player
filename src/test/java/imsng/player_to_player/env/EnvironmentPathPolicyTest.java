package imsng.player_to_player.env;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EnvironmentPathPolicyTest {
    @Test void dimensionSavedDataIsVisibleWithoutPublishingTheRestOfTheDimension() throws Exception {
        var excluded = new java.util.ArrayList<>(EnvironmentPathPolicy.worldMetadataExclusions("saves/abc"));
        excluded.add("saves/abc/DIM-1/data/private.dat");
        var policy = EnvironmentPathPolicy.create(excluded);
        for (var key : java.util.List.of("DIM-1/data/mod.dat", "DIM1/data/quests.dat",
                "dimensions/test/moon/orbit/data/mod.dat")) {
            assertTrue(policy.includes("saves/abc/" + key), key);
        }
        for (var key : java.util.List.of("DIM-1/data/private.dat", "DIM-1/region/r.0.0.mca", "DIM1/level.dat",
                "DIM1/data/chunks.dat", "dimensions/test/moon/entities/e.mca", "dimensions/test/moon/secret",
                "dimensions/test/moon/region/data/extra.dat", "dimensions/test/moon/data/backup.sqlite"))
            assertFalse(policy.includes("saves/abc/" + key), key);
    }
    @Test void customUniverseRegionAndDeploymentArtifactsNeverBecomeOrdinaryEnvironmentFiles() {
        var policy = EnvironmentPathPolicy.create(EnvironmentPathPolicy.worldMetadataExclusions("maps/alternate"));
        assertTrue(policy.includes("maps/alternate/DIM1/data/data.dat"));
        for (String key : java.util.List.of("maps/alternate/region/file.mca", "maps/alternate/DIM1/data/raids_end.dat",
                "maps/alternate/poi/poi.mca", "start.bat", "launch.ps1", "server.sh", "user_jvm_args.txt",
                "backup-2026.zip","world-backup.7z")) assertFalse(policy.includes(key), key);
        assertTrue(policy.includes("scripts/file.sh"));
        assertTrue(policy.includes("maps/alternate/datapacks/backup.zip"));
        assertTrue(policy.includes("maps/alternate/serverconfig/pack.json"));
    }

    @Test void keepsPrivateMaterialAndDatabaseFamiliesOutsideTheEnvironment() {
        var policy = EnvironmentPathPolicy.create(List.of());
        for (String path : List.of(".env", ".git/config", "backups/archive.zip", "crash-reports/log.txt",
                "Example/private.key", "Example/.env.local", "config/db/passwords.json", "Example/data.sqlite3",
                "Example/data.sqlite-wal", "Example/data.db-shm", "Example/data.db-journal", "Example/data.db",
                "mod/web/maps/overworld/tile.gz", "mapping/web/maps", "plugin/server_log/a.txt",
                "world/level123456789.dat", "world/00000000-0000-0000-0000-000000000000.dat_old",
                "hs_err_pid1234.log", "hs_err_pid4321.mdmp", "qr-0.png", "Example/credentials.json", "Example/backup.zip.bak", "world/Example/storage.mv.db")) {
            assertFalse(policy.includes(path), path);
        }
        for (String path : List.of("ExampleMod/level123.dat", "ExampleMod/进度.json", "custom/nested/settings.toml",
                "kubejs/server_scripts/load.js", "world/datapacks/logs/pack.mcmeta"))
            assertTrue(policy.includes(path), path);
    }

    @Test
    void personalClientOptionsNeverBelongToTheSharedEnvironment() {
        EnvironmentPathPolicy policy = EnvironmentPathPolicy.create(List.of());

        assertFalse(policy.includes("options.txt"));
        assertFalse(policy.includes("./OPTIONSOF.TXT"));
        assertFalse(policy.includes("optionsshaders.txt"));
        // 同名模组配置不属于根目录的个人选项，仍须服从服务端环境。
        assertTrue(policy.includes("config/options.txt"));
        assertTrue(policy.includes("config/rules.json"));
    }

    @Test
    void excludesRegenerableFabricCachesButKeepsServerRuntimeDependencies() {
        EnvironmentPathPolicy policy = EnvironmentPathPolicy.create(List.of());
        assertFalse(policy.includes(".fabric/processedMods/nested.jar"));
        assertFalse(policy.includes(".fabric/remappedJars/minecraft/server-intermediary.jar"));
        assertFalse(policy.includes(".fabric/tmp/remap.jar"));
        assertTrue(policy.includes(".fabric/server/fabric-server-launch.jar"));
    }

    @Test
    void includesStableEnvironmentButExcludesWorldMetadata() {
        EnvironmentPathPolicy policy = EnvironmentPathPolicy.create(List.of());

        assertTrue(policy.includes("mods/example.jar"));
        assertFalse(policy.includes("world/level.dat"));
        assertFalse(policy.includes("WORLD/LEVEL.DAT_OLD"));
        assertFalse(policy.includes("world/.p2p-cache-identity"));
        assertTrue(policy.includes("config/level.dat"));
    }

    @Test
    void excludesBuiltInRuntimeAndPrivatePaths() {
        EnvironmentPathPolicy policy = EnvironmentPathPolicy.create(List.of());

        assertFalse(policy.includes("logs/latest.log"));
        assertFalse(policy.includes("player-to-player/config.json"));
        assertFalse(policy.includes("world/region/r.0.0.mca"));
        assertFalse(policy.includes("world/session.lock"));
        assertFalse(EnvironmentPathPolicy.create(List.of("saves/actual-world/session.lock"))
                .includes("saves/actual-world/session.lock"));
        assertFalse(policy.includes("world/level.dat.p2pdl.tmp"));
        // 玩家数据/预同步使用的是 .p2p-tmp，不能只排除以 .tmp 结尾的文件。
        assertFalse(policy.includes("world/playerdata/player.dat.p2p-tmp"));
        assertFalse(policy.includes("WORLD/PLAYERDATA/PLAYER.DAT.P2P-TMP"));
    }

    @Test
    void configuredExclusionsAreNormalizedAndCaseInsensitive() {
        EnvironmentPathPolicy policy = EnvironmentPathPolicy.create(
                List.of("Custom\\Secrets", "./Cache/"));

        assertFalse(policy.includes("custom/secrets/token.txt"));
        assertFalse(policy.includes("CACHE/data.bin"));
        assertTrue(policy.includes("custom/public/readme.txt"));
    }
}
