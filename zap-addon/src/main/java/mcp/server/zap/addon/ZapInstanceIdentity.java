package mcp.server.zap.addon;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.UUID;

/**
 * Loads or atomically initializes a persistent UUID scoped to one ZAP home directory.
 * Never overwrites or silently replaces an existing corrupt, symlinked or unreadable file.
 */
final class ZapInstanceIdentity {
    static final String STATE_DIR = "mcpzap-state";
    static final String FILE_NAME = "instance-id";
    private static final int MAX_BYTES = 64;

    private ZapInstanceIdentity() {}

    static String loadOrCreate(Path zapHome) throws IOException {
        Path home = zapHome.toAbsolutePath().normalize();
        BasicFileAttributes homeAttrs = Files.readAttributes(home, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!homeAttrs.isDirectory() || homeAttrs.isSymbolicLink()) {
            throw new IOException("ZAP home must be a non-symlink directory");
        }
        Path stateDir = ensureStateDirectory(home.resolve(STATE_DIR));
        Path idFile = stateDir.resolve(FILE_NAME);
        if (Files.exists(idFile, LinkOption.NOFOLLOW_LINKS)) {
            return readExisting(idFile);
        }
        String candidate = UUID.randomUUID().toString();
        Path temp = stateDir.resolve(FILE_NAME + "." + UUID.randomUUID() + ".tmp");
        try {
            byte[] bytes = candidate.getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(temp,
                    Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                // Hard-link atomically publishes complete bytes without replacing a concurrent winner.
                Files.createLink(idFile, temp);
                return candidate;
            } catch (FileAlreadyExistsException exists) {
                return readExisting(idFile);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static Path ensureStateDirectory(Path stateDir) throws IOException {
        if (!Files.exists(stateDir, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createDirectory(stateDir,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (FileAlreadyExistsException ignored) {
                // Another startup raced to create the directory; validate it below.
            }
        }
        BasicFileAttributes attrs = Files.readAttributes(stateDir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isDirectory() || attrs.isSymbolicLink()) {
            throw new IOException("Companion state directory must be a non-symlink directory");
        }
        return stateDir;
    }

    private static String readExisting(Path idFile) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(idFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.size() == 0 || attrs.size() > MAX_BYTES) {
            throw new IOException("Invalid ZAP instance ID file");
        }
        byte[] raw;
        try (var input = Files.newInputStream(idFile, LinkOption.NOFOLLOW_LINKS)) {
            raw = input.readNBytes(MAX_BYTES + 1);
        }
        if (raw.length != attrs.size()) {
            throw new IOException("ZAP instance ID file changed while reading");
        }
        String value = new String(raw, StandardCharsets.UTF_8);
        try {
            if (!UUID.fromString(value).toString().equals(value)) {
                throw new IOException("ZAP instance ID must be a canonical UUID");
            }
        } catch (IllegalArgumentException invalid) {
            throw new IOException("ZAP instance ID is not a valid UUID", invalid);
        }
        return value;
    }
}
