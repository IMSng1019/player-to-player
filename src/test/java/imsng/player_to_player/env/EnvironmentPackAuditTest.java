package imsng.player_to_player.env;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import static org.junit.jupiter.api.Assertions.*;

class EnvironmentPackAuditTest {
    @TempDir Path root;

    @Test void incompatiblePhysicalSideAndHiddenModCannotProvideServerDataPacks() throws Exception {
        Files.createDirectories(root.resolve("mods"));
        mod(".old.jar", "hidden");
        try (var jar = new JarOutputStream(Files.newOutputStream(root.resolve("mods/server_client-ui.jar")))) {
            jar.putNextEntry(new JarEntry("fabric.mod.json"));
            jar.write("{\"id\":\"ui\",\"environment\":\"client\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jar.closeEntry();
        }
        assertEquals(Set.of("hidden", "ui"), EnvironmentPackAudit.missing(root, Set.of("hidden", "ui"),
                EnvironmentPathPolicy.create(List.of())));
    }

    @Test void warnsForEnabledPacksWithoutOverridingRoleOrDirectoryPolicy() throws Exception {
        Files.createDirectories(root.resolve("mods"));
        mod("server-a.jar", "example");
        mod("client-b.jar", "disabled");
        mod("server-server_client-c.jar", "shared");
        mod("hidden.jar", "hidden");
        var enabled = Set.of("example", "shared", "hidden", "vanilla", "file/external");
        var policy = EnvironmentPathPolicy.create(List.of("mods/hidden.jar"));
        var missing = EnvironmentPackAudit.missing(root, enabled, policy);
        assertEquals(Set.of("example", "hidden"), missing);
        assertTrue(Files.isRegularFile(root.resolve("mods/server-a.jar")));
        mod("server_client-d.jar", "example");
        assertEquals(Set.of("hidden"), EnvironmentPackAudit.missing(root, enabled, policy));
    }

    private void mod(String name, String id) throws Exception {
        try (var jar = new JarOutputStream(Files.newOutputStream(root.resolve("mods").resolve(name)))) {
            jar.putNextEntry(new JarEntry("fabric.mod.json"));
            jar.write(("{\"id\":\"" + id + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jar.closeEntry();
        }
    }
}
