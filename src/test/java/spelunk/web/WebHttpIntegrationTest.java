package spelunk.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static spelunk.testing.AppFixture.CONTROLLER;
import static spelunk.testing.AppFixture.MAPPER;
import static spelunk.testing.AppFixture.SERVICE;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import spelunk.analysis.Analysis;
import spelunk.storage.Store;
import spelunk.testing.AppFixture;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Drives the real executable jar in web mode over HTTP: {@code java -jar spelunk.jar web --server.port=0}.
 * The port is read from embedded Tomcat's startup log.
 */
class WebHttpIntegrationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private static final Pattern PORT = Pattern.compile(
            "Tomcat started on port (\\d+)");

    @TempDir
    static Path work;
    static Path db;
    static final List<Process> servers = new ArrayList<>();
    static String ready;   // base URL of a server over a scanned store
    static String missing; // store file does not exist
    static String broken;  // store file exists but is not SQLite

    @BeforeAll
    static void startServers() throws Exception {
        Path root = AppFixture.writePetShop(Files.createDirectories(work.resolve("petshop")));
        db = work.resolve("graph.db");
        // A host-wide Spring setting must not turn an operator command into a web process.
        AppFixture.Run scan = AppFixture.run(work,
                Map.of("SPRING_MAIN_WEB_APPLICATION_TYPE", "servlet", "SERVER_PORT", "0"),
                "scan", root.toString(), "--db", db.toString());
        assertEquals(0, scan.exit(), scan.err());
        Path garbage = Files.writeString(work.resolve("garbage.db"), "not a sqlite database\n");

        ready = start("ready", db);
        missing = start("missing", work.resolve("absent.db"));
        broken = start("broken", garbage);
    }

    @AfterAll
    static void stopServers() throws InterruptedException {
        for (Process p : servers) {
            p.destroy();
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        }
    }

    private static String start(String name, Path store, String... options) throws Exception {
        Path err = work.resolve(name + "-err.txt");
        Path out = work.resolve(name + "-out.txt");
        List<String> args = new ArrayList<>(List.of("web", "--server.port=0", "--spelunk.web.database=" + store));
        args.addAll(List.of(options));
        ProcessBuilder pb = new ProcessBuilder(AppFixture.command(args.toArray(String[]::new)))
                .directory(work.toFile())
                .redirectError(err.toFile())
                .redirectOutput(out.toFile());
        pb.environment().remove("SPELUNK_WEB_DATABASE");
        // Likewise a host may still carry the old CLI-only mode setting.
        pb.environment().put("SPRING_MAIN_WEB_APPLICATION_TYPE", "none");
        pb.environment().remove("SERVER_ADDRESS");
        pb.environment().remove("SERVER_PORT");
        Process p = pb.start();
        servers.add(p);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (System.nanoTime() < deadline) {
            String log = Files.exists(err) ? Files.readString(err, StandardCharsets.UTF_8) : "";
            Matcher m = PORT.matcher(log);
            if (m.find()) {
                return "http://127.0.0.1:" + m.group(1);
            }
            if (!p.isAlive()) {
                throw new AssertionError(name + " server exited " + p.exitValue() + ": " + log);
            }
            Thread.sleep(200);
        }
        throw new AssertionError(name + " server did not report a port: " + Files.readString(err));
    }

    private static HttpResponse<String> get(String base, String pathAndQuery) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + pathAndQuery))
                .timeout(Duration.ofSeconds(30)).GET().build();
        return HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String q(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static JsonNode okJson(HttpResponse<String> r) throws IOException {
        assertEquals(200, r.statusCode(), r::body);
        assertNoStore(r);
        assertNoServerPaths(r.body());
        return JSON.readTree(r.body());
    }

    private static void assertNoStore(HttpResponse<String> r) {
        assertTrue(r.headers().firstValue("Cache-Control").orElse("").contains("no-store"),
                () -> "Cache-Control: " + r.headers().map());
    }

    private static void assertNoServerPaths(String body) throws IOException {
        for (String p : List.of(work.toString(), work.toRealPath().toString(), db.getFileName().toString())) {
            assertFalse(body.contains(p), () -> "response leaks server path " + p + ": " + body);
        }
    }

    private static JsonNode errorJson(HttpResponse<String> r, int status) throws IOException {
        assertEquals(status, r.statusCode(), r::body);
        assertNoStore(r);
        assertNoServerPaths(r.body());
        JsonNode body = JSON.readTree(r.body());
        assertTrue(body.get("error").isString(), r.body());
        return body;
    }

    // ---------------------------------------------------------------- ready store

    @Test
    void routesWrapsTheStoredRouteListWithoutStorePathsOrMeta() throws Exception {
        JsonNode body = okJson(get(ready, "/api/routes"));
        assertTrue(body.get("ready").asBoolean());
        assertEquals(2, body.get("routes").size(), body::toString);
        assertFalse(body.has("db"));
        assertFalse(body.has("meta"));
        JsonNode route = body.get("routes").get(0);
        assertTrue(route.get("at").asString().startsWith("src/main/java/demo/pets/"), route::toString);
    }

    @Test
    void flowReturnsTheServiceBodyForARoute() throws Exception {
        JsonNode body = okJson(get(ready, "/api/flow?url=" + q("POST /pets/7/adopt")));
        assertEquals(1, body.get("matched").asInt());
        JsonNode flow = body.get("flows").get(0);
        assertEquals(CONTROLLER + "#adopt(int,java.lang.String)", flow.get("route").get("handler").asString());
        List<String> sqlIds = new ArrayList<>();
        flow.get("sql").forEach(s -> sqlIds.add(s.get("id").asString()));
        assertEquals(List.of(MAPPER + ".updateStatus", MAPPER + ".insertAdoption"), sqlIds);
        assertTrue(body.get("relatedDiagnostics").isArray());
    }

    @Test
    void tablesImpactAndRulesReturnServiceBodies() throws Exception {
        JsonNode tables = okJson(get(ready, "/api/tables?name=PET"));
        assertEquals("PET", tables.get("table").asString());
        assertTrue(tables.get("usages").size() >= 2, tables::toString);

        JsonNode impact = okJson(get(ready, "/api/impact?target=" + q(MAPPER + ".findAll")));
        assertEquals(1, impact.get("affected").asInt(), impact::toString);
        assertEquals("/pets", impact.get("routes").get(0).get("path").asString());

        JsonNode rules = okJson(get(ready, "/api/rules?url=" + q("GET /pets")));
        assertEquals("not_extracted", rules.get("status").asString(), rules::toString);
        assertEquals(0, rules.get("rules").size());
    }

    @Test
    void blankOrMissingParametersAre400() throws Exception {
        errorJson(get(ready, "/api/flow"), 400);
        errorJson(get(ready, "/api/flow?url=" + q("   ")), 400);
        errorJson(get(ready, "/api/tables?name="), 400);
        errorJson(get(ready, "/api/impact?target=" + q("a\u0000b")), 400);
        errorJson(get(ready, "/api/rules?url=" + q("x".repeat(600))), 400);
    }

    @Test
    void clientCannotChooseTheStoreOrMutate() throws Exception {
        // A client-supplied db/root parameter is ignored: the configured store still answers.
        JsonNode body = okJson(get(ready, "/api/routes?db=" + q(work.resolve("absent.db").toString())));
        assertTrue(body.get("ready").asBoolean());

        for (String method : List.of("POST", "PUT", "DELETE")) {
            HttpRequest req = HttpRequest.newBuilder(URI.create(ready + "/api/routes"))
                    .method(method, HttpRequest.BodyPublishers.ofString("{}")).build();
            int status = HTTP.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
            assertTrue(status == 405 || status == 404 || status == 403, method + " /api/routes -> " + status);
        }
    }

    @Test
    void dashboardIsServedFromTheJar() throws Exception {
        HttpResponse<String> page = get(ready, "/");
        assertEquals(200, page.statusCode());
        assertTrue(page.headers().firstValue("Content-Type").orElse("").startsWith("text/html"), page.headers()::toString);
    }

    @Test
    void comparesRecordedRuntimeAndAnalysisThroughTheJarAndKeepsObservationsOnTheirScan() throws Exception {
        String selector = "POST /pets/{id}/adopt";
        String handler = CONTROLLER + "#adopt(int,java.lang.String)";
        String knownCall = SERVICE + "#adopt(int,java.lang.String)";
        Path database = work.resolve("observed-pets.db");
        String source = work.resolve("petshop").toString();
        assertRun(AppFixture.run(work, "scan", source, "--db", database.toString()));
        String server = start("observations", database, "--spelunk.web.default-project=observed",
                "--spelunk.web.projects.observed.database=" + database,
                "--spelunk.web.projects.unobserved.database=" + db);
        String query = "/api/runs?project=observed&url=" + q(selector);
        assertEquals("not_recorded", okJson(get(server, query)).path("status").asString());
        assertEquals("no_match", okJson(get(server, "/api/runs?project=observed&url=" + q("GET /unknown")))
                .path("status").asString());

        Path observations = work.resolve("observations.json");
        var known = Map.of("caller", handler, "callee", knownCall);
        var measured = Map.of("id", "first-adoption",
                "calls", List.of(known, known, Map.of("caller", knownCall, "callee", "demo.pets.Hook#dispatch()")),
                "response", Map.of("httpStatus", 201, "view", "adopted"),
                "databaseChanges", List.of(Map.of("table", "[team].[Adoption]", "operation", "insert", "rows", 1),
                        Map.of("table", "adoption", "operation", "delete", "rows", 0),
                        Map.of("table", "tracking", "operation", "insert", "rows", 1)));
        var observation = new LinkedHashMap<>(Map.of(
                "scanId", new Store().scanId(database), "handler", handler, "suite", "synthetic-adoption",
                "sourceRevision", "fixture-v1", "cases", List.of(measured)));
        Files.writeString(observations, JSON.writeValueAsString(observation));
        assertRun(AppFixture.run(work, "record-run", selector, observations.toString(), "--db", database.toString()));

        JsonNode saved = okJson(get(server, query));
        assertEquals("ready", saved.path("status").asString());
        JsonNode report = saved.path("reports").get(0);
        assertEquals(selector, report.path("selector").asString());
        assertEquals(handler, report.path("handler").asString());
        assertEquals("fixture-v1", report.path("sourceRevision").asString());
        assertEquals("mybatis", report.path("databaseCoverage").asString());
        assertEquals("insert", report.path("staticWriteOperations").path("ADOPTION").get(0).asString());
        JsonNode run = report.path("cases").get(0);
        assertEquals(201, run.path("response").path("httpStatus").asInt());
        var byStatus = new LinkedHashMap<String, JsonNode>();
        run.path("calls").forEach(call -> byStatus.put(call.path("status").asString(), call));
        assertEquals(2, byStatus.get("matched").path("observedCount").asInt());
        assertTrue(byStatus.get("matched").path("locations").get(0).asString().contains("PetController.java"));
        assertEquals("demo.pets.Hook#dispatch()", byStatus.get("observed_only").path("callee").asString());
        assertEquals(0, byStatus.get("static_only").path("observedCount").asInt());
        assertEquals("static_write", run.path("databaseChanges").get(0).path("status").asString());
        assertEquals("static_table_only", run.path("databaseChanges").get(1).path("status").asString());
        assertEquals("not_in_static_writes", run.path("databaseChanges").get(2).path("status").asString());
        assertEquals("not_recorded", okJson(get(server, "/api/runs?project=unobserved&url=" + q(selector)))
                .path("status").asString());
        errorJson(get(server, "/api/runs?project=other&url=" + q(selector)), 404);

        observation.put("handler", "demo.pets.OtherController#apply()");
        Files.writeString(observations, JSON.writeValueAsString(observation));
        AppFixture.Run wrong = AppFixture.run(work, "record-run", selector, observations.toString(),
                "--db", database.toString());
        assertEquals(1, wrong.exit(), wrong.err());
        assertTrue(wrong.err().contains("handler must match"), wrong.err());
        assertEquals(saved, okJson(get(server, query)));

        observation.put("handler", handler);
        Files.writeString(observations, JSON.writeValueAsString(observation));
        assertRun(AppFixture.run(work, "scan", source, "--db", database.toString()));
        assertEquals("not_recorded", okJson(get(server, query)).path("status").asString());
        AppFixture.Run stale = AppFixture.run(work, "record-run", selector, observations.toString(),
                "--db", database.toString());
        assertEquals(1, stale.exit(), stale.err());
        assertTrue(stale.err().contains("scanId does not match"), stale.err());
    }

    @Test
    void keepsDifferentSelectorsForTheSameHandlerSeparate() throws Exception {
        Path database = work.resolve("runtime-variants.db");
        String handler = "demo.Search#find()";
        var at = new Analysis.Location("Search.java", 1);
        Store store = new Store();
        store.save(database, new Analysis.Report(List.of(new Analysis.Route("GET", "/search?mode", handler, at),
                new Analysis.Route("GET", "/search", handler, at)), List.of(), List.of(), List.of()), Map.of());
        Path file = work.resolve("runtime-variants.json");
        for (String selector : List.of("GET /search", "GET /search?mode")) {
            Files.writeString(file, JSON.writeValueAsString(Map.of(
                    "scanId", store.scanId(database), "handler", handler, "suite", selector,
                    "sourceRevision", "fixture", "cases", List.of(
                            Map.of("id", "result", "calls", List.of(), "response", Map.of(),
                                    "databaseChanges", List.of())))));
            assertRun(AppFixture.run(work, "record-run", selector, file.toString(), "--db", database.toString()));
        }
        String server = start("runtime-variants", database);
        JsonNode reports = okJson(get(server, "/api/runs?url=" + q("GET /search"))).path("reports");
        assertEquals(2, reports.size());
        for (JsonNode variant : reports) {
            assertEquals(handler, variant.path("handler").asString());
            assertEquals(variant.path("selector").asString(), variant.path("suite").asString());
        }
        assertEquals(1, okJson(get(server, "/api/runs?url=" + q("GET /search?mode"))).path("reports").size());
    }

    @Test
    void matchesRuntimePhpCasingWhilePreservingPhpFilePaths() throws Exception {
        Path database = work.resolve("runtime-php-casing.db");
        Path file = work.resolve("runtime-php-casing.json");
        String handler = "php:vendor\\checkout::read";
        var at = new Analysis.Location("Checkout.php", 4);
        Store store = new Store();
        store.save(database, new Analysis.Report(List.of(new Analysis.Route("METHOD", "entry:checkout", handler, at)),
                List.of(new Analysis.Call(handler, "php:vendor\\checkout::commit", at),
                        new Analysis.Call(handler, "php:file:Checkout.php", at)), List.of(), List.of()), Map.of());
        Files.writeString(file, JSON.writeValueAsString(Map.of(
                "scanId", store.scanId(database), "handler", "php:\\Vendor\\Checkout::Read",
                "suite", "trace", "sourceRevision", "fixture", "cases", List.of(
                        Map.of("id", "success",
                                "calls", List.of(
                                        Map.of("caller", "php:Vendor\\Checkout::read",
                                                "callee", "php:\\Vendor\\Checkout::COMMIT"),
                                        Map.of("caller", "php:vendor\\checkout::read",
                                                "callee", "php:file:Checkout.php")),
                                "response", Map.of(), "databaseChanges", List.of())))));
        AppFixture.Run imported = AppFixture.run(work, "record-run", "entry:checkout", file.toString(),
                "--db", database.toString());
        assertRun(imported);
        String server = start("runtime-php-casing", database);
        JsonNode comparison = okJson(get(server, "/api/runs?url=" + q("entry:checkout")))
                .path("reports").get(0).path("cases").get(0).path("calls");
        assertEquals(2, comparison.size());
        assertEquals("matched", comparison.get(0).path("status").asString());
        assertEquals("matched", comparison.get(1).path("status").asString());
        assertEquals("php:file:Checkout.php", comparison.get(1).path("callee").asString());
    }

    @Test
    void tcpEntryRoundTripsThroughTheModelApiAndDashboard() throws Exception {
        String selector = "entry:tcp-quote";
        Path source = Path.of("examples/tcp-legacy").toAbsolutePath();
        Path database = work.resolve("tcp.db");
        assertRun(AppFixture.run(work, Map.of("SPELUNK_LLM_PROVIDER", "openai-compatible",
                        "SPELUNK_LLM_MODEL", "", "SPELUNK_LLM_API_KEY", ""),
                "scan", source.toString(), "--db", database.toString(),
                "--entry", "tcp-quote=example.legacy.LegacyListener#readRequest(java.net.Socket)"));
        String server = start("tcp", database);
        JsonNode entries = okJson(get(server, "/api/routes")).path("routes");
        assertEquals(1, entries.size());
        JsonNode entry = entries.get(0);
        assertEquals("method", entry.path("kind").asString());
        assertEquals(selector, entry.path("selector").asString());
        assertFalse(entry.has("httpMethod"));
        String flowQuery = "/api/flow?url=" + q(selector);
        JsonNode flow = okJson(get(server, flowQuery)).path("flows").get(0);
        String calls = flow.path("calls").toString();
        assertTrue(calls.contains("LegacyListener#dispatch(int,int)"), calls);
        assertTrue(calls.contains("QuoteCalculator#total(int)"), calls);

        String rulesQuery = "/api/rules?url=" + q(selector);
        assertEquals("not_extracted", okJson(get(server, rulesQuery)).path("status").asString());
        AtomicReference<JsonNode> modelRequest = new AtomicReference<>();
        AtomicBoolean invalidCitation = new AtomicBoolean();
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                modelRequest.set(JSON.readTree(exchange.getRequestBody()));
                var finding = Map.of("type", "branch", "subject", "command", "condition", "command == 0x21",
                        "outcome", "calculate a quote", "evidence",
                        List.of(Map.of("sourceId", "E2", "line", invalidCitation.get() ? 9999 : 21)));
                String content = JSON.writeValueAsString(Map.of("rules", List.of(finding)));
                byte[] response = JSON.writeValueAsBytes(Map.of("choices", List.of(
                        Map.of("finish_reason", "stop", "message", Map.of("content", content)))));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        model.start();
        try {
            var env = Map.of("SPELUNK_LLM_PROVIDER", "openai-compatible", "SPELUNK_LLM_MODEL", "fixture-model",
                    "SPELUNK_LLM_API_KEY", "fixture-token",
                    "SPELUNK_LLM_ENDPOINT", "http://127.0.0.1:" + model.getAddress().getPort() + "/v1/chat/completions");
            assertRun(AppFixture.run(work, env, "analyze", selector, "--db", database.toString()));
            JsonNode request = modelRequest.get();
            assertEquals("fixture-model", request.path("model").asString());
            String messages = request.path("messages").toString();
            assertTrue(messages.contains("readUnsignedByte") && messages.contains("command == 0x21")
                    && messages.contains("units * 15"), messages);
            JsonNode saved = okJson(get(server, rulesQuery));
            assertEquals("openai-compatible:fixture-model", saved.path("extractions").get(0).path("model").asString());
            JsonNode finding = saved.path("rules").get(0);
            assertEquals("extracted", finding.path("status").asString());
            JsonNode evidence = finding.path("evidence").get(0);
            assertEquals("LegacyListener.java", evidence.path("file").asString());
            assertEquals(21, evidence.path("line").asInt());

            invalidCitation.set(true);
            AppFixture.Run rejected = AppFixture.run(work, env, "analyze", selector, "--db", database.toString());
            assertEquals(1, rejected.exit(), rejected.err());
            assertTrue(rejected.err().contains("evidence points outside the submitted source"), rejected.err());
            assertEquals(saved, okJson(get(server, rulesQuery)));
        } finally {
            model.stop(0);
        }
    }

    @Test
    void catalogFallsBackToTheExistingDatabaseSetting() throws Exception {
        JsonNode response = okJson(get(ready, "/api/projects"));
        assertEquals("default", response.path("defaultProject").asString());
        assertEquals(1, response.path("projects").size());
        assertEquals("default", response.path("projects").get(0).path("id").asString());
        assertEquals(okJson(get(ready, "/api/routes")), okJson(get(ready, "/api/routes?project=default")));
    }

    @Test
    void projectSelectionKeepsTwoScansAndTheirRuleVerificationSeparate() throws Exception {
        Path pets = verifiedProject(work.resolve("petshop"), "pet-shop", "pets", true);
        Path billing = verifiedProject(writeBillingProject(), "billing", "ledger", false);
        Path config = Files.writeString(work.resolve("projects.yaml"), """
                spelunk:
                  web:
                    default-project: pet-shop
                    projects:
                      billing:
                        name: Billing
                        database: "%s"
                      pet-shop:
                        name: Pet Shop
                        database: "%s"
                      pending:
                        name: Pending
                        database: "%s"
                """.formatted(billing, pets, work.resolve("not-created.db")));
        String server = start("multi-project", work.resolve("ignore-single-db.db"),
                "--spring.config.additional-location=" + config.toUri());
        JsonNode catalog = okJson(get(server, "/api/projects"));
        assertEquals(JSON.readTree("""
                {
                  "defaultProject": "pet-shop",
                  "projects": [
                    {"id": "billing", "name": "Billing"},
                    {"id": "pending", "name": "Pending"},
                    {"id": "pet-shop", "name": "Pet Shop"}
                  ]
                }
                """), catalog);

        String sameRoute = q("GET /pets");
        JsonNode petRoutes = okJson(get(server, "/api/routes"));
        JsonNode billingRoutes = okJson(get(server, "/api/routes?project=billing"));
        assertEquals(petRoutes, okJson(get(server, "/api/routes?project=pet-shop")));
        assertTrue(petRoutes.path("routes").toString().contains(CONTROLLER));
        assertFalse(billingRoutes.path("routes").toString().contains(CONTROLLER));
        assertTrue(billingRoutes.path("routes").toString().contains("demo.billing.BillingController"));

        JsonNode petFlow = okJson(get(server, "/api/flow?project=pet-shop&url=" + sameRoute));
        JsonNode billingFlow = okJson(get(server, "/api/flow?project=billing&url=" + sameRoute));
        assertTrue(petFlow.path("flows").get(0).path("sql").toString().contains(MAPPER + ".findAll"));
        assertTrue(billingFlow.path("flows").get(0).path("sql").toString().contains("demo.billing.BillingMapper.findAll"));
        assertEquals(0, okJson(get(server, "/api/tables?project=billing&name=PET")).path("routes").asInt());
        assertEquals(1, okJson(get(server, "/api/tables?project=billing&name=BILLING_LEDGER")).path("routes").asInt());
        assertEquals(0, okJson(get(server, "/api/impact?project=pet-shop&target=demo.billing.BillingMapper.findAll"))
                .path("affected").asInt());
        assertEquals(1, okJson(get(server, "/api/impact?project=billing&target=demo.billing.BillingMapper.findAll"))
                .path("affected").asInt());

        JsonNode petRule = okJson(get(server, "/api/rules?project=pet-shop&url=" + sameRoute)).path("rules").get(0);
        JsonNode billingRule = okJson(get(server, "/api/rules?project=billing&url=" + sameRoute)).path("rules").get(0);
        assertEquals("pets", petRule.path("subject").asString());
        assertEquals("verified", petRule.path("status").asString());
        assertEquals("ledger", billingRule.path("subject").asString());
        assertEquals("mismatched", billingRule.path("status").asString());
        assertEquals("billing:behavior", billingRule.path("verification").get(0).path("suite").asString());

        assertFalse(okJson(get(server, "/api/routes?project=pending")).path("ready").asBoolean());
        errorJson(get(server, "/api/rules?project=pending&url=" + sameRoute), 503);
        assertFalse(Files.exists(work.resolve("not-created.db")));
        errorJson(get(server, "/api/routes?project=" + q(pets.toString())), 404);
        errorJson(get(server, "/api/flow?project=unknown&url=" + sameRoute), 404);
        errorJson(get(server, "/api/routes?project="), 404);
    }

    private static Path writeBillingProject() throws IOException {
        Path root = Files.createDirectory(work.resolve("billing-project"));
        Path java = Files.createDirectories(root.resolve("src/main/java/demo/billing"));
        Files.writeString(java.resolve("BillingController.java"), """
                package demo.billing;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;
                import org.apache.ibatis.annotations.Mapper;
                @RestController
                public class BillingController {
                    private final BillingMapper mapper;
                    public BillingController(BillingMapper mapper) { this.mapper = mapper; }
                    @GetMapping("/pets")
                    public String ledger() { return mapper.findAll(); }
                }
                @Mapper
                interface BillingMapper { String findAll(); }
                """);
        Path resources = Files.createDirectories(root.resolve("src/main/resources/demo/billing"));
        Files.writeString(resources.resolve("BillingMapper.xml"), """
                <mapper namespace="demo.billing.BillingMapper">
                    <select id="findAll">SELECT ID FROM BILLING_LEDGER</select>
                </mapper>
                """);
        return root;
    }

    private static Path verifiedProject(Path root, String id, String subject, boolean observed) throws Exception {
        Path database = work.resolve(id + ".db");
        assertRun(AppFixture.run(work, "scan", root.toString(), "--db", database.toString()));
        Store store = new Store();
        Analysis.Route route = store.load(database).routes().stream()
                .filter(r -> r.path().equals("/pets")).findFirst().orElseThrow();
        String digest = id + "-evidence";
        String time = "2026-11-30T00:00:00Z";
        var evidence = Map.of("file", route.location().file(), "line", route.location().line(),
                "target", route.methodId(), "kind", "source");
        var finding = Map.of("type", "output", "subject", subject, "condition", "", "outcome", "exists",
                "evidence", List.of(evidence));
        store.saveRules(database, store.scanId(database), route, JSON.writeValueAsString(Map.of(
                "model", "fixture", "extractedAt", time, "sourceDigest", digest, "rules", List.of(finding))));
        String suite = id + ":behavior";
        Path mapping = Files.writeString(work.resolve(id + "-mapping.json"), JSON.writeValueAsString(Map.of(
                "sourceDigest", digest, "extractedAt", time, "suite", suite, "checks", List.of(
                        Map.of("ruleNumber", 1, "caseId", "example", "expected", Map.of("exists", true))))));
        Path report = Files.writeString(work.resolve(id + "-observations.json"), JSON.writeValueAsString(Map.of(
                "sourceDigest", digest, "suite", suite, "cases", List.of(
                        Map.of("id", "example", "observed", Map.of("exists", observed))))));
        assertRun(AppFixture.run(work, "verify-rules", "GET /pets", mapping.toString(), report.toString(),
                "--db", database.toString()));
        return database;
    }

    private static void assertRun(AppFixture.Run result) {
        assertEquals(0, result.exit(), result.err());
    }

    // ---------------------------------------------------------------- missing / unreadable store

    @Test
    void missingStoreIsNotReady() throws Exception {
        JsonNode body = okJson(get(missing, "/api/routes"));
        assertFalse(body.get("ready").asBoolean());
        assertEquals(0, body.get("routes").size());
        errorJson(get(missing, "/api/flow?url=" + q("GET /pets")), 503);
        assertFalse(Files.exists(work.resolve("absent.db")), "reads must not create the store");
    }

    @Test
    void unreadableStoreIs503WithAGenericMessage() throws Exception {
        JsonNode routes = errorJson(get(broken, "/api/routes"), 503);
        assertFalse(routes.get("error").asString().contains("garbage"), routes::toString);
        errorJson(get(broken, "/api/tables?name=PET"), 503);
    }
}
