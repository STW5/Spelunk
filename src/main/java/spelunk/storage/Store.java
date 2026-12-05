package spelunk.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteOpenMode;
import spelunk.analysis.Analysis;

/**
 * Local SQLite store for an {@link Analysis.Report} plus the MCP usage log.
 *
 * <p><b>Identification.</b> A store is recognised by {@code meta.store_format = 'spelunk-analysis'}
 * plus a {@code schema_version}. Stores written before the marker existed are recognised only when
 * {@code meta} has a {@code schema_version} and every user table is a Spelunk table. Anything else
 * is a foreign database: {@link #save} refuses it before running any DDL, and no read or usage call
 * modifies it.
 *
 * <p><b>Transactions.</b> {@link #save} and {@link #recordUsage} hold the write lock
 * ({@code BEGIN IMMEDIATE}) from the identification check to commit. {@link #load}, {@link #meta},
 * {@link #scanId} and the usage reads use read-only connections and one read transaction, so the
 * check and every query see the same committed scan.
 *
 * <p><b>Contents.</b> Graph tables are replaced wholesale on every save; row order is persisted in an
 * {@code ord} column so {@link #load} returns a report equal to the one saved. The usage log survives
 * re-scans. It records who called which tool and how many results came back, never the tool
 * arguments. Each save gets a fresh {@code scan_id}. Stateless; every call opens its own connection.
 */
@Component
public class Store {

    /** Version 2 adds the {@code store_format} marker; the table layout is unchanged from version 1. */
    public static final int SCHEMA_VERSION = 2;
    /** Value of {@code meta.store_format} that identifies a Spelunk analysis store. */
    public static final String STORE_FORMAT = "spelunk-analysis";

    /** One MCP tool invocation. No arguments are stored by design. */
    public record Usage(String at, String localUser, String clientName, String clientVersion,
                        String tool, int resultCount, boolean error) {}

    /** Aggregated usage per caller identity and tool. */
    public record UsageSummary(String localUser, String clientName, String clientVersion,
                               String tool, int calls, int results, int errors) {}

    private static final int BUSY_TIMEOUT_MS = 5000;
    private static final Set<String> RESERVED_META = Set.of("store_format", "schema_version", "scan_id");

    private static final String[] GRAPH_DDL = {
        "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT)",
        "CREATE TABLE routes (ord INTEGER PRIMARY KEY, http_method TEXT, path TEXT, method_id TEXT,"
            + " file TEXT, line INTEGER)",
        "CREATE TABLE calls (ord INTEGER PRIMARY KEY, caller_id TEXT, callee_id TEXT, file TEXT, line INTEGER)",
        "CREATE TABLE sql_statements (ord INTEGER PRIMARY KEY, id TEXT, operation TEXT, text TEXT,"
            + " file TEXT, line INTEGER)",
        "CREATE TABLE sql_tables (sql_ord INTEGER NOT NULL, ord INTEGER NOT NULL, table_name TEXT, access TEXT,"
            + " PRIMARY KEY (sql_ord, ord))",
        "CREATE TABLE diagnostics (ord INTEGER PRIMARY KEY, message TEXT)",
        "CREATE INDEX calls_caller ON calls(caller_id)",
        "CREATE INDEX calls_callee ON calls(callee_id)",
        "CREATE INDEX sql_id ON sql_statements(id)",
        "CREATE INDEX sql_tables_name ON sql_tables(table_name)",
    };
    private static final String RULES_TABLE = "business_rules";
    private static final String RUNS_TABLE = "runtime_runs";
    private static final String[] GRAPH_TABLES =
            {"meta", "routes", "calls", "sql_statements", "sql_tables", "diagnostics", RULES_TABLE, RUNS_TABLE};
    private static final String USAGE_TABLE = "mcp_usage";
    private static final Set<String> KNOWN_TABLES =
            Set.of("meta", "routes", "calls", "sql_statements", "sql_tables", "diagnostics",
                    USAGE_TABLE, RULES_TABLE, RUNS_TABLE);

