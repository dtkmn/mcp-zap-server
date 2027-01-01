package mcp.server.zap.core.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One-shot, idempotent bootstrapper for local Docker Compose and Kubernetes init containers:
 * <ul>
 *   <li>{@code --install-companion}: installs the bundled {@code mcpzap-*.zap} archive into ZAP home
 *       and initializes a persistent canonical lowercase UUIDv4 in {@code mcpzap-state/instance-id}.</li>
 *   <li>{@code --bootstrap-postgres}: optionally runs companion installation (when
 *       {@code MCPZAP_BOOTSTRAP_ZAP_HOME} is set), provisions least-privilege {@code NOBYPASSRLS} roles,
 *       applies Flyway migrations as migrator, and binds RLS reader/writer authority.</li>
 * </ul>
 * Runs before Spring initializes and without connecting to ZAP.
 */
public final class PostgresLocalBootstrapper {
    private static final Logger log = LoggerFactory.getLogger(PostgresLocalBootstrapper.class);
    private static final Pattern SAFE_PG_IDENTIFIER = Pattern.compile("^[a-z][a-z0-9_]{0,62}$");
    private static final Pattern JDBC_AUTH_OPTION =
            Pattern.compile("[?&](?:user|password|requireAuth)=", Pattern.CASE_INSENSITIVE);
    private static final String ADDON_PREFIX = "mcpzap-";
    private static final String ADDON_SUFFIX = ".zap";
    private static final String STATE_DIR_NAME = "mcpzap-state";
    private static final String INSTANCE_ID_FILE = "instance-id";
    private static final String DEFAULT_ZAP_HOME = "/home/zap/.ZAP";
    private static final String DEFAULT_ADDON_DIR = "/opt/mcpzap";
    private static final int MAX_INSTANCE_ID_BYTES = 64;
    private static final int MAX_CONNECT_ATTEMPTS = 30;
    private static final Duration RETRY_INTERVAL = Duration.ofSeconds(1);

    static final String ENV_URL = "MCPZAP_BOOTSTRAP_POSTGRES_URL";
    static final String ENV_JOB_STORE_URL = "ZAP_SCAN_JOBS_STORE_POSTGRES_URL";
    static final String ENV_ADMIN_USER = "MCPZAP_BOOTSTRAP_ADMIN_USER";
    static final String ENV_ADMIN_PASSWORD = "MCPZAP_BOOTSTRAP_ADMIN_PASSWORD";
    static final String ENV_MIGRATOR_USER = "MCPZAP_BOOTSTRAP_MIGRATOR_USER";
    static final String ENV_MIGRATOR_PASSWORD = "MCPZAP_BOOTSTRAP_MIGRATOR_PASSWORD";
    static final String ENV_RUNTIME_USER = "MCPZAP_BOOTSTRAP_RUNTIME_USER";
    static final String ENV_RUNTIME_PASSWORD = "MCPZAP_BOOTSTRAP_RUNTIME_PASSWORD";
    static final String ENV_OBSERVER_USER = "MCPZAP_BOOTSTRAP_OBSERVER_USER";
    static final String ENV_OBSERVER_PASSWORD = "MCPZAP_BOOTSTRAP_OBSERVER_PASSWORD";
    static final String ENV_ZAP_HOME = "MCPZAP_BOOTSTRAP_ZAP_HOME";
    static final String ENV_ADDON_DIR = "MCPZAP_BOOTSTRAP_ADDON_DIR";
    static final String ENV_ZAP_INSTANCE_ID_FILE = "MCPZAP_BOOTSTRAP_ZAP_INSTANCE_ID_FILE";

    public record CompanionResult(String addonName, String instanceId) {}

