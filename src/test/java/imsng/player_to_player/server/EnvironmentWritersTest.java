package imsng.player_to_player.server;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class EnvironmentWritersTest {
    @Test void onlySuccessfulWritesClaimTheTreeAndTheOwnerExpiresWithItsGroup() {
        var leases = new EnvironmentWriters(List.of("Mod/progress","Mod/progress/part","other"));
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        var groups = new GroupTable();
        groups.createGroup(a);
        groups.createGroup(b);
        var original = groups.primaryAuthority(a);
        var second = groups.primaryAuthority(b);
        assertEquals("failed", leases.write("Mod/progress/a",a,original,false,()->"failed"));
        assertEquals("unchanged", leases.write("Mod/progress/a",a,original,false,()->"unchanged"));
        assertEquals("applied", leases.write("Mod/progress/b",b,second,false,()->"applied"));
        assertEquals("conflict", leases.write("mod/PROGRESS/part/new",a,original,false,()->fail("不能写入")));
        assertEquals("conflict", leases.write("Mod/progress/old",a,original,true,()->fail("收尾不能挤走新主")));
        assertEquals("applied", leases.write("Mod/progress2/value",a,original,false,()->"applied"));
        assertEquals("applied", leases.write("other/value",a,original,false,()->"applied"));
        groups.removeClient(b);
        assertEquals("applied", leases.write("Mod/progress/a",a,original,false,()->"applied"));
        groups.createGroup(b);
        assertEquals("not_primary", leases.write("other/value",b,second,false,()->fail("过期授权")));
        groups.removeClient(a);
        assertEquals("applied", leases.write("Mod/progress/q",b,groups.primaryAuthority(b),false,()->"applied"));
    }

    @Test void writerRulesOnlyNarrowAnExistingUploadGrant() {
        assertTrue(new imsng.player_to_player.config.GlobalConfig().environmentSingleWriterPaths.isEmpty());
        var leases = new EnvironmentWriters(List.of("A"));
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        assertEquals("applied",leases.write("A/final",first,()->false,true,()->"applied"));
        assertEquals("applied",leases.write("A/file",second,()->true,false,()->"applied"));
        assertEquals("applied",leases.write("config/foo",first,()->true,false,()->"applied"));
        assertEquals("applied",leases.write("config/foo",second,()->true,false,()->"applied"));
    }
}
