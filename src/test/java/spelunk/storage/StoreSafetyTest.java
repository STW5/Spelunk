package spelunk.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import spelunk.analysis.Analysis;

class StoreSafetyTest {

    @TempDir
    Path dir;

    private final Store store = new Store();

    // ---------------------------------------------------------------- foreign databases

    @Test
    void refusesForeignDatabasesBeforeAnyDdlAndKeepsTheirData() throws Exception {
        Path app = dir.resolve("app.db");
        exec(app, "CREATE TABLE meta (key TEXT, value TEXT)", "INSERT INTO meta VALUES ('owner', 'billing')",
                "CREATE TABLE calls (id INTEGER, who TEXT)", "INSERT INTO calls VALUES (1, 'customer row')");
        // Looks like an unmarked Spelunk store, but carries a table Spelunk never creates.
        Path lookalike = dir.resolve("lookalike.db");
        exec(lookalike, "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT)",
                "INSERT INTO meta VALUES ('schema_version', '1')", "CREATE TABLE invoices (id INTEGER)",
                "INSERT INTO invoices VALUES (42)");
        Path text = dir.resolve("notes.db");
        Files.writeString(text, "plain text, not SQLite");

        List<String> saveErrors = new ArrayList<>();
        for (Path db : List.of(app, lookalike, text)) {
            Snapshot before = snapshot(db);
            IOException saveError = assertThrows(IOException.class, () -> store.save(db, report("A", 3), Map.of()));
            assertTrue(saveError.getMessage().contains(db.toString()), saveError.getMessage());
            saveErrors.add(saveError.getMessage());
            assertThrows(IOException.class, () -> store.load(db));
            assertThrows(IOException.class, () -> store.meta(db));
            assertThrows(IOException.class, () -> store.scanId(db));
            assertThrows(IOException.class, () -> store.usage(db));
            assertThrows(IOException.class, () -> store.usageSummary(db));
            assertThrows(IOException.class, () -> store.recordUsage(db, "u", "c", "1", "t", 0, false));
            assertEquals(before, snapshot(db), "foreign file modified: " + db);
        }
        assertTrue(saveErrors.get(0).contains("refusing to overwrite " + app
                + ": not a Spelunk analysis store (tables [calls, meta])"), saveErrors.get(0));
        assertTrue(saveErrors.get(1).contains("tables [invoices, meta]"), saveErrors.get(1));
        assertEquals(List.of("calls", "meta"), tables(app));
        assertEquals("customer row", single(app, "SELECT who FROM calls"));
        assertEquals(List.of("invoices", "meta"), tables(lookalike));
    }

    @Test
    void refusesNewerSchemaAndReservedMetadataButUpgradesLegacyStores() throws Exception {
        Path db = dir.resolve("s.db");
        store.save(db, report("A", 2), Map.of("root", "/demo"));

        exec(db, "UPDATE meta SET value = '3' WHERE key = 'schema_version'");
        Snapshot newer = snapshot(db);
        IOException refused = assertThrows(IOException.class, () -> store.save(db, report("B", 2), Map.of()));
        assertTrue(refused.getMessage().contains("schema version 3 is not supported"), refused.getMessage());
        IOException unreadable = assertThrows(IOException.class, () -> store.load(db));
        assertTrue(unreadable.getMessage().endsWith("has schema version 3, expected 2; re-run scan"),
                unreadable.getMessage());
        assertThrows(IOException.class, () -> store.recordUsage(db, "u", "c", "1", "t", 0, false));
        assertEquals(newer, snapshot(db));

        for (String reserved : List.of("store_format", "schema_version", "scan_id")) {
            Path fresh = dir.resolve(reserved + ".db");
            assertThrows(IllegalArgumentException.class,
                    () -> store.save(fresh, report("A", 1), Map.of(reserved, "spoofed")));
            assertFalse(Files.exists(fresh), "reserved key must be rejected before the file is created");
        }

        // A store written before the format marker (schema version 1) is recognised and upgraded by a rescan.
        Path legacy = dir.resolve("legacy.db");
        store.save(legacy, report("A", 2), Map.of());
        store.recordUsage(legacy, "u", "claude-code", "1.0", "get_api_flow", 2, false);
        exec(legacy, "DELETE FROM meta WHERE key IN ('store_format', 'scan_id')",
                "UPDATE meta SET value = '1' WHERE key = 'schema_version'");
        IOException stale = assertThrows(IOException.class, () -> store.load(legacy));
        assertTrue(stale.getMessage().endsWith("has schema version 1, expected 2; re-run scan"), stale.getMessage());
        assertEquals(1, store.usage(legacy).size());
        store.save(legacy, report("B", 1), Map.of());
        assertEquals(report("B", 1), store.load(legacy));
        assertEquals(1, store.usage(legacy).size());
        assertEquals(Store.STORE_FORMAT, store.meta(legacy).get("store_format"));
    }