    public record Config(
            String jdbcUrl,
            String adminUser,
            String adminPassword,
            String migratorUser,
            String migratorPassword,
            String runtimeUser,
            String runtimePassword,
            String observerUser,
            String observerPassword,
            Path zapHome,
            Path addonDir,
            Path zapInstanceIdFile
    ) {
        public Config {
            if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:postgresql:")) {
                throw new IllegalArgumentException(ENV_URL + " must start with jdbc:postgresql:");
            }
            // pgJDBC gives URL options precedence over connection properties.
            if (JDBC_AUTH_OPTION.matcher(jdbcUrl).find()) {
                throw new IllegalArgumentException(ENV_URL + " must not override bootstrap authentication");
            }
            validateRole(adminUser, ENV_ADMIN_USER);
            validateRole(migratorUser, ENV_MIGRATOR_USER);
            validateRole(runtimeUser, ENV_RUNTIME_USER);
            validateRole(observerUser, ENV_OBSERVER_USER);
            requirePassword(adminPassword, ENV_ADMIN_PASSWORD);
            requirePassword(migratorPassword, ENV_MIGRATOR_PASSWORD);
            requirePassword(runtimePassword, ENV_RUNTIME_PASSWORD);
            requirePassword(observerPassword, ENV_OBSERVER_PASSWORD);
            if (adminUser.equals(migratorUser) || adminUser.equals(runtimeUser) || adminUser.equals(observerUser)
                    || migratorUser.equals(runtimeUser) || migratorUser.equals(observerUser)
                    || runtimeUser.equals(observerUser)) {
                throw new IllegalArgumentException("Admin, migrator, runtime, and observer PostgreSQL roles must be distinct");
            }
            if (addonDir == null) {
                addonDir = Path.of(DEFAULT_ADDON_DIR);
            }
        }

