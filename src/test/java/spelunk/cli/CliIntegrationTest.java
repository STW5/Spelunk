package spelunk.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static spelunk.testing.AppFixture.CONTROLLER;
import static spelunk.testing.AppFixture.MAPPER;
import static spelunk.testing.AppFixture.SERVICE;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import spelunk.analysis.Analysis;
import spelunk.storage.Store;
import spelunk.testing.AppFixture;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Drives the real Spring Boot executable jar end to end: scan -> SQLite -> flow/table/impact/rules. */
class CliIntegrationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    static Path work;
    static Path root;
    static Path db;
    static AppFixture.Run scan;

    @BeforeAll
    static void scanFixture() throws Exception {
        root = AppFixture.writePetShop(Files.createDirectories(work.resolve("petshop")));
        db = work.resolve("graph.db");
        scan = AppFixture.run(work, "scan", root.toString(), "--db", db.toString());
    }

    private static JsonNode ok(AppFixture.Run r) {
        assertEquals(0, r.exit(), () -> "exit code; stderr=" + r.err());
        // stdout must be exactly one JSON document: no banner, no log lines.
        return JSON.readTree(r.out());
    }

    @Test
    void scanPersistsAnExactSqliteRoundTripOfTheAnalysis() throws Exception {
        JsonNode body = ok(scan);
        assertEquals(2, body.get("routes").asInt());
        assertEquals(3, body.get("sql").asInt());
        assertEquals(3, body.get("tables").asInt());
        assertFalse(scan.out().contains("INFO"), "logging must not reach stdout");

        Analysis.Report reloaded = new Store().load(db);
        assertEquals(Analysis.scan(root), reloaded, "SQLite reload must equal a fresh in-memory scan");
        for (Analysis.Route r : reloaded.routes()) {
            assertFalse(Path.of(r.location().file()).isAbsolute(), "locations stay relative: " + r.location());
        }
    }

    @Test
    void flowReturnsCallTreeSqlAndTablesWithEvidence() throws Exception {
        JsonNode body = ok(AppFixture.run(work, "flow", "POST /pets/7/adopt", "--db", db.toString()));
        assertEquals(1, body.get("matched").asInt());
        JsonNode flow = body.get("flows").get(0);
        assertEquals(CONTROLLER + "#adopt(int,java.lang.String)", flow.get("route").get("handler").asString());
        assertTrue(flow.get("route").get("at").asString().startsWith("src/main/java/demo/pets/PetController.java:"));
        List<String> sqlIds = new ArrayList<>();
        flow.get("sql").forEach(s -> sqlIds.add(s.get("id").asString()));
        assertEquals(List.of(MAPPER + ".updateStatus", MAPPER + ".insertAdoption"), sqlIds);
        List<String> tables = new ArrayList<>();
        flow.get("tables").forEach(t -> tables.add(t.get("table").asString() + ":" + t.get("access").asString()));
        assertEquals(List.of("PET:WRITE", "ADOPTION:WRITE"), tables);

        AppFixture.Run tree = AppFixture.run(work, "flow", "/pets", "--tree", "--db", db.toString());
        assertEquals(0, tree.exit(), tree.err());
        assertTrue(tree.out().contains(SERVICE + "#list()"), tree.out());
        assertTrue(tree.out().contains("SQL " + MAPPER + ".findAll [SELECT]"), tree.out());
    }

    @Test
    void tableImpactAndRulesQueriesWork() throws Exception {
        JsonNode pet = ok(AppFixture.run(work, "table", "pet", "--db", db.toString()));
        assertEquals(2, pet.get("routes").asInt());
        JsonNode adoption = ok(AppFixture.run(work, "table", "ADOPTION", "--db", db.toString()));
        assertEquals(1, adoption.get("usages").size());
        assertEquals("WRITE", adoption.get("usages").get(0).get("access").asString());
        assertEquals("/pets/{id}/adopt", adoption.get("usages").get(0).get("route").get("path").asString());

        JsonNode bySql = ok(AppFixture.run(work, "impact", MAPPER + ".findAll", "--db", db.toString()));
        assertEquals(1, bySql.get("affected").asInt());
        assertEquals("GET", bySql.get("routes").get(0).get("httpMethod").asString());
        JsonNode byMethod = ok(AppFixture.run(work, "impact", SERVICE + "#adopt", "--db", db.toString()));
        assertEquals(1, byMethod.get("affected").asInt());
        assertEquals("POST", byMethod.get("routes").get(0).get("httpMethod").asString());

        JsonNode rules = ok(AppFixture.run(work, "rules", "/pets", "--db", db.toString()));
        assertEquals("not_extracted", rules.get("status").asString());
        assertEquals(0, rules.get("rules").size());
    }

    @Test
    void outputIsDeterministicAcrossRuns() throws Exception {
        AppFixture.Run a = AppFixture.run(work, "flow", "/pets", "--db", db.toString());
        AppFixture.Run b = AppFixture.run(work, "flow", "/pets", "--db", db.toString());
        assertEquals(a.out(), b.out());
        Path other = work.resolve("rescan.db");
        AppFixture.run(work, "scan", root.toString(), "--db", other.toString());
        assertEquals(ok(AppFixture.run(work, "diagnostics", "--db", db.toString())).get("diagnostics"),
                ok(AppFixture.run(work, "diagnostics", "--db", other.toString())).get("diagnostics"));
    }

    @Test
    void errorsGoToStderrWithExitCodes() throws Exception {
        AppFixture.Run missing = AppFixture.run(work, "flow", "/pets", "--db", work.resolve("nope.db").toString());
        assertEquals(1, missing.exit());
        assertEquals("", missing.out());
        assertFalse(missing.err().isBlank(), "a readable error is expected on stderr");

        AppFixture.Run unknown = AppFixture.run(work, "bogus");
        assertEquals(2, unknown.exit());
        assertEquals("", unknown.out());
        assertTrue(unknown.err().contains("usage: spelunk"), unknown.err());
    }

    @Test
    void verifyRulesRequiresUrlMappingAndObservations() throws Exception {
        AppFixture.Run help = AppFixture.run(work, "--help");
        assertEquals(0, help.exit(), help.err());
        assertTrue(help.out().contains("verify-rules <url> <mapping.json> <observations.json>"), help.out());

        AppFixture.Run missing = AppFixture.run(work, "verify-rules", "/pets", "mapping.json", "--db", db.toString());
        assertEquals(2, missing.exit());
        assertEquals("", missing.out());
        assertTrue(missing.err().contains("expected <url> <mapping.json> <observations.json>"), missing.err());
    }
}
