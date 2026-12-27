package imsng.player_to_player.env;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.config.P2PPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.*;
import java.util.Map;

import static imsng.player_to_player.env.ModPrefixResolver.Target.*;
import static org.junit.jupiter.api.Assertions.*;

class EnvironmentIdentityTest {
    @TempDir Path dir;
    static final String A = "a".repeat(64), B = "b".repeat(64);

    @Test void signedPageBindsRoleSnapshotAndAllPagesAndSurvivesServerRestart() throws Exception {
        var key = dir.resolve("identity.key");
        var issuer = EnvironmentIdentity.open(key);
        var header = new JsonObject();
        header.addProperty("snapshotId",A);
        header.addProperty("filteredHash",B);
        issuer.sign(header,PRIMARY_CLIENT);
        assertEquals(issuer.fingerprint(),EnvironmentIdentity.verify(header,PRIMARY_CLIENT));
        assertEquals(issuer.fingerprint(),EnvironmentIdentity.open(key).fingerprint());
        assertThrows(IOException.class,()->EnvironmentIdentity.verify(header,SECONDARY_CLIENT));
        assertThrows(IOException.class,()->EnvironmentIdentity.verify(header,null));
        for (String field : java.util.List.of("snapshotId","filteredHash","publisherKey","publisherSignature")) {
            var changed = header.deepCopy();
            changed.addProperty(field,"c".repeat(64));
            assertThrows(IOException.class,()->EnvironmentIdentity.verify(changed,PRIMARY_CLIENT));
        }
        var incomplete = header.deepCopy();
        incomplete.remove("publisherSignature");
        assertThrows(IOException.class,()->EnvironmentIdentity.verify(incomplete,PRIMARY_CLIENT));
        assertEquals("",EnvironmentIdentity.verify(new JsonObject(),PRIMARY_CLIENT));
        Files.writeString(key,"invalid");
        assertThrows(IOException.class,()->EnvironmentIdentity.open(key));
        assertEquals("invalid", Files.readString(key));
    }

    @Test void trustIsBoundToTheActualConnectionAddressAndSurvivesAChangeOfWorldName() throws Exception {
        var paths = new P2PPaths(dir);
        var config = new GlobalConfig();
        var first = dir.resolve("world-a");
        var second = dir.resolve("world-b");
        var trust = EnvironmentTrust.forLogin(paths,"some-server",config);
        trust.accept(first,A);
        trust.accept(first,A);
        assertThrows(IOException.class,()->trust.accept(first,""));
        assertThrows(IOException.class,()->trust.accept(second,B));
        assertThrows(IOException.class,()->EnvironmentTrust.verifyActive(first,B));
        assertThrows(IOException.class,()->EnvironmentTrust.verifyActive(first,""));
        EnvironmentTrust.verifyActive(first,A);
        config.environmentPublisherPins.put("some-server",B);
        var rotated = EnvironmentTrust.forLogin(paths,"some-server",config);
        assertThrows(IOException.class,()->rotated.accept(second,A));
        rotated.accept(first,B);
        EnvironmentTrust.verifyActive(first,B);
        assertThrows(IOException.class,()->trust.accept(second,A));
        config.requireSignedEnvironments=true;
        var strict=EnvironmentTrust.forLogin(paths,"another-server",config);
        assertThrows(IOException.class,()->strict.accept(second,""));
        strict.accept(second,A);
    }

    @Test void changesTrackBothRolesSeparatelyAndDoNotCopyFileContents() throws Exception {
        var before = new EnvironmentManifest(Map.of("mods/original.jar",new EnvironmentManifest.Entry(A,1)));
        var after = new EnvironmentManifest(Map.of("mods/next.jar",new EnvironmentManifest.Entry(B,1)));
        var pair = new EnvSyncClient.PairResult(before.globalHash(),after.globalHash(),A,before,after);
        EnvironmentTrust.recordChanges(dir,pair,A);
        var path = dir.resolve("environment-review.json");
        String initial = Files.readString(path);
        assertTrue(initial.contains("mods/next.jar"));
        EnvironmentTrust.recordChanges(dir,pair,A);
        assertEquals(initial,Files.readString(path));
        var second = new EnvSyncClient.PairResult(after.globalHash(),after.globalHash(),B,after,after);
        EnvironmentTrust.recordChanges(dir,second,A);
        var review = imsng.player_to_player.util.JsonUtil.parseObject(Files.readString(path));
        assertEquals(B,review.get("snapshotId").getAsString());
        assertTrue(review.getAsJsonArray("removed").toString().contains("primary/mods/original.jar"));
        assertTrue(review.getAsJsonArray("added").toString().contains("primary/mods/next.jar"));
        assertFalse(review.getAsJsonArray("added").toString().contains("render/mods/next.jar"));
        assertEquals(A, review.get("publisher").getAsString());
    }
}
