package mcp.server.zap.core.service.jobstore;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Gives a file-backed {@link SqliteScanJobStore} exclusive use of its state directory
 * until the store closes. The OS lock on {@code controller.lock} keeps a second controller
 * from opening the queue. The database ID recorded in that file lets a later controller
 * detect a missing or mismatched database on restart.
 */
final class SqliteJobStoreFiles implements AutoCloseable {
    private static final int SIGNING_KEY_BYTES = 32;
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;
    private static final FileAttribute<Set<PosixFilePermission>> PRIVATE_FILE =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
    private static final FileAttribute<Set<PosixFilePermission>> PRIVATE_DIRECTORY =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
    // Closing a second channel for the same inode may release OS locks acquired by this JVM.
    private static final Set<Object> HELD_DIRECTORIES = ConcurrentHashMap.newKeySet();

    private final Path directory;
    private final Object directoryKey;
    private final FileChannel channel;
    private final String previousIdentity;
    private final boolean newDatabase;

    SqliteJobStoreFiles(Path database) throws IOException {
        if (!database.isAbsolute() || !database.normalize().equals(database)) {
            throw new IllegalArgumentException("SQLite requires an absolute normalized database path");
        }
        directory = database.getParent();
        for (Path current = directory; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) throw new IOException("SQLite directory contains a symbolic link");
        }
        requireNoLegacyJournal();
        Files.createDirectories(directory, PRIVATE_DIRECTORY);
        if (!Files.getPosixFilePermissions(directory, NOFOLLOW).equals(PRIVATE_DIRECTORY.value())) {
            throw new IOException("SQLite requires a private state directory with mode 0700");
        }
        Path lockFile = directory.resolve("controller.lock");
        directoryKey = Files.readAttributes(directory, BasicFileAttributes.class, NOFOLLOW).fileKey();
        if (directoryKey == null || !HELD_DIRECTORIES.add(directoryKey)) {
            throw new IOException("Cannot establish exclusive ownership of this SQLite state directory");
        }
        FileChannel opened = null;
        try {
            boolean oldLock = Files.exists(lockFile, NOFOLLOW);
            // Recreating an unlinked lock could admit a second process while the first still holds the old inode.
            if (!oldLock && !Files.notExists(database, NOFOLLOW)) {
                throw new IOException("Existing SQLite database is missing its controller lock; restore the state directory");
            }
            checkFile(lockFile);
            opened = FileChannel.open(lockFile, Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.READ, NOFOLLOW), PRIVATE_FILE);
            if (opened.tryLock() == null) throw new IOException("SQLite state is already owned by another controller");
            // A previous controller could have written its journal while we were acquiring the lock.
            requireNoLegacyJournal();
            if (opened.size() > 64) throw new IOException("Invalid SQLite state identity");
            var bytes = ByteBuffer.allocate((int) opened.size());
            while (bytes.hasRemaining() && opened.read(bytes) >= 0) { /* read the complete marker */ }
            previousIdentity = StandardCharsets.US_ASCII.decode(bytes.flip()).toString();
            checkFile(database);
            newDatabase = !Files.exists(database, NOFOLLOW);
            for (String suffix : Set.of("-journal", "-wal", "-shm")) {
                Path sidecar = directory.resolve(database.getFileName() + suffix);
                checkFile(sidecar);
                if (newDatabase && !Files.notExists(sidecar, NOFOLLOW)) {
                    throw new IOException("SQLite sidecar has no database; operator recovery required");
                }
            }
            if (newDatabase && (oldLock || !previousIdentity.isEmpty())) {
                throw new IOException("Initialized controller lost its SQLite database; restore the state directory");
            }
            if (newDatabase) Files.createFile(database, PRIVATE_FILE);
            channel = opened;
        } catch (IOException | RuntimeException e) {
            try {
                if (opened != null) opened.close();
            } finally {
                HELD_DIRECTORIES.remove(directoryKey);
            }
            throw e;
        }
    }

    boolean isNewDatabase() {
        return newDatabase;
    }

    private void requireNoLegacyJournal() throws IOException {
        if (!Files.notExists(directory.resolve("launches.properties"), NOFOLLOW)) {
            throw new IOException("Cannot confirm the legacy launches.properties journal is absent. "
                    + "Preserve this directory and configure a fresh private state directory for SQLite.");
        }
    }

    /** Check the database against the existing lock file before applying any schema changes. */
    void verifyIdentity(String identity) throws IOException {
        if (!previousIdentity.isEmpty() && !previousIdentity.equals(identity)) {
            throw new IOException("SQLite database identity does not match controller.lock");
        }
    }

    /** Record the ID in the lock file once the initial schema and database ID have been committed. */
    void bindIdentity(String identity) throws IOException {
        if (!previousIdentity.isEmpty()) return;
        channel.position(0);
        var marker = StandardCharsets.US_ASCII.encode(identity);
        while (marker.hasRemaining()) channel.write(marker);
        channel.force(true);
        syncDirectory();
    }

    /** Only a controller holding the directory lock may provision the private key. Never overwrite a key. */
    byte[] operationSigningKey(boolean create) throws IOException {
        Path file = directory.resolve("operation-signing.key");
        if (create) {
            byte[] key = new byte[SIGNING_KEY_BYTES];
            new SecureRandom().nextBytes(key);
            try (var out = FileChannel.open(file, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    NOFOLLOW), PRIVATE_FILE)) {
                var data = ByteBuffer.wrap(key);
                while (data.hasRemaining()) out.write(data);
                out.force(true);
            }
            syncDirectory();
        }
        checkFile(file);
        try (var in = Files.newInputStream(file, NOFOLLOW)) {
            byte[] key = in.readNBytes(SIGNING_KEY_BYTES + 1);
            if (key.length != SIGNING_KEY_BYTES) throw new IOException("Invalid SQLite operation signing key size");
            return key;
        }
    }

    private void syncDirectory() throws IOException {
        try (FileChannel parent = FileChannel.open(directory, StandardOpenOption.READ)) {
            parent.force(true);
        }
    }

    private static void checkFile(Path file) throws IOException {
        if (Files.exists(file, NOFOLLOW) && (!Files.isRegularFile(file, NOFOLLOW)
                || ((Number) Files.getAttribute(file, "unix:nlink", NOFOLLOW)).intValue() != 1
                || !Files.getPosixFilePermissions(file, NOFOLLOW).equals(PRIVATE_FILE.value()))) {
            throw new IOException("Expected a private regular SQLite state file without additional links");
        }
    }

    @Override
    public void close() throws IOException {
        try {
            channel.close();
        } finally {
            HELD_DIRECTORIES.remove(directoryKey);
        }
    }
}