    // ---------------------------------------------------------------- rescans and usage

    @Test
    void rescanReplacesGraphKeepsUsageAndChangesScanId() throws Exception {
        Path db = dir.resolve("nested/s.db");
        store.save(db, report("A", 3), Map.of("root", "/demo"));
        String firstScan = store.scanId(db);
        store.recordUsage(db, "u1", "claude-code", "1.0", "get_api_flow", 3, false);
        store.recordUsage(db, "u1", "claude-code", "1.0", "get_api_flow", 0, true);

        store.save(db, report("B", 1), Map.of("root", "/demo"));

        assertEquals(report("B", 1), store.load(db));
        assertNotEquals(firstScan, store.scanId(db));
        assertEquals("/demo", store.meta(db).get("root"));
        assertEquals(String.valueOf(Store.SCHEMA_VERSION), store.meta(db).get("schema_version"));
        assertEquals(List.of(new Store.UsageSummary("u1", "claude-code", "1.0", "get_api_flow", 2, 3, 1)),
                store.usageSummary(db));
    }

    @Test
    void readsAndUsageQueriesNeverModifyOrCreateFiles() throws Exception {
        Path db = dir.resolve("s.db");
        store.save(db, report("A", 3), Map.of());
        store.recordUsage(db, "u", "c", "1", "t", 3, false);
        Snapshot before = snapshot(db);
        store.load(db);
        store.meta(db);
        store.scanId(db);
        assertEquals(1, store.usage(db).size());
        assertEquals(1, store.usageSummary(db).size());
        assertEquals(before, snapshot(db));

        // A recognised store without a usage table stays without one after usage reads.
        exec(db, "DROP TABLE mcp_usage");
        Snapshot withoutUsage = snapshot(db);
        assertEquals(List.of(), store.usage(db));
        assertEquals(List.of(), store.usageSummary(db));
        assertEquals(withoutUsage, snapshot(db));
        assertFalse(tables(db).contains("mcp_usage"));

        Path missing = dir.resolve("missing.db");
        assertEquals(List.of(), store.usage(missing));
        assertEquals(List.of(), store.usageSummary(missing));
        IOException notScanned = assertThrows(IOException.class, () -> store.load(missing));
        assertTrue(notScanned.getMessage().startsWith("no analysis store at "), notScanned.getMessage());
        assertThrows(IOException.class, () -> store.meta(missing));
        assertThrows(IOException.class, () -> store.scanId(missing));
        assertFalse(Files.exists(missing));
    }

    @Test
    void recordUsageNeverCreatesOrTouchesUnknownDatabases() throws Exception {
        Path missing = dir.resolve("typo.db");
        assertThrows(IOException.class, () -> store.recordUsage(missing, "u", "c", "1", "t", 0, false));
        assertFalse(Files.exists(missing));

        Path empty = Files.createFile(dir.resolve("empty.db"));
        IOException e = assertThrows(IOException.class,
                () -> store.recordUsage(empty, "u", "c", "1", "t", 0, false));
        assertTrue(e.getMessage().startsWith("no analysis store at "), e.getMessage());
        assertEquals(0, Files.size(empty));
        assertEquals(List.of(), siblings());
    }

    // ---------------------------------------------------------------- concurrency

