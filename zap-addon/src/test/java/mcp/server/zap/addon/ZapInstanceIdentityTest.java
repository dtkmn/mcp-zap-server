package mcp.server.zap.addon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ZapInstanceIdentityTest {
    @TempDir Path tempDir;

    @Test
    void persistsCanonicalUuidAcrossReloadsWithRestrictivePermissions() throws Exception {
        Path home = Files.createDirectory(tempDir.resolve("zap-home"));
        String first = ZapInstanceIdentity.loadOrCreate(home);
        assertEquals(UUID.fromString(first).toString(), first);
        Path stateDir = home.resolve(ZapInstanceIdentity.STATE_DIR);
        Path idFile = stateDir.resolve(ZapInstanceIdentity.FILE_NAME);
        assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE), Files.getPosixFilePermissions(stateDir));
        assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(idFile));

        assertEquals(first, ZapInstanceIdentity.loadOrCreate(home));
        assertEquals(first, Files.readString(idFile));
        try (var files = Files.list(stateDir)) {
            assertEquals(1L, files.count());
        }
    }

    @Test
    void separateZapHomesReceiveDistinctIds() throws Exception {
        Path homeA = Files.createDirectory(tempDir.resolve("zap-a"));
        Path homeB = Files.createDirectory(tempDir.resolve("zap-b"));
        assertNotEquals(ZapInstanceIdentity.loadOrCreate(homeA), ZapInstanceIdentity.loadOrCreate(homeB));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not-a-uuid", "123E4567-E89B-12D3-A456-426614174000",
            "123e4567-e89b-12d3-a456-426614174000\n", "0-0-0-0-0"})
    void failsClosedWithoutOverwritingInvalidExistingFile(String content) throws Exception {
        Path home = Files.createDirectory(tempDir.resolve("zap-home"));
        Path stateDir = Files.createDirectory(home.resolve(ZapInstanceIdentity.STATE_DIR));
        Path idFile = Files.writeString(stateDir.resolve(ZapInstanceIdentity.FILE_NAME), content);
        assertThrows(IOException.class, () -> ZapInstanceIdentity.loadOrCreate(home));
        assertEquals(content, Files.readString(idFile));
    }

    @Test
    void failsClosedOnOversizedFileAndSymlinks() throws Exception {
        Path home = Files.createDirectory(tempDir.resolve("zap-oversized"));
        Path stateDir = Files.createDirectory(home.resolve(ZapInstanceIdentity.STATE_DIR));
        Files.writeString(stateDir.resolve(ZapInstanceIdentity.FILE_NAME), "a".repeat(65));
        assertThrows(IOException.class, () -> ZapInstanceIdentity.loadOrCreate(home));

        Path linkedFileHome = Files.createDirectory(tempDir.resolve("zap-link-file"));
        Path linkedState = Files.createDirectory(linkedFileHome.resolve(ZapInstanceIdentity.STATE_DIR));
        Path target = Files.writeString(tempDir.resolve("outside"), UUID.randomUUID().toString());
        Files.createSymbolicLink(linkedState.resolve(ZapInstanceIdentity.FILE_NAME), target);
        assertThrows(IOException.class, () -> ZapInstanceIdentity.loadOrCreate(linkedFileHome));

        Path linkedDirHome = Files.createDirectory(tempDir.resolve("zap-link-dir"));
        Path realDir = Files.createDirectory(tempDir.resolve("real-state"));
        Files.createSymbolicLink(linkedDirHome.resolve(ZapInstanceIdentity.STATE_DIR), realDir);
        assertThrows(IOException.class, () -> ZapInstanceIdentity.loadOrCreate(linkedDirHome));
        try (var files = Files.list(realDir)) {
            assertTrue(files.findAny().isEmpty());
        }
    }
}
