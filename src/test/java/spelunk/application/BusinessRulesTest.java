package spelunk.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import spelunk.analysis.Analysis;
import spelunk.storage.Store;
import spelunk.testing.AppFixture;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class BusinessRulesTest {
    private static final String ROUTE = "GET /pets";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path directory;

    private Path root;
    private Path db;
    private StubModel model;
    private SpelunkService service;

    @BeforeEach
    void scan() throws IOException {
        root = AppFixture.writePetShop(Files.createDirectory(directory.resolve("src")));
        db = directory.resolve("analysis.db");
        model = new StubModel();
        service = new SpelunkService(new Store(), model, JSON);
        service.scan(root, db);
    }

    @Test
    void savesAndReadsAnEvidenceBackedExtractionForOneRoute() throws IOException {
        assertEquals("not_extracted", service.businessRules(db, ROUTE).body().get("status"));
        assertEquals("no_match", service.businessRules(db, "GET /missing").body().get("status"));
        assertEquals(0, model.calls);

        JsonNode extracted = json(service.extractRules(db, ROUTE));
        assertEquals("extracted", extracted.path("status").asString());
        JsonNode finding = extracted.path("rules").get(0);
        assertEquals("extracted", finding.path("status").asString());
        assertEquals("output", finding.path("type").asString());
        assertEquals("/pets", finding.path("route").path("path").asString());
        assertTrue(finding.path("evidence").get(0).path("file").asString()
                .endsWith("PetController.java"));
        assertTrue(finding.path("evidence").get(0).path("line").asInt() > 0);
        assertEquals("source", finding.path("evidence").get(0).path("kind").asString());
        assertEquals("stub", extracted.path("extractions").get(0).path("model").asString());
        assertEquals(64, extracted.path("extractions").get(0).path("sourceDigest").asString().length());
        assertTrue(model.prompt.contains("findAll"));
        assertFalse(model.prompt.contains("insertAdoption"));

        var freshService = new SpelunkService(new Store(), model, JSON);
        assertEquals(extracted, json(freshService.businessRules(db, ROUTE)));
        assertEquals("not_extracted", freshService.businessRules(db, "POST /pets/1/adopt").body().get("status"));
        assertEquals(1, model.calls);
    }

    @Test
    void labelsRenderedSqlEvidenceAndUsesTheMapperStatementLocation() throws IOException {
        model.answer = prompt -> {
            for (JsonNode snippet : evidence(prompt)) {
                if (snippet.path("kind").asString().equals("rendered_sql")) {
                    return response(snippet.path("key").asString(), snippet.path("location").path("line").asInt());
                }
            }
            throw new AssertionError("rendered SQL is absent from model evidence");
        };

        JsonNode citation = json(service.extractRules(db, ROUTE)).path("rules").get(0).path("evidence").get(0);
        Analysis.Sql sql = new Store().load(db).sql().stream()
                .filter(statement -> statement.id().endsWith(".findAll")).findFirst().orElseThrow();
        assertEquals("rendered_sql", citation.path("kind").asString());
        assertEquals(sql.location().file(), citation.path("file").asString());
        assertEquals(sql.location().line(), citation.path("line").asInt());
    }

    @Test
    void rejectsUnsubmittedEvidenceAndKeepsTheLastValidExtraction() throws IOException {
        JsonNode saved = json(service.extractRules(db, ROUTE));
        model.answer = prompt -> response("missing-source", 1);
        assertTrue(assertThrows(IOException.class, () -> service.extractRules(db, ROUTE)).getMessage()
                .contains("outside the submitted source"));
        model.answer = prompt -> response(evidence(prompt).get(0).path("key").asString(), Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> service.extractRules(db, ROUTE));
        model.answer = prompt -> "incomplete JSON";
        assertThrows(IOException.class, () -> service.extractRules(db, ROUTE));
        assertEquals(saved, json(service.businessRules(db, ROUTE)));
    }

    @Test
    void clearsRulesWhenTheSourceIsRescannedAndRejectsAnInFlightResult() throws IOException {
        service.extractRules(db, ROUTE);
        service.scan(root, db);
        assertEquals("not_extracted", service.businessRules(db, ROUTE).body().get("status"));

        model.answer = prompt -> {
            service.scan(root, db);
            return valid(prompt);
        };
        assertTrue(assertThrows(IOException.class, () -> service.extractRules(db, ROUTE)).getMessage()
                .contains("analysis changed"));
        assertEquals("not_extracted", service.businessRules(db, ROUTE).body().get("status"));
    }

    @Test
    void refusesAChangedSourceGraphBeforeCallingTheModel() throws IOException {
        Analysis.Route handler = new Store().load(db).routes().stream()
                .filter(route -> route.httpMethod().equals("GET")).findFirst().orElseThrow();
        Path source = root.resolve(handler.location().file());
        Files.writeString(source, "\n" + Files.readString(source));

        assertTrue(assertThrows(IOException.class, () -> service.extractRules(db, ROUTE)).getMessage()
                .contains("re-scan"));
        assertEquals(0, model.calls);
    }

    @Test
    void comparesMappedFieldsAndKeepsUnmappedRulesExtracted() throws IOException {
        model.answer = prompt -> {
            JsonNode finding = JSON.readTree(valid(prompt)).path("rules").get(0);
            return JSON.writeValueAsString(Map.of("rules", List.of(finding, finding, finding)));
        };
        JsonNode extraction = json(service.extractRules(db, ROUTE)).path("extractions").get(0);
        Path mapping = mapping(extraction, List.of(
                check(1, "valid", Map.of("orders", 1)),
                check(2, "valid", Map.of("orders", 1)),
                check(2, "missing", Map.of("orders", 1, "total", new BigDecimal("12345678901234567.01")))));
        Path observations = observations(extraction.path("sourceDigest").asString(), List.of(
                Map.of("id", "valid", "observed", Map.of("orders", 1, "other", "not part of the expectation")),
                Map.of("id", "missing", "observed",
                        Map.of("orders", 0, "total", new BigDecimal("12345678901234567.02")))));

        JsonNode result = json(service.verifyRules(db, ROUTE, mapping, observations));
        JsonNode rules = result.path("rules");
        assertEquals("verified", rules.get(0).path("status").asString());
        assertEquals("mismatched", rules.get(1).path("status").asString());
        assertEquals("extracted", rules.get(2).path("status").asString());
        assertEquals(3, rules.get(2).path("ruleNumber").asInt());
        assertFalse(rules.get(2).has("verification"));
        assertEquals(2, rules.get(1).path("verification").size());
        JsonNode mismatch = rules.get(1).path("verification").get(1);
        assertEquals("suite", mismatch.path("suite").asString());
        assertEquals("missing", mismatch.path("caseId").asString());
        assertEquals(1, mismatch.path("expected").path("orders").asInt());
        assertEquals(0, mismatch.path("observed").path("orders").asInt());
        assertFalse(mismatch.path("matched").asBoolean());
        assertTrue(mismatch.path("differences").toString().contains("total"));
        assertFalse(rules.get(0).path("verification").get(0).path("observed").has("other"));
        assertEquals(result, json(new SpelunkService(new Store(), model, JSON).businessRules(db, ROUTE)));
        assertEquals(1, model.calls);
    }

    @Test
    void rejectsMissingObservationsAndStaleMappingsWithoutChangingCurrentRules() throws IOException {
        JsonNode baseline = json(service.extractRules(db, ROUTE));
        JsonNode extraction = baseline.path("extractions").get(0);
        List<Map<String, Object>> cases = List.of(Map.of("id", "valid", "observed", Map.of("orders", 1)));
        Path observations = observations(extraction.path("sourceDigest").asString(), cases);
        Path incomplete = mapping(extraction, List.of(check(1, "valid", Map.of("view", "success"))));

        assertTrue(assertThrows(IOException.class, () -> service.verifyRules(db, ROUTE, incomplete, observations))
                .getMessage().contains("did not observe field view"));
        assertEquals(baseline, json(service.businessRules(db, ROUTE)));

        Path complete = mapping(extraction, List.of(check(1, "valid", Map.of("orders", 1))));
        Path wrongDigest = observations("different source", cases);
        assertTrue(assertThrows(IOException.class, () -> service.verifyRules(db, ROUTE, complete, wrongDigest))
                .getMessage().contains("different source digest"));
        assertEquals(baseline, json(service.businessRules(db, ROUTE)));
        assertEquals("verified", json(service.verifyRules(db, ROUTE, complete, observations))
                .path("rules").get(0).path("status").asString());
        JsonNode fresh = json(service.extractRules(db, ROUTE));
        assertEquals(extraction.path("sourceDigest"), fresh.path("extractions").get(0).path("sourceDigest"));
        assertEquals("extracted", fresh.path("rules").get(0).path("status").asString());
        assertTrue(assertThrows(IOException.class, () -> service.verifyRules(db, ROUTE, complete, observations))
                .getMessage().contains("does not match the current extraction"));
        assertEquals(fresh, json(service.businessRules(db, ROUTE)));
    }

    @Test
    void savesEvidenceBackedRulesAndRecordsTheRejectedOnes() throws IOException {
        model.answer = prompt -> {
            JsonNode good = rule(valid(prompt));
            String key = evidence(prompt).get(0).path("key").asString();
            int line = evidence(prompt).get(0).path("location").path("line").asInt();
            Map<String, Object> tooMany = Map.of("type", "branch", "subject", "pets", "condition", "", "outcome", "x",
                    "evidence", java.util.Collections.nCopies(17, Map.of("sourceId", key, "line", line)));
            Map<String, Object> unsubmitted = Map.of("type", "output", "subject", "pets", "condition", "",
                    "outcome", "y", "evidence", List.of(Map.of("sourceId", "missing-source", "line", 1)));
            return JSON.writeValueAsString(Map.of("rules", List.of(tooMany, good, unsubmitted, "not a rule", good)));
        };

        JsonNode result = json(service.extractRules(db, ROUTE));
        JsonNode rules = result.path("rules");
        assertEquals(2, rules.size());
        assertEquals(1, rules.get(0).path("ruleNumber").asInt());
        assertEquals(2, rules.get(1).path("ruleNumber").asInt());
        JsonNode rejected = result.path("extractions").get(0).path("rejectedRules");
        assertEquals(3, rejected.size());
        assertEquals(1, rejected.get(0).path("responseIndex").asInt());
        assertEquals("a rule must cite between 1 and 16 evidence locations", rejected.get(0).path("reason").asString());
        assertEquals(3, rejected.get(1).path("responseIndex").asInt());
        assertEquals("evidence points outside the submitted source", rejected.get(1).path("reason").asString());
        assertEquals(4, rejected.get(2).path("responseIndex").asInt());
        assertEquals("expected a rule object", rejected.get(2).path("reason").asString());
        assertEquals(result, json(new SpelunkService(new Store(), model, JSON).businessRules(db, ROUTE)));

        JsonNode extraction = result.path("extractions").get(0);
        Path mapping = mapping(extraction, List.of(check(1, "valid", Map.of("orders", 1))));
        Path observations = observations(extraction.path("sourceDigest").asString(),
                List.of(Map.of("id", "valid", "observed", Map.of("orders", 1))));
        JsonNode verified = json(service.verifyRules(db, ROUTE, mapping, observations));
        assertEquals("verified", verified.path("rules").get(0).path("status").asString());
        assertEquals(rejected, verified.path("extractions").get(0).path("rejectedRules"));
    }

    @Test
    void omitsRejectedRulesWhenEveryRuleIsValid() throws IOException {
        assertFalse(json(service.extractRules(db, ROUTE)).path("extractions").get(0).has("rejectedRules"));
    }

    @Test
    void rejectsTheWholeResponseWhenNoRuleOrTheStructureIsValid() throws IOException {
        JsonNode saved = json(service.extractRules(db, ROUTE));
        model.answer = prompt -> JSON.writeValueAsString(Map.of("rules", List.of(
                rule(response("missing-source", 1)), "not a rule")));
        assertEquals("rules were not saved: evidence points outside the submitted source",
                assertThrows(IOException.class, () -> service.extractRules(db, ROUTE)).getMessage());

        model.answer = prompt -> JSON.writeValueAsString(Map.of("rules", "not an array"));
        assertEquals("rules were not saved: expected a rules array",
                assertThrows(IOException.class, () -> service.extractRules(db, ROUTE)).getMessage());

        model.answer = prompt -> JSON.writeValueAsString(
                Map.of("rules", java.util.Collections.nCopies(257, rule(valid(prompt)))));
        assertEquals("rules were not saved: expected at most 256 rules",
                assertThrows(IOException.class, () -> service.extractRules(db, ROUTE)).getMessage());
        assertEquals(saved, json(service.businessRules(db, ROUTE)));
    }

    @Test
    void readsExtractionsSavedBeforeRejectedRulesWereRecorded() throws IOException {
        Analysis.Route route = new Store().load(db).routes().stream()
                .filter(r -> r.httpMethod().equals("GET") && r.path().equals("/pets")).findFirst().orElseThrow();
        String scanId = new Store().meta(db).get("scan_id");
        String legacy = JSON.writeValueAsString(Map.of("model", "legacy", "extractedAt", "2026-11-29T00:00:00Z",
                "sourceDigest", "d", "rules", List.of(Map.of("type", "output", "subject", "pets", "condition", "",
                        "outcome", "returns", "evidence", List.of(Map.of("file", "PetController.java", "line", 1,
                                "target", "t", "kind", "source"))))));
        new Store().saveRules(db, scanId, route, legacy);

        JsonNode read = json(service.businessRules(db, ROUTE));
        assertEquals("legacy", read.path("extractions").get(0).path("model").asString());
        assertFalse(read.path("extractions").get(0).has("rejectedRules"));
        assertEquals(1, read.path("rules").size());
    }

    private static JsonNode rule(String response) {
        return JSON.readTree(response).path("rules").get(0);
    }

    private Path mapping(JsonNode extraction, List<Map<String, Object>> checks) throws IOException {
        Path path = Files.createTempFile(directory, "mapping", ".json");
        return Files.writeString(path, JSON.writeValueAsString(Map.of(
                "sourceDigest", extraction.path("sourceDigest"),
                "extractedAt", extraction.path("extractedAt"),
                "suite", "suite",
                "checks", checks)));
    }

    private Path observations(String sourceDigest, List<Map<String, Object>> cases) throws IOException {
        Path path = Files.createTempFile(directory, "observations", ".json");
        return Files.writeString(path,
                JSON.writeValueAsString(Map.of("suite", "suite", "sourceDigest", sourceDigest, "cases", cases)));
    }

    private static Map<String, Object> check(int ruleNumber, String caseId, Map<String, Object> expected) {
        return Map.of("ruleNumber", ruleNumber, "caseId", caseId, "expected", expected);
    }

    private static JsonNode json(SpelunkService.Result result) {
        return JSON.readTree(JSON.writeValueAsString(result.body()));
    }

    private static JsonNode evidence(String prompt) {
        return JSON.readTree(prompt.substring(prompt.indexOf('{'))).path("evidence");
    }

    private static String valid(String prompt) {
        for (JsonNode snippet : evidence(prompt)) {
            if (snippet.path("location").path("file").asString().endsWith("PetController.java")) {
                return response(snippet.path("key").asString(), snippet.path("lastLine").asInt());
            }
        }
        throw new AssertionError("route handler is absent from model evidence");
    }

    private static String response(String key, int line) {
        return JSON.writeValueAsString(Map.of("rules", List.of(Map.of(
                "type", "output", "subject", "pets", "condition", "", "outcome", "returns the pet list",
                "evidence", List.of(Map.of("sourceId", key, "line", line))))));
    }

    @FunctionalInterface
    private interface Reply {
        String from(String prompt) throws IOException;
    }

    private static final class StubModel implements RuleModel {
        private Reply answer = BusinessRulesTest::valid;
        private int calls;
        private String prompt;

        @Override
        public String id() {
            return "stub";
        }

        @Override
        public String extract(String source, String schema) throws IOException {
            calls++;
            prompt = source;
            assertTrue(schema.contains("sourceId"));
            return answer.from(source);
        }
    }
}