        public static Config fromEnvironment(Map<String, String> env) {
            Objects.requireNonNull(env, "env");
            String jdbcUrl = trimToNull(env.get(ENV_URL));
            String jobStoreUrl = env.get(ENV_JOB_STORE_URL);
            if (jobStoreUrl != null && !jobStoreUrl.isEmpty() && !jobStoreUrl.equals(jdbcUrl)) {
                throw new IllegalArgumentException(ENV_JOB_STORE_URL + " must match " + ENV_URL
                        + " for local PostgreSQL setup.");
            }
            String zapHomeRaw = trimToNull(env.get(ENV_ZAP_HOME));
            String addonDirRaw = trimToNull(env.get(ENV_ADDON_DIR));
            String instanceFileRaw = trimToNull(env.get(ENV_ZAP_INSTANCE_ID_FILE));
            return new Config(
                    jdbcUrl,
                    defaultIfBlank(env.get(ENV_ADMIN_USER), "postgres"),
                    env.get(ENV_ADMIN_PASSWORD),
                    defaultIfBlank(env.get(ENV_MIGRATOR_USER), "mcp_migrator"),
                    env.get(ENV_MIGRATOR_PASSWORD),
                    defaultIfBlank(env.get(ENV_RUNTIME_USER), "mcp_runtime"),
                    env.get(ENV_RUNTIME_PASSWORD),
                    defaultIfBlank(env.get(ENV_OBSERVER_USER), "mcp_zap_observer"),
                    env.get(ENV_OBSERVER_PASSWORD),
                    zapHomeRaw == null ? null : Path.of(zapHomeRaw),
                    Path.of(addonDirRaw == null ? DEFAULT_ADDON_DIR : addonDirRaw),
                    instanceFileRaw == null ? null : Path.of(instanceFileRaw)
            );
        }
    }

    private PostgresLocalBootstrapper() {}

    public static boolean handleCliArgs(String[] args) {
        if (args == null || args.length == 0) {
            return false;
        }
        if ("--bootstrap-postgres".equals(args[0]) && args.length == 1) {
            runFromEnvironment();
            return true;
        }
        if ("--install-companion".equals(args[0])) {
            runInstallCompanionCli(args);
            return true;
        }
        return false;
    }

    public static void runFromEnvironment() {
        bootstrap(Config.fromEnvironment(System.getenv()));
    }

    private static void runInstallCompanionCli(String[] args) {
        Path zapHome = Path.of(DEFAULT_ZAP_HOME);
        Path addonDir = Path.of(DEFAULT_ADDON_DIR);
        boolean ensureInstanceId = true;
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            if ("--zap-home".equals(arg) && i + 1 < args.length) {
                zapHome = Path.of(args[++i]);
            } else if ("--addon-dir".equals(arg) && i + 1 < args.length) {
                addonDir = Path.of(args[++i]);
            } else if ("--skip-instance-id".equals(arg)) {
                ensureInstanceId = false;
            } else {
                throw new IllegalArgumentException("Unsupported --install-companion argument: " + arg);
            }
        }
        CompanionResult result = installCompanion(zapHome, addonDir, ensureInstanceId);
        log.info("Installed companion add-on {} into {} (instanceId={})",
                result.addonName(), zapHome.resolve("plugin"),
                result.instanceId() == null ? "skipped" : result.instanceId());
    }

    public static CompanionResult installCompanion(Path zapHome, Path addonDir, boolean ensureInstanceId) {
        Objects.requireNonNull(zapHome, "zapHome");
        Objects.requireNonNull(addonDir, "addonDir");
        try {
            Path sourceAddon = locateBundledAddon(addonDir);
            byte[] payload = Files.readAllBytes(sourceAddon);
            if (payload.length == 0) {
                throw new IllegalStateException("Bundled add-on is empty: " + sourceAddon);
            }
            String addonName = sourceAddon.getFileName().toString();

            ensureRealDir(zapHome, "rwxr-xr-x");
            // A Kubernetes subPath file mount can otherwise create a root-owned parent.
            // ZAP looks elsewhere for policies when this directory isn't writable.
            Path policies = zapHome.resolve("policies");
            ensureRealDir(policies, "rwxr-xr-x");
            if (!Files.isReadable(policies) || !Files.isWritable(policies) || !Files.isExecutable(policies)) {
                throw new IllegalStateException("Check ownership and permissions on " + policies
                        + ". The ZAP user needs read, write and traversal access to the directory.");
            }
            Path pluginDir = zapHome.resolve("plugin");
            ensureRealDir(pluginDir, "rwxr-xr-x");
            removeStaleAddons(pluginDir, addonName);
            writeFileAtomicallyIfChanged(pluginDir.resolve(addonName), payload, "r--r--r--");

            String instanceId = ensureInstanceId ? ensurePersistentInstanceId(zapHome) : null;
            return new CompanionResult(addonName, instanceId);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to install MCP ZAP Companion add-on into " + zapHome, e);
        }
    }

    public static void bootstrap(Config config) {
        Objects.requireNonNull(config, "config");
        // Verify existing logins before replacing companion files or migrating the database.
        // A failed check on the last role must also roll back creation of any missing roles.
        try (Connection admin = connectWithRetry(config.jdbcUrl(), config.adminUser(), config.adminPassword())) {
            // This dedicated session spans role creation, Flyway and the final grants on separate
            // connections. A transaction lock would be released before the bindings are visible.
            try (Statement lock = admin.createStatement()) {
                lock.setQueryTimeout(30);
                lock.execute("SELECT pg_advisory_lock(hashtext('mcp-zap-server'), hashtext('bootstrap-postgres'))");
            }
            admin.setAutoCommit(false);
            try {
                verifySchemaOwner(admin, config.migratorUser());
                verifyExistingBinding(admin, config, existingInstanceId(config));
                provisionRolesAndSchemaOwner(admin, config);
                admin.commit();
            } catch (SQLException | RuntimeException e) {
                admin.rollback();
                throw e;
            }
            migrateAndBind(config);
        } catch (SQLException e) {
            // A nested database error can include the statement used to create a role.
            throw new IllegalStateException("PostgreSQL setup failed (SQL state " + e.getSQLState()
                    + "). Check the database and restore the original bootstrap credentials.");
        }
    }

    private static void migrateAndBind(Config config) {
        String zapInstanceId;
        if (config.zapHome() != null) {
            CompanionResult installed = installCompanion(config.zapHome(), config.addonDir(), true);
            zapInstanceId = installed.instanceId();
            log.info("Installed companion add-on {} into {} (instanceId={})",
                    installed.addonName(), config.zapHome().resolve("plugin"), zapInstanceId);
        } else {
            zapInstanceId = config.zapInstanceIdFile() == null
                    ? null
                    : readCanonicalInstanceId(config.zapInstanceIdFile());
        }

        // 2. Apply all Flyway migrations as the non-superuser migrator that owns the tables and RLS functions.
        var migrationResult = Flyway.configure()
                .dataSource(config.jdbcUrl(), config.migratorUser(), config.migratorPassword())
                .locations("classpath:db/postgresql")
                .load()
                .migrate();
        log.info("PostgreSQL Flyway migration complete (applied={}, targetSchemaVersion={})",
                migrationResult.migrationsExecuted, migrationResult.targetSchemaVersion);

        // 3. Apply least-privilege table grants and RLS writer/reader registrations strictly as migrator.
        try (Connection migrator = DriverManager.getConnection(
                config.jdbcUrl(), config.migratorUser(), config.migratorPassword())) {
            applyGrantsAndObservationBindings(migrator, config, zapInstanceId);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to apply PostgreSQL least-privilege grants and RLS bindings", e);
        }

        log.info("PostgreSQL bootstrap complete (migrator={}, runtime={}, observer={}, instanceBound={})",
                config.migratorUser(), config.runtimeUser(), config.observerUser(), zapInstanceId != null);
    }

    private static Path locateBundledAddon(Path addonDir) throws IOException {
        List<Path> matches = new ArrayList<>();
        try (var entries = Files.list(addonDir)) {
            for (Path entry : entries.toList()) {
                String name = entry.getFileName().toString();
                if (!name.startsWith(ADDON_PREFIX) || !name.endsWith(ADDON_SUFFIX)) {
                    continue;
                }
                BasicFileAttributes attrs = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                    throw new IllegalArgumentException("Bundled add-on must be a regular non-symlink file: " + entry);
                }
                matches.add(entry);
            }
        }
        if (matches.size() != 1) {
            throw new IllegalStateException("Expected exactly 1 " + ADDON_PREFIX + "*" + ADDON_SUFFIX
                    + " archive in " + addonDir + ", found " + matches.size());
        }
        return matches.getFirst();
    }

    private static void ensureRealDir(Path dir, String posixMode) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(dir);
            trySetPosixPermissions(dir, posixMode);
        }
        BasicFileAttributes attrs = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
            throw new IllegalArgumentException("Must be a non-symlink directory: " + dir);
        }
    }

    private static void removeStaleAddons(Path pluginDir, String keepName) throws IOException {
        try (var entries = Files.list(pluginDir)) {
            for (Path entry : entries.toList()) {
                String name = entry.getFileName().toString();
                if (!name.equals(keepName) && name.startsWith(ADDON_PREFIX) && name.endsWith(ADDON_SUFFIX)) {
                    Files.deleteIfExists(entry);
                }
            }
        }
    }

    private static void writeFileAtomicallyIfChanged(Path dest, byte[] payload, String posixMode) throws IOException {
        if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) {
            BasicFileAttributes attrs = Files.readAttributes(dest, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                throw new IllegalArgumentException("Destination must be a regular non-symlink file: " + dest);
            }
            if (Arrays.equals(Files.readAllBytes(dest), payload)) {
                return;
            }
        }
        Path tmp = Files.createTempFile(dest.getParent(), ".mcpzap-", ".tmp");
        try {
            Files.write(tmp, payload);
            trySetPosixPermissions(tmp, posixMode);
            Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
    }

    /**
     * Mirrors {@code ZapInstanceIdentity.loadOrCreate}: exact 36-byte canonical lowercase UUIDv4 with
     * no trailing newline under {@code <zap-home>/mcpzap-state/instance-id} (0700 dir, 0600 file).
     */
    private static String ensurePersistentInstanceId(Path zapHome) throws IOException {
        Path stateDir = zapHome.resolve(STATE_DIR_NAME);
        ensureRealDir(stateDir, "rwx------");
        Path idPath = stateDir.resolve(INSTANCE_ID_FILE);
        if (Files.exists(idPath, LinkOption.NOFOLLOW_LINKS)) {
            return readCanonicalInstanceId(idPath);
        }
        String candidate = UUID.randomUUID().toString();
        Path tmp = Files.createTempFile(stateDir, INSTANCE_ID_FILE + ".", ".tmp");
        try {
            trySetPosixPermissions(tmp, "rw-------");
            Files.writeString(tmp, candidate, StandardCharsets.UTF_8);
            try {
                // Hard-link publishes atomically without overwriting a concurrent winner.
                Files.createLink(idPath, tmp);
                return candidate;
            } catch (FileAlreadyExistsException race) {
                return readCanonicalInstanceId(idPath);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void trySetPosixPermissions(Path path, String posixMode) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(posixMode));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystems ignore POSIX permission updates.
        }
    }

    private static Connection connectWithPassword(String url, String user, String password) throws SQLException {
        Properties login = new Properties();
        login.setProperty("user", user);
        login.setProperty("password", password);
        // A trust connection would report success even with unusable credentials.
        login.setProperty("requireAuth", "scram-sha-256,md5,password");
        return DriverManager.getConnection(url, login);
    }

    private static Connection connectWithRetry(String url, String user, String password) throws SQLException {
        for (int attempt = 1; attempt < MAX_CONNECT_ATTEMPTS; attempt++) {
            try {
                return connectWithPassword(url, user, password);
            } catch (SQLException e) {
                if (e.getSQLState() != null && e.getSQLState().startsWith("28")) {
                    throw e;
                }
            }
            try {
                Thread.sleep(RETRY_INTERVAL.toMillis());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new SQLException("Interrupted while waiting for PostgreSQL", interrupted);
            }
        }
        // Propagate the final failure without another retry delay.
        return connectWithPassword(url, user, password);
    }

    // Local setup owns a dedicated public schema. Never take over another application's
    // schema or transfer an existing installation to a newly configured migration login.
    private static void verifySchemaOwner(Connection admin, String migratorUser) throws SQLException {
        try (PreparedStatement check = admin.prepareStatement("""
                SELECT NOT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_depend
                    WHERE refclassid = 'pg_catalog.pg_namespace'::regclass AND refobjid = n.oid
                ) OR (
                    pg_get_userbyid(n.nspowner) = ?
                    AND to_regclass('public.flyway_schema_history') IS NOT NULL
                    AND to_regclass('public.scan_jobs') IS NOT NULL
                    AND NOT EXISTS (
                        SELECT 1 FROM pg_catalog.pg_class
                        WHERE relnamespace = n.oid AND relowner <> n.nspowner
                    )
                )
                FROM pg_catalog.pg_namespace n WHERE n.nspname = 'public'
                """)) {
            check.setString(1, migratorUser);
            try (var rows = check.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new IllegalStateException("Expected an empty public schema or an MCP database "
                            + "owned by the original migrator. Check the database and migration login.");
                }
            }
        }
    }

    private static String existingInstanceId(Config config) {
        if (config.zapHome() == null) {
            return config.zapInstanceIdFile() == null ? null : readCanonicalInstanceId(config.zapInstanceIdFile());
        }
        Path file = config.zapHome().resolve(STATE_DIR_NAME).resolve(INSTANCE_ID_FILE);
        return Files.notExists(file, LinkOption.NOFOLLOW_LINKS) ? null : readCanonicalInstanceId(file);
    }

    // Before V12 the only record of the runtime login is its direct grants. A standalone
    // migration can also grant an observer write access before an instance is bound.
    private static Set<String> verifyRuntimeAndFindObservers(Connection connection, String runtime) throws SQLException {
        Set<String> observers = new HashSet<>();
        try (Statement query = connection.createStatement();
             var rows = query.executeQuery("""
                     SELECT t.relname, pg_get_userbyid(a.grantee), a.privilege_type
                     FROM pg_catalog.pg_class t
                     CROSS JOIN LATERAL (
                         SELECT grantee, privilege_type FROM pg_catalog.aclexplode(t.relacl)
                          WHERE privilege_type IN ('INSERT', 'UPDATE', 'DELETE')
                             OR t.relname IN ('api_import_receipts', 'mcp_zap_reports', 'mcp_zap_observation_probes',
                                              'mcp_zap_report_policy', 'mcp_zap_report_entries')
                         UNION ALL
                         -- A grant on even one receipt, report or probe column is absent from relacl.
                         SELECT acl.grantee, acl.privilege_type FROM pg_catalog.pg_attribute c
                         CROSS JOIN LATERAL pg_catalog.aclexplode(c.attacl) acl
                          WHERE c.attrelid = t.oid AND t.relname IN ('api_import_receipts', 'mcp_zap_reports',
                                                                   'mcp_zap_observation_probes',
                                                                   'mcp_zap_report_policy', 'mcp_zap_report_entries')
                     ) a
                     WHERE t.relnamespace = 'public'::regnamespace
                       AND t.relname IN ('scan_jobs', 'scan_history_entries', 'jwt_token_revocation',
                                         'prepared_auth_sessions', 'api_import_receipts', 'scan_engine_observations',
                                         'mcp_zap_reports', 'mcp_zap_report_policy', 'mcp_zap_report_entries',
                                         'mcp_zap_observation_probes')
                       AND a.grantee <> t.relowner AND a.grantee <> 0
                     UNION
                     SELECT p.proname, pg_get_userbyid(a.grantee), a.privilege_type
                     FROM pg_catalog.pg_proc p
                     CROSS JOIN LATERAL pg_catalog.aclexplode(p.proacl) a
                     WHERE p.pronamespace = 'public'::regnamespace AND a.grantee <> p.proowner
                       AND p.proname IN ('mcp_zap_report_saving', 'mcp_zap_preserve_report',
                                         'mcp_zap_configure_reports', 'mcp_zap_purge_reports',
                                         'mcp_zap_take_report_warning', 'mcp_zap_probe_login_allowed',
                                         'mcp_zap_publish_observation_probe', 'mcp_zap_consume_observation_probe')
                     """)) {
            while (rows.next()) {
                String object = rows.getString(1);
                String role = rows.getString(2);
                if ("mcp_zap_report_entries".equals(object) || "mcp_zap_report_policy".equals(object)
                        || "mcp_zap_observation_probes".equals(object) || "mcp_zap_probe_login_allowed".equals(object)
                        || ("mcp_zap_reports".equals(object) && !"SELECT".equals(rows.getString(3)))) {
                    throw conflictingRoles();
                }
                if ("scan_engine_observations".equals(object) || "mcp_zap_preserve_report".equals(object)
                        || "mcp_zap_publish_observation_probe".equals(object)
                        || ("mcp_zap_report_saving".equals(object) && !runtime.equals(role))) {
                    if (runtime.equals(role)) throw conflictingRoles();
                    observers.add(role);
                } else if (!runtime.equals(role)) {
                    throw conflictingRoles();
                }
            }
        }
        return observers;
    }

    private static void verifyExistingBinding(Connection connection, Config config, String instanceId) throws SQLException {
        Set<String> unbound = verifyRuntimeAndFindObservers(connection, config.runtimeUser());
        try (Statement check = connection.createStatement();
             var tables = check.executeQuery("SELECT to_regclass('public.scan_engine_observation_writers')")) {
            if (!tables.next() || tables.getString(1) == null) {
                return;
            }
        }
        try (PreparedStatement check = connection.prepareStatement(
                "SELECT 1 FROM public.scan_engine_observation_readers WHERE reader_role <> ?")) {
            check.setString(1, config.runtimeUser());
            try (var matches = check.executeQuery()) {
                if (matches.next()) throw conflictingRoles();
            }
        }
        // A different writer is valid only for a demonstrably different instance. A missing
        // home or an unbound login cannot establish that a second instance is being added.
        Set<String> boundInstances = new HashSet<>();
        boolean alreadyBound = false;
        try (Statement query = connection.createStatement();
             var rows = query.executeQuery("SELECT writer_role, instance_id FROM public.scan_engine_observation_writers")) {
            while (rows.next()) {
                String writer = rows.getString(1);
                String saved = rows.getString(2);
                if (!boundInstances.add(saved) || writer.equals(config.runtimeUser())) {
                    throw conflictingRoles();
                }
                unbound.remove(writer);
                if (writer.equals(config.observerUser())) {
                    alreadyBound = true;
                    if ((config.zapHome() != null || instanceId != null) && !saved.equals(instanceId)) {
                        throw new IllegalStateException("Restore the original ZAP instance identity for the existing observer login.");
                    }
                } else if (saved.equals(instanceId)) {
                    throw conflictingRoles();
                }
            }
        }
        if ((instanceId == null && !boundInstances.isEmpty() && !alreadyBound)
                || unbound.stream().anyMatch(role -> !role.equals(config.observerUser()))) {
            throw conflictingRoles();
        }
    }

    private static IllegalStateException conflictingRoles() {
        return new IllegalStateException("Restore the original PostgreSQL runtime and observer roles. "
                + "Check for conflicting grants or multiple writers for one ZAP instance. "
                + "Bootstrap cannot rotate logins or revoke existing access.");
    }

    private static String writerInstance(Connection connection, String observerUser) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT instance_id FROM public.scan_engine_observation_writers WHERE writer_role = ?")) {
            query.setString(1, observerUser);
            try (var rows = query.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }

    // PostgreSQL DDL cannot bind an identifier directly. Pass the names as transaction-local
    // values and let PostgreSQL quote each one as an identifier with format('%I', ...).
    private static void bindGrantRoles(Connection connection, Config config) throws SQLException {
        try (PreparedStatement roles = connection.prepareStatement("""
                SELECT pg_catalog.set_config('mcpzap.migrator_role', ?, true),
                       pg_catalog.set_config('mcpzap.runtime_role', ?, true),
                       pg_catalog.set_config('mcpzap.observer_role', ?, true)
                """)) {
            roles.setString(1, config.migratorUser());
            roles.setString(2, config.runtimeUser());
            roles.setString(3, config.observerUser());
            roles.execute();
        }
    }

    private static void provisionRolesAndSchemaOwner(Connection admin, Config config) throws SQLException {
        ensureRole(admin, config.jdbcUrl(), config.migratorUser(), config.migratorPassword());
        ensureRole(admin, config.jdbcUrl(), config.runtimeUser(), config.runtimePassword());
        ensureRole(admin, config.jdbcUrl(), config.observerUser(), config.observerPassword());

        bindGrantRoles(admin, config);
        try (Statement stmt = admin.createStatement()) {
            stmt.execute("""
                    DO $$
                    DECLARE
                        migrator_role text := pg_catalog.current_setting('mcpzap.migrator_role');
                    BEGIN
                        EXECUTE pg_catalog.format('ALTER SCHEMA public OWNER TO %I', migrator_role);
                        REVOKE ALL ON SCHEMA public FROM PUBLIC;
                        EXECUTE pg_catalog.format('GRANT USAGE, CREATE ON SCHEMA public TO %I', migrator_role);
                        EXECUTE pg_catalog.format('GRANT CONNECT ON DATABASE %I TO %I, %I, %I',
                            pg_catalog.current_database(), migrator_role,
                            pg_catalog.current_setting('mcpzap.runtime_role'),
                            pg_catalog.current_setting('mcpzap.observer_role'));
                    END
                    $$;
                    """);
        }
    }

    private static void ensureRole(Connection admin, String url, String roleName, String password) throws SQLException {
        try (PreparedStatement check = admin.prepareStatement("""
                SELECT rolcanlogin AND NOT (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls)
                FROM pg_catalog.pg_roles WHERE rolname = ?
                """)) {
            check.setString(1, roleName);
            try (var roles = check.executeQuery()) {
                if (roles.next()) {
                    if (!roles.getBoolean(1)) {
                        throw new IllegalStateException("Existing PostgreSQL role " + roleName
                                + " must be a least-privilege login without BYPASSRLS.");
                    }
                    try (Connection ignored = connectWithPassword(url, roleName, password)) {
                        return;
                    } catch (SQLException e) {
                        throw new IllegalStateException("Cannot verify existing PostgreSQL login " + roleName
                                + " (SQL state " + e.getSQLState() + "). Restore the original credentials.");
                    }
                }
            }
        }

        // Use bound parameters for both transaction-local settings. A concurrent creator
        // causes CREATE ROLE to fail safely and never changes an existing password.
        try (PreparedStatement settings = admin.prepareStatement(
                "SELECT set_config('mcpzap.bootstrap_role', ?, true), set_config('mcpzap.bootstrap_pass', ?, true)");
             Statement exec = admin.createStatement()) {
            settings.setString(1, roleName);
            settings.setString(2, password);
            settings.execute();
            exec.execute("""
                    DO $$
                    BEGIN
                        EXECUTE format(
                            'CREATE ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS PASSWORD %L',
                            current_setting('mcpzap.bootstrap_role'), current_setting('mcpzap.bootstrap_pass'));
                    END
                    $$;
                    """);
        }
    }

    private static void applyGrantsAndObservationBindings(Connection migrator,
                                                          Config config,
                                                          String zapInstanceId) throws SQLException {
        boolean previousAutoCommit = migrator.getAutoCommit();
        migrator.setAutoCommit(false);
        try {
            try (Statement stmt = migrator.createStatement()) {
                stmt.execute("LOCK TABLE public.scan_engine_observation_readers, public.scan_engine_observation_writers "
                        + "IN SHARE ROW EXCLUSIVE MODE");
                verifyExistingBinding(migrator, config, zapInstanceId);
                bindGrantRoles(migrator, config);
                stmt.execute("REVOKE ALL ON ALL TABLES IN SCHEMA public FROM PUBLIC");
                stmt.execute("""
                        DO $$
                        DECLARE
                            runtime_role text := pg_catalog.current_setting('mcpzap.runtime_role');
                            observer_role text := pg_catalog.current_setting('mcpzap.observer_role');
                        BEGIN
                            EXECUTE pg_catalog.format('GRANT USAGE ON SCHEMA public TO %I, %I', runtime_role, observer_role);
                            EXECUTE pg_catalog.format('GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
                                public.scan_jobs, public.scan_history_entries, public.jwt_token_revocation TO %I', runtime_role);
                            EXECUTE pg_catalog.format('GRANT SELECT ON TABLE
                                public.scan_engine_observations, public.mcp_zap_reports TO %I', runtime_role);
                            EXECUTE pg_catalog.format('GRANT SELECT, INSERT, DELETE ON TABLE
                                public.prepared_auth_sessions TO %I', runtime_role);
                            EXECUTE pg_catalog.format('GRANT SELECT,
                                INSERT (receipt_id, requester_id, workspace_id, definition_type, source_kind),
                                UPDATE (outcome, instance_id, session_id, updated_at)
                                ON TABLE public.api_import_receipts TO %I', runtime_role);
                            EXECUTE pg_catalog.format('GRANT SELECT, INSERT, UPDATE ON TABLE
                                public.scan_engine_observations TO %I', observer_role);
                            EXECUTE pg_catalog.format('GRANT EXECUTE ON FUNCTION
                                public.mcp_zap_consume_observation_probe(text, text, text, regclass),
                                public.mcp_zap_configure_reports(boolean, integer, bigint),
                                public.mcp_zap_purge_reports(), public.mcp_zap_take_report_warning() TO %I', runtime_role);
                            EXECUTE pg_catalog.format('GRANT EXECUTE ON FUNCTION public.mcp_zap_report_saving()
                                TO %I, %I', runtime_role, observer_role);
                            EXECUTE pg_catalog.format('GRANT EXECUTE ON FUNCTION
                                public.mcp_zap_publish_observation_probe(text, text, text),
                                public.mcp_zap_preserve_report(text, text, text, text, bytea, text) TO %I', observer_role);
                        END
                        $$;
                        """);
            }
            try (PreparedStatement readerStmt = migrator.prepareStatement(
                    "INSERT INTO public.scan_engine_observation_readers (reader_role) VALUES (?) ON CONFLICT DO NOTHING")) {
                readerStmt.setString(1, config.runtimeUser());
                readerStmt.executeUpdate();
            }
            if (zapInstanceId != null) {
                try (PreparedStatement writerStmt = migrator.prepareStatement(
                        "INSERT INTO public.scan_engine_observation_writers (writer_role, instance_id) VALUES (?, ?) "
                                + "ON CONFLICT (writer_role) DO NOTHING")) {
                    writerStmt.setString(1, config.observerUser());
                    writerStmt.setString(2, zapInstanceId);
                    if (writerStmt.executeUpdate() == 0
                            && !zapInstanceId.equals(writerInstance(migrator, config.observerUser()))) {
                        throw new SQLException("Observer login already belongs to another ZAP instance.");
                    }
                }
            }
            migrator.commit();
        } catch (SQLException | RuntimeException e) {
            migrator.rollback();
            throw e;
        } finally {
            migrator.setAutoCommit(previousAutoCommit);
        }
    }

    static String readCanonicalInstanceId(Path file) {
        try {
            Path normalized = file.toAbsolutePath().normalize();
            BasicFileAttributes attrs = Files.readAttributes(normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.isSymbolicLink()
                    || attrs.size() == 0 || attrs.size() > MAX_INSTANCE_ID_BYTES) {
                throw new IllegalArgumentException("Invalid ZAP instance ID file: " + normalized);
            }
            byte[] raw = Files.readAllBytes(normalized);
            String value = new String(raw, StandardCharsets.UTF_8);
            if (!UUID.fromString(value).toString().equals(value)) {
                throw new IllegalArgumentException("ZAP instance ID must be a canonical lowercase UUID: " + normalized);
            }
            return value;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read ZAP instance ID file: " + file, e);
        }
    }

    private static void validateRole(String role, String envName) {
        if (role == null || !SAFE_PG_IDENTIFIER.matcher(role).matches()) {
            throw new IllegalArgumentException(envName + " must be a valid lowercase PostgreSQL identifier");
        }
    }

    private static void requirePassword(String password, String envName) {
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException(envName + " must be set and non-blank");
        }
    }

    private static String defaultIfBlank(String value, String fallback) {
        String trimmed = trimToNull(value);
        return trimmed == null ? fallback : trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