    private static final String USAGE_DDL = "CREATE TABLE IF NOT EXISTS mcp_usage ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, at TEXT NOT NULL, local_user TEXT, client_name TEXT,"
            + " client_version TEXT, tool TEXT NOT NULL, result_count INTEGER NOT NULL, error INTEGER NOT NULL)";
    private static final String ROUTE_PAYLOAD_DDL = """
            CREATE TABLE IF NOT EXISTS %s (
                scan_id TEXT NOT NULL, http_method TEXT NOT NULL, path TEXT NOT NULL,
                method_id TEXT NOT NULL, payload TEXT NOT NULL,
                PRIMARY KEY (scan_id, http_method, path, method_id)
            )
            """;

    // ---------------------------------------------------------------- graph

    /**
     * Replaces the stored graph with {@code report} and keeps the usage log. {@code meta} entries are stored
     * verbatim; the reserved keys {@code store_format}, {@code schema_version} and {@code scan_id} are
     * rejected. A foreign database, or a store from a newer schema, is refused without being modified.
     */
    public void save(Path db, Analysis.Report report, Map<String, String> meta) throws IOException {
        Map<String, String> userMeta = meta == null ? Map.of() : meta;
        for (String key : userMeta.keySet()) {
            if (key == null || RESERVED_META.contains(key)) {
                throw new IllegalArgumentException("meta key '" + key + "' is reserved by the store");
            }
        }
        Path parent = db.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (Connection c = connect(db, Access.CREATE)) {
            c.setAutoCommit(false); // BEGIN IMMEDIATE: the write lock is held from identification to commit
            try {
                StoreInfo info = inspect(c);
                if (info.kind() == Kind.FOREIGN) {
                    throw new IOException("refusing to overwrite " + db + ": not a Spelunk analysis store (tables "
                            + info.tables() + "); choose another --db path");
                }
                if (info.kind() == Kind.SPELUNK && !info.writableBy(SCHEMA_VERSION)) {
                    throw new IOException("refusing to overwrite " + db + ": " + info.describeVersion()
                            + " is not supported by this Spelunk (schema version " + SCHEMA_VERSION + ")");
                }
                try (Statement st = c.createStatement()) {
                    for (String t : GRAPH_TABLES) {
                        st.execute("DROP TABLE IF EXISTS " + t);
                    }
                    for (String ddl : GRAPH_DDL) {
                        st.execute(ddl);
                    }
                    st.execute(USAGE_DDL);
                }
                Map<String, String> allMeta = new LinkedHashMap<>(userMeta);
                allMeta.put("store_format", STORE_FORMAT);
                allMeta.put("schema_version", Integer.toString(SCHEMA_VERSION));
                allMeta.put("scan_id", UUID.randomUUID().toString());
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO meta (key, value) VALUES (?, ?)")) {
                    for (Map.Entry<String, String> e : allMeta.entrySet()) {
                        ps.setString(1, e.getKey());
                        ps.setString(2, e.getValue());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                insertRoutes(c, nullSafe(report.routes()));
                insertCalls(c, nullSafe(report.calls()));
                insertSql(c, nullSafe(report.sql()));
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO diagnostics (ord, message) VALUES (?, ?)")) {
                    int ord = 0;
                    for (String d : nullSafe(report.diagnostics())) {
                        ps.setInt(1, ord++);
                        ps.setString(2, d);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                c.commit();
            } catch (IOException | SQLException | RuntimeException e) {
                rollbackQuietly(c);
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("failed to save analysis to " + db + ": " + e.getMessage(), e);
        }
    }

    /** Loads the stored graph from one consistent snapshot. Fails with a readable message if {@code db} was never scanned. */
    public Analysis.Report load(Path db) throws IOException {
        return readCurrent(db, "load analysis from", c -> {
            List<Analysis.Route> routes = new ArrayList<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT http_method, path, method_id, file, line FROM routes ORDER BY ord")) {
                while (rs.next()) {
                    routes.add(new Analysis.Route(rs.getString(1), rs.getString(2), rs.getString(3), location(rs, 4)));
                }
            }
            List<Analysis.Call> calls = new ArrayList<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT caller_id, callee_id, file, line FROM calls ORDER BY ord")) {
                while (rs.next()) {
                    calls.add(new Analysis.Call(rs.getString(1), rs.getString(2), location(rs, 3)));
                }
            }
            Map<Integer, List<Analysis.TableAccess>> tables = new LinkedHashMap<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT sql_ord, table_name, access FROM sql_tables ORDER BY sql_ord, ord")) {
                while (rs.next()) {
                    tables.computeIfAbsent(rs.getInt(1), k -> new ArrayList<>())
                            .add(new Analysis.TableAccess(rs.getString(2), rs.getString(3)));
                }
            }
            List<Analysis.Sql> sql = new ArrayList<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT ord, id, operation, text, file, line FROM sql_statements ORDER BY ord")) {
                while (rs.next()) {
                    List<Analysis.TableAccess> t = tables.getOrDefault(rs.getInt(1), List.of());
                    sql.add(new Analysis.Sql(rs.getString(2), rs.getString(3), rs.getString(4), location(rs, 5), t));
                }
            }
            List<String> diagnostics = new ArrayList<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT message FROM diagnostics ORDER BY ord")) {
                while (rs.next()) {
                    diagnostics.add(rs.getString(1));
                }
            }
            return new Analysis.Report(routes, calls, sql, diagnostics);
        });
    }

    /** Stored scan metadata (store format, schema version, scan id, analyzed root, tool version...). */
    public Map<String, String> meta(Path db) throws IOException {
        return readCurrent(db, "read metadata from", Store::readMeta);
    }

    /** Identifier that changes on every {@link #save}; lets readers cache a loaded graph cheaply. */
    public String scanId(Path db) throws IOException {
        String id = readCurrent(db, "read scan id from", Store::readMeta).get("scan_id");
        if (id == null) {
            throw new IOException(db + " has no scan_id; re-run scan");
        }
        return id;
    }

    /** Stores one extraction against the scan that supplied its source. */
    public void saveRules(Path db, String expectedScan, Analysis.Route route, String payload) throws IOException {
        saveRoutePayload(db, expectedScan, route, RULES_TABLE, payload);
    }

    /** Saves the latest observation for the exact route and scan. */
    public void saveRun(Path db, String expectedScan, Analysis.Route route, String payload) throws IOException {
        saveRoutePayload(db, expectedScan, route, RUNS_TABLE, payload);
    }

    private void saveRoutePayload(Path db, String expectedScan, Analysis.Route route, String table, String payload)
            throws IOException {
        writeForScan(db, expectedScan, c -> {
            try (Statement st = c.createStatement()) {
                st.execute(ROUTE_PAYLOAD_DDL.formatted(table));
            }
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO %s (scan_id, http_method, path, method_id, payload)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (scan_id, http_method, path, method_id)
                    DO UPDATE SET payload = excluded.payload
                    """.formatted(table))) {
                bindRuleRoute(ps, 1, expectedScan, route);
                ps.setString(5, payload);
                ps.executeUpdate();
            }
        });
    }

    /** Keeps a verification tied to the exact extraction that was compared. */
    public void replaceRules(Path db, String expectedScan, Analysis.Route route, String previous, String payload)
            throws IOException {
        writeForScan(db, expectedScan, c -> {
            try (PreparedStatement ps = c.prepareStatement("""
                    UPDATE business_rules SET payload = ?
                    WHERE scan_id = ? AND http_method = ? AND path = ? AND method_id = ? AND payload = ?
                    """)) {
                ps.setString(1, payload);
                bindRuleRoute(ps, 2, expectedScan, route);
                ps.setString(6, previous);
                if (ps.executeUpdate() != 1) {
                    throw new IOException("extraction changed while verifying rules; reload the current rules");
                }
            }
        });
    }

    @FunctionalInterface
    private interface ScanWrite {
        void run(Connection connection) throws SQLException, IOException;
    }

    private void writeForScan(Path db, String expectedScan, ScanWrite update) throws IOException {
        if (!Files.isRegularFile(db)) {
            throw new IOException(noStore(db));
        }
        try (Connection c = connect(db, Access.READ_WRITE)) {
            c.setAutoCommit(false);
            try {
                requireCurrent(c, db);
                requireScan(c, expectedScan);
                update.run(c);
                c.commit();
            } catch (IOException | SQLException | RuntimeException e) {
                rollbackQuietly(c);
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("failed to save data for the current scan in " + db + ": " + e.getMessage(), e);
        }
    }

    public Map<Analysis.Route, String> loadRules(Path db, String expectedScan, List<Analysis.Route> routes) throws IOException {
        return loadRoutePayloads(db, expectedScan, routes, RULES_TABLE);
    }

    public Map<Analysis.Route, String> loadRuns(Path db, String expectedScan, List<Analysis.Route> routes)
            throws IOException {
        return loadRoutePayloads(db, expectedScan, routes, RUNS_TABLE);
    }

    private Map<Analysis.Route, String> loadRoutePayloads(Path db, String expectedScan, List<Analysis.Route> routes,
                                                           String table) throws IOException {
        if (!Files.isRegularFile(db)) {
            throw new IOException(noStore(db));
        }
        return readTransaction(db, "load scan data from", c -> {
            StoreInfo info = requireCurrent(c, db);
            requireScan(c, expectedScan);
            Map<Analysis.Route, String> out = new LinkedHashMap<>();
            if (info.tables().contains(table)) {
                try (PreparedStatement ps = c.prepareStatement("""
                        SELECT payload FROM %s
                        WHERE scan_id = ? AND http_method = ? AND path = ? AND method_id = ?
                        """.formatted(table))) {
                    for (Analysis.Route route : routes) {
                        bindRuleRoute(ps, 1, expectedScan, route);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                out.put(route, rs.getString(1));
                            }
                        }
                    }
                }
            }
            return out;
        });
    }

    private static void bindRuleRoute(PreparedStatement ps, int first, String scan, Analysis.Route route)
            throws SQLException {
        ps.setString(first, scan);
        ps.setString(first + 1, route.httpMethod());
        ps.setString(first + 2, route.path());
        ps.setString(first + 3, route.methodId());
    }

    private static void requireScan(Connection c, String expected) throws SQLException, IOException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT value FROM meta WHERE key = 'scan_id'")) {
            if (!rs.next() || !expected.equals(rs.getString(1))) {
                throw new IOException("analysis changed during the operation; retry against the current scan");
            }
        }
    }

    // ---------------------------------------------------------------- usage log

    /**
     * Appends one usage row to an existing Spelunk store. Arguments are deliberately not accepted. Never
     * creates a database file and never writes to a foreign database.
     */
    public void recordUsage(Path db, String localUser, String clientName, String clientVersion,
                                   String tool, int resultCount, boolean error) throws IOException {
        if (!Files.isRegularFile(db)) {
            throw new IOException(noStore(db));
        }
        try (Connection c = connect(db, Access.READ_WRITE)) {
            c.setAutoCommit(false); // BEGIN IMMEDIATE
            try {
                StoreInfo info = inspect(c);
                if (info.kind() != Kind.SPELUNK) {
                    throw new IOException(info.kind() == Kind.EMPTY ? noStore(db) : notAStore(db));
                }
                if (!info.writableBy(SCHEMA_VERSION)) {
                    throw new IOException(db + " has " + info.describeVersion() + "; usage not recorded");
                }
                if (!info.tables().contains(USAGE_TABLE)) {
                    try (Statement st = c.createStatement()) {
                        st.execute(USAGE_DDL); // only a recognised store scanned before the usage log existed
                    }
                }
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO mcp_usage"
                        + " (at, local_user, client_name, client_version, tool, result_count, error) VALUES (?,?,?,?,?,?,?)")) {
                    ps.setString(1, Instant.now().toString());
                    ps.setString(2, localUser);
                    ps.setString(3, clientName);
                    ps.setString(4, clientVersion);
                    ps.setString(5, tool);
                    ps.setInt(6, resultCount);
                    ps.setInt(7, error ? 1 : 0);
                    ps.executeUpdate();
                }
                c.commit();
            } catch (IOException | SQLException | RuntimeException e) {
                rollbackQuietly(c);
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("failed to record MCP usage in " + db + ": " + e.getMessage(), e);
        }
    }

    /** Usage rows in insertion order; empty when {@code db} does not exist or has no usage yet. Read-only. */
    public List<Usage> usage(Path db) throws IOException {
        return readUsage(db, "read MCP usage from", c -> {
            List<Usage> out = new ArrayList<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT at, local_user, client_name, client_version, tool,"
                         + " result_count, error FROM mcp_usage ORDER BY id")) {
                while (rs.next()) {
                    out.add(new Usage(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getInt(6), rs.getInt(7) != 0));
                }
            }
            return out;
        });
    }

    /** Usage aggregated per caller identity and tool; empty when {@code db} does not exist. Read-only. */
    public List<UsageSummary> usageSummary(Path db) throws IOException {
        return readUsage(db, "summarize MCP usage in", c -> {
            List<UsageSummary> out = new ArrayList<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT local_user, client_name, client_version, tool, COUNT(*),"
                         + " SUM(result_count), SUM(error) FROM mcp_usage"
                         + " GROUP BY local_user, client_name, client_version, tool"
                         + " ORDER BY local_user, client_name, client_version, tool")) {
                while (rs.next()) {
                    out.add(new UsageSummary(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getInt(5), rs.getInt(6), rs.getInt(7)));
                }
            }
            return out;
        });
    }

    // ---------------------------------------------------------------- identification

    private enum Kind { EMPTY, SPELUNK, FOREIGN }

    /** What a database file holds; {@code version} is null when the stored schema_version is unreadable. */
    private record StoreInfo(Kind kind, Integer version, List<String> tables) {
        boolean writableBy(int current) {
            return version != null && version >= 1 && version <= current;
        }

        String describeVersion() {
            return version == null ? "an unreadable schema_version" : "schema version " + version;
        }
    }

    private static StoreInfo inspect(Connection c) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'"
                     + " AND name NOT LIKE 'sqlite!_%' ESCAPE '!' ORDER BY name")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        if (tables.isEmpty()) {
            return new StoreInfo(Kind.EMPTY, null, List.of());
        }
        if (!tables.contains("meta")) {
            return new StoreInfo(Kind.FOREIGN, null, tables);
        }
        Map<String, String> marker = new LinkedHashMap<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT key, value FROM meta WHERE key IN ('store_format', 'schema_version')")) {
            while (rs.next()) {
                marker.put(rs.getString(1), rs.getString(2));
            }
        } catch (SQLException e) {
            return new StoreInfo(Kind.FOREIGN, null, tables); // a 'meta' table with some other layout
        }
        boolean marked = STORE_FORMAT.equals(marker.get("store_format"));
        boolean legacy = !marker.containsKey("store_format") && marker.containsKey("schema_version")
                && KNOWN_TABLES.containsAll(tables);
        if (!marked && !legacy) {
            return new StoreInfo(Kind.FOREIGN, null, tables);
        }
        Integer version;
        try {
            version = Integer.valueOf(String.valueOf(marker.get("schema_version")).trim());
        } catch (NumberFormatException e) {
            version = null;
        }
        return new StoreInfo(Kind.SPELUNK, version, tables);
    }

    // ---------------------------------------------------------------- internals

    @FunctionalInterface
    private interface SqlRead<T> {
        T apply(Connection c) throws SQLException, IOException;
    }

    /** Runs {@code body} in one read-only transaction after checking that {@code db} is a current store. */
    private static <T> T readCurrent(Path db, String what, SqlRead<T> body) throws IOException {
        if (!Files.isRegularFile(db)) {
            throw new IOException(noStore(db));
        }
        return readTransaction(db, what, c -> {
            requireCurrent(c, db);
            return body.apply(c);
        });
    }

    private static StoreInfo requireCurrent(Connection c, Path db) throws SQLException, IOException {
        StoreInfo info = inspect(c);
        if (info.kind() == Kind.EMPTY) {
            throw new IOException(noStore(db));
        }
        if (info.kind() == Kind.FOREIGN) {
            throw new IOException(notAStore(db));
        }
        if (info.version() == null || info.version() != SCHEMA_VERSION) {
            throw new IOException(db + " has " + info.describeVersion() + ", expected " + SCHEMA_VERSION
                    + "; re-run scan");
        }
        return info;
    }

    /** Usage reads accept any recognised store (the log outlives re-scans) and never write. */
    private static <T> List<T> readUsage(Path db, String what, SqlRead<List<T>> body) throws IOException {
        if (!Files.isRegularFile(db)) {
            return new ArrayList<>();
        }
        return readTransaction(db, what, c -> {
            StoreInfo info = inspect(c);
            if (info.kind() == Kind.FOREIGN) {
                throw new IOException(notAStore(db));
            }
            if (!info.tables().contains(USAGE_TABLE)) {
                return new ArrayList<>();
            }
            return body.apply(c);
        });
    }

    private static <T> T readTransaction(Path db, String what, SqlRead<T> body) throws IOException {
        try (Connection c = connect(db, Access.READ_ONLY)) {
            c.setAutoCommit(false); // one deferred read transaction: every query sees the same commit
            try {
                T result = body.apply(c);
                c.commit();
                return result;
            } catch (IOException | SQLException | RuntimeException e) {
                rollbackQuietly(c);
                throw e;
            }
        } catch (SQLException e) {
            throw new IOException("failed to " + what + " " + db + ": " + e.getMessage(), e);
        }
    }

    private static Map<String, String> readMeta(Connection c) throws SQLException {
        Map<String, String> out = new LinkedHashMap<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT key, value FROM meta ORDER BY key")) {
            while (rs.next()) {
                out.put(rs.getString(1), rs.getString(2));
            }
        }
        return out;
    }

    private enum Access { CREATE, READ_WRITE, READ_ONLY }

    private static Connection connect(Path db, Access access) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setBusyTimeout(BUSY_TIMEOUT_MS);
        switch (access) {
            case CREATE -> config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
            case READ_WRITE -> {
                config.resetOpenMode(SQLiteOpenMode.CREATE);
                config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
            }
            case READ_ONLY -> {
                config.setReadOnly(true);
                config.resetOpenMode(SQLiteOpenMode.CREATE);
            }
        }
        return config.createConnection("jdbc:sqlite:" + db.toAbsolutePath());
    }

    private static void rollbackQuietly(Connection c) {
        try {
            c.rollback();
        } catch (SQLException ignored) {
            // the original failure is the one worth reporting
        }
    }

    private static String noStore(Path db) {
        return "no analysis store at " + db + "; run `spelunk scan <root> --db " + db + "` first";
    }

    private static String notAStore(Path db) {
        return db + " is not a Spelunk analysis store; refusing to use it";
    }

    private static void insertRoutes(Connection c, List<Analysis.Route> routes) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO routes (ord, http_method, path, method_id, file, line) VALUES (?,?,?,?,?,?)")) {
            int ord = 0;
            for (Analysis.Route r : routes) {
                ps.setInt(1, ord++);
                ps.setString(2, r.httpMethod());
                ps.setString(3, r.path());
                ps.setString(4, r.methodId());
                bindLocation(ps, 5, r.location());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static void insertCalls(Connection c, List<Analysis.Call> calls) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO calls (ord, caller_id, callee_id, file, line) VALUES (?,?,?,?,?)")) {
            int ord = 0;
            for (Analysis.Call call : calls) {
                ps.setInt(1, ord++);
                ps.setString(2, call.callerId());
                ps.setString(3, call.calleeId());
                bindLocation(ps, 4, call.location());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static void insertSql(Connection c, List<Analysis.Sql> sqls) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO sql_statements (ord, id, operation, text, file, line) VALUES (?,?,?,?,?,?)");
             PreparedStatement pt = c.prepareStatement(
                "INSERT INTO sql_tables (sql_ord, ord, table_name, access) VALUES (?,?,?,?)")) {
            int ord = 0;
            for (Analysis.Sql s : sqls) {
                int sqlOrd = ord++;
                ps.setInt(1, sqlOrd);
                ps.setString(2, s.id());
                ps.setString(3, s.operation());
                ps.setString(4, s.text());
                bindLocation(ps, 5, s.location());
                ps.addBatch();
                int tOrd = 0;
                for (Analysis.TableAccess t : nullSafe(s.tables())) {
                    pt.setInt(1, sqlOrd);
                    pt.setInt(2, tOrd++);
                    pt.setString(3, t.table());
                    pt.setString(4, t.access());
                    pt.addBatch();
                }
            }
            ps.executeBatch();
            pt.executeBatch();
        }
    }

    private static void bindLocation(PreparedStatement ps, int index, Analysis.Location loc) throws SQLException {
        if (loc == null) {
            ps.setNull(index, Types.VARCHAR);
            ps.setNull(index + 1, Types.INTEGER);
        } else {
            ps.setString(index, loc.file());
            ps.setInt(index + 1, loc.line());
        }
    }

    private static Analysis.Location location(ResultSet rs, int index) throws SQLException {
        String file = rs.getString(index);
        int line = rs.getInt(index + 1);
        boolean noLine = rs.wasNull();
        if (file == null && noLine) {
            return null;
        }
        return new Analysis.Location(file, line);
    }

    private static <T> List<T> nullSafe(List<T> list) {
        return list == null ? List.of() : list;
    }
}
