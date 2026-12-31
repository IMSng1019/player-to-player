package imsng.player_to_player.runtime;

import imsng.player_to_player.env.EnvironmentManifest;
import imsng.player_to_player.util.Sha256;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WorkerStartupConfigsTest {
    private static final String C2ME = "config/c2me.toml";
    private static final String VMP = "config/vmp.properties";
    private static final String OPTIONS = "version = 3\n[ioSystem]\nasync = false\nreplaceImpl = \"default\"\n";
    private static final String REWRITTEN = "version = 3\n[ioSystem]\n# (Default: true)\nreplaceImpl = \"default\"\nasync = false\n";
    private static final String PROPERTIES = "#Configuration file for VMP\r\n#Wed Dec 30 02:53:25 CST 2026\r\nenabled=true\r\n";

    @TempDir Path root;

    @Test void packetFixerOnlyRestoresTheGeneratedDateBelowAnUnchangedHeader() throws Exception {
        var name = "config/packetfixer.properties";
        var original = "#Packet Fixer config file.\r\n#Default values (minecraft default): nbtMaxSize 2097152\r\n"
                + "#Max values are 2147483647 for packetSize\r\n#Thu Dec 31 17:22:44 CST 2026\r\nnbtMaxSize=209715200\r\n";
        var later = original.replace("17:22:44", "17:24:11");
        check(name, original, later, true);
        check(name, original, later.replace("209715200", "2097152"), false);
        check(name, original, later.replace("#Default", "#Changed"), false);
        check(name, original, later.replace("#Thu", "#user"), false);
        check("config/custom.properties", original, later, false);
        check(name, original.replace("#Max", "enabled=false\\"), later.replace("#Max", "enabled=false\\"), false);
    }

    @Test void automaticChangesAreRevertedToExactInstalledBytesBeforeReverification() throws Exception {
        check(C2ME, OPTIONS, REWRITTEN, true);
        check(VMP, PROPERTIES, PROPERTIES.replace("02:53:25", "03:07:40"), true);
    }

    @Test void realChangesOrAmbiguousFormatsRemainUntouched() throws Exception {
        for (String changed : List.of(REWRITTEN.replace("async = false", "async = true"),
                REWRITTEN.replace("false", "\"false\""), REWRITTEN + "async = false\n",
                REWRITTEN + "[ioSystem]\n", REWRITTEN.replace("async", "[other]\nasync"),
                REWRITTEN.replace("\"default\"", "\"\"\"default\"\"\""), REWRITTEN.replace("3", "4"),
                REWRITTEN + "newOption = true\n", REWRITTEN.replace("async = false", ""))) {
            check(C2ME, OPTIONS, changed, false);
        }
        check(VMP, PROPERTIES, PROPERTIES.replace("true", "false"), false);
        check(VMP, PROPERTIES, PROPERTIES.replace("#Wed", "#manual"), false);
        check(C2ME, OPTIONS, REWRITTEN + "# 由管理员保留的说明\n", false);
        check("config/other.toml", OPTIONS, REWRITTEN, false);
    }

    @Test void staleSourceOrUnknownEncodingCannotReplaceLocalBytes() throws Exception {
        var source = Files.createDirectories(root.resolve("source/config")).getParent();
        var runtime = Files.createDirectories(root.resolve("worker/config")).getParent();
        var manifest = manifest(C2ME, OPTIONS);
        Files.writeString(source.resolve(C2ME), "# stale\n" + OPTIONS);
        Files.writeString(runtime.resolve(C2ME), REWRITTEN);
        WorkerStartupConfigs.restoreFormatting(source, runtime, manifest);
        assertEquals(REWRITTEN, Files.readString(runtime.resolve(C2ME)));
        Files.writeString(source.resolve(C2ME), OPTIONS);
        byte[] malformed = (REWRITTEN + "# ?").getBytes(StandardCharsets.UTF_8);
        malformed[malformed.length - 1] = (byte) 0xff;
        Files.write(runtime.resolve(C2ME), malformed);
        WorkerStartupConfigs.restoreFormatting(source, runtime, manifest);
        assertArrayEquals(malformed, Files.readAllBytes(runtime.resolve(C2ME)));
    }

    @Test void excessiveTableNestingIsNotARecognizedGeneratedFile() throws Exception {
        String nested = "version = 3\n[" + "a.".repeat(6000) + "b]\nvalue = true\n";
        check(C2ME, nested, nested + "# different\n", false);
    }

    private void check(String path, String original, String changed, boolean restore) throws Exception {
        var source = Files.createDirectories(root.resolve("source/config")).getParent();
        var runtime = Files.createDirectories(root.resolve("worker/config")).getParent();
        Files.writeString(source.resolve(path), original);
        Files.writeString(runtime.resolve(path), changed);
        var manifest = manifest(path, original);
        WorkerStartupConfigs.restoreFormatting(source, runtime, manifest);
        assertEquals(original, Files.readString(source.resolve(path)));
        assertEquals(restore ? original : changed, Files.readString(runtime.resolve(path)));
        if (restore) WorkerEnvironmentProof.verifyRuntime(runtime, "world", manifest);
        else assertThrows(java.io.IOException.class, () -> WorkerEnvironmentProof.verifyRuntime(runtime, "world", manifest));
    }

    private static EnvironmentManifest manifest(String path, String original) {
        byte[] bytes = original.getBytes(StandardCharsets.UTF_8);
        return new EnvironmentManifest(Map.of(path, new EnvironmentManifest.Entry(Sha256.hex(bytes), bytes.length)));
    }
}
