package spelunk.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static spelunk.testing.AppFixture.CONTROLLER;
import static spelunk.testing.AppFixture.MAPPER;

import java.io.IOException;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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

    private static String start(String name, Path store) throws Exception {
        Path err = work.resolve(name + "-err.txt");
        Path out = work.resolve(name + "-out.txt");
        ProcessBuilder pb = new ProcessBuilder(AppFixture.command(
                "web", "--server.port=0", "--spelunk.web.database=" + store))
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