    @Test
    void concurrentLoadsAlwaysSeeOneCompleteScan() throws Exception {
        Path db = dir.resolve("s.db");
        int rows = 3000;
        store.save(db, report("A", rows), Map.of());
        AtomicBoolean stop = new AtomicBoolean();
        ExecutorService writer = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> saves = writer.submit(() -> {
                int n = 0;
                while (!stop.get()) {
                    store.save(db, report(n % 2 == 0 ? "B" : "A", rows), Map.of());
                    n++;
                }
                return n;
            });
            int loads = 0;
            List<String> torn = new ArrayList<>();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < deadline) {
                Analysis.Report r = store.load(db);
                String routeTag = r.routes().get(0).methodId().substring(0, 1);
                boolean consistent = r.routes().size() == rows && r.calls().size() == rows && r.sql().size() == 1
                        && r.diagnostics().size() == 1
                        && r.calls().stream().allMatch(c -> c.callerId().startsWith(routeTag))
                        && r.sql().get(0).id().startsWith(routeTag)
                        && r.diagnostics().get(0).startsWith(routeTag);
                if (!consistent) {
                    torn.add("load " + loads + ": routes=" + r.routes().size() + " calls=" + r.calls().size());
                }
                loads++;
            }
            stop.set(true);
            int completedSaves = saves.get(30, TimeUnit.SECONDS);
            assertTrue(completedSaves >= 2, "writer must overlap the reads; saves=" + completedSaves);
            assertTrue(loads >= 5, "loads=" + loads);
            assertEquals(List.of(), torn, completedSaves + " saves overlapped " + loads + " loads");
        } finally {
            stop.set(true);
            writer.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- fixtures

    @Test
    void verificationCanOnlyReplaceTheExactExtractionUnderTheSameScan() throws IOException {
        Path db = dir.resolve("rules.db");
        Analysis.Report report = report("rules", 3);
        Analysis.Route route = report.routes().get(0);
        store.save(db, report, Map.of());
        String scan = store.scanId(db);

        store.saveRules(db, scan, route, "extracted");
        store.replaceRules(db, scan, route, "extracted", "verified");
        assertEquals("verified", store.loadRules(db, scan, List.of(route)).get(route));

        store.saveRules(db, scan, route, "new extraction");
        assertThrows(IOException.class, () -> store.replaceRules(db, scan, route, "verified", "stale"));
        assertEquals("new extraction", store.loadRules(db, scan, List.of(route)).get(route));

        store.save(db, report, Map.of());
        assertThrows(IOException.class, () -> store.replaceRules(db, scan, route, "new extraction", "stale"));
        assertTrue(store.loadRules(db, store.scanId(db), List.of(route)).isEmpty());
    }

    private static Analysis.Report report(String tag, int n) {
        List<Analysis.Route> routes = new ArrayList<>();
        List<Analysis.Call> calls = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            routes.add(new Analysis.Route("GET", "/" + tag + i, tag + ".Controller#m" + i + "()",
                    new Analysis.Location("src/" + tag + ".java", i + 1)));
            calls.add(new Analysis.Call(tag + ".Controller#m" + i + "()", tag + ".Mapper#find()",
                    new Analysis.Location("src/" + tag + ".java", i + 1)));
        }
        List<Analysis.Sql> sql = List.of(new Analysis.Sql(tag + ".Mapper.find", "SELECT", "SELECT * FROM T_" + tag,
                new Analysis.Location("src/" + tag + ".xml", 3), List.of(new Analysis.TableAccess("T_" + tag, "READ"))));
        return new Analysis.Report(routes, calls, sql, List.of(tag + " diagnostic"));
    }

    private record Snapshot(String bytes, List<String> files) {}

    private Snapshot snapshot(Path db) throws IOException {
        byte[] content = Files.readAllBytes(db);
        return new Snapshot(java.util.HexFormat.of().formatHex(sha256(content)), siblings());
    }

    private static byte[] sha256(byte[] content) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(content);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Files next to the databases, to catch stray -journal/-wal files or newly created databases. */
    private List<String> siblings() throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.contains("-")).sorted().toList();
        }
    }

    private static void exec(Path db, String... sql) throws SQLException {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement st = c.createStatement()) {
            for (String s : sql) {
                st.execute(s);
            }
        }
    }

    private static List<String> tables(Path db) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'"
                     + " AND name NOT LIKE 'sqlite!_%' ESCAPE '!' ORDER BY name")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    private static String single(Path db, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }
}
