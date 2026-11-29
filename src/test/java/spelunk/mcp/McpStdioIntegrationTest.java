package spelunk.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static spelunk.testing.AppFixture.MAPPER;
import static spelunk.testing.AppFixture.SERVICE;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import spelunk.analysis.Analysis;
import spelunk.storage.Store;
import spelunk.testing.AppFixture;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Standard MCP client exchange against the real executable jar over stdio, using the official Java
 * MCP SDK client: initialize -> tools/list -> tools/call for all four PRD tools, then checks the
 * SQLite usage log (identity, tool, count; no arguments).
 */
class McpStdioIntegrationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CLIENT = "spelunk-it-client";
    private static final String USER = "synthetic-user";

    @TempDir
    static Path work;
    static Path root;
    static Path scanned;

    @BeforeAll
    static void scanFixture() throws Exception {
        root = AppFixture.writePetShop(Files.createDirectories(work.resolve("petshop")));
        scanned = work.resolve("scanned.db");
        AppFixture.Run scan = AppFixture.run(work, "scan", root.toString(), "--db", scanned.toString());
        assertEquals(0, scan.exit(), scan.err());
    }

    private static Path copyOfStore(String name) throws Exception {
        Path db = work.resolve(name);
        Files.copy(scanned, db);
        return db;
    }

    private static McpSyncClient client(Path db, List<String> stderr) {
        List<String> cmd = AppFixture.command("mcp", "--db", db.toString());
        ServerParameters params = ServerParameters.builder(cmd.get(0))
                .args(cmd.subList(1, cmd.size()))
                .addEnvVar("SPELUNK_USER", USER)
                .build();
        StdioClientTransport transport = new StdioClientTransport(params, new JacksonMcpJsonMapper(JsonMapper.builder().build()));
        transport.setStdErrorHandler(stderr::add);
        return McpClient.sync(transport)
                .clientInfo(McpSchema.Implementation.builder(CLIENT, "1.0.0").build())
                .initializationTimeout(Duration.ofSeconds(90))
                .requestTimeout(Duration.ofSeconds(60))
                .build();
    }

    private static McpSchema.CallToolResult call(McpSyncClient c, String tool, String param, String value) {
        return c.callTool(McpSchema.CallToolRequest.builder().name(tool).arguments(Map.of(param, value)).build());
    }

    private static JsonNode body(McpSchema.CallToolResult r) {
        assertFalse(Boolean.TRUE.equals(r.isError()), () -> "tool error: " + r.content());
        return JSON.readTree(((McpSchema.TextContent) r.content().get(0)).text());
    }

    @Test
    void standardClientExchangeCoversAllFourToolsAndLogsUsageWithoutArguments() throws Exception {
        Path db = copyOfStore("exchange.db");
        List<String> stderr = Collections.synchronizedList(new ArrayList<>());
        try (McpSyncClient c = client(db, stderr)) {
            McpSchema.InitializeResult init = c.initialize();
            assertEquals("spelunk", init.serverInfo().name());
            assertTrue(init.capabilities().tools() != null, "tools capability advertised");

            List<McpSchema.Tool> tools = c.listTools().tools();
            assertEquals(new TreeSet<>(McpStdioServer.TOOL_NAMES),
                    new TreeSet<>(tools.stream().map(McpSchema.Tool::name).toList()));
            for (McpSchema.Tool t : tools) {
                assertEquals(1, ((List<?>) t.inputSchema().get("required")).size(), t.name());
            }

            JsonNode flow = body(call(c, "get_api_flow", "url", "/pets"));
            assertEquals(1, flow.get("matched").asInt());
            assertEquals(MAPPER + ".findAll", flow.get("flows").get(0).get("sql").get(0).get("id").asString());

            JsonNode table = body(call(c, "find_table_usage", "table", "PET"));
            assertEquals(2, table.get("usages").size());

            JsonNode impact = body(call(c, "impact_of_change", "method", SERVICE + "#adopt(int,java.lang.String)"));
            assertEquals(1, impact.get("affected").asInt());

            JsonNode rules = body(call(c, "get_business_rules", "url", "/pets"));
            assertEquals("not_extracted", rules.get("status").asString());

            McpSchema.CallToolResult missing = c.callTool(
                    McpSchema.CallToolRequest.builder().name("get_api_flow").arguments(Map.of()).build());
            assertTrue(Boolean.TRUE.equals(missing.isError()), "the SDK rejects missing arguments before dispatch");
            McpSchema.CallToolResult blank = call(c, "get_api_flow", "url", " ");
            assertTrue(Boolean.TRUE.equals(blank.isError()), "a handler validation error is recorded in usage");
        }

        List<Store.Usage> usage = new Store().usage(db);
        assertEquals(List.of("get_api_flow", "find_table_usage", "impact_of_change", "get_business_rules", "get_api_flow"),
                usage.stream().map(Store.Usage::tool).toList());
        assertEquals(List.of(1, 2, 1, 0, 0), usage.stream().map(Store.Usage::resultCount).toList());
        assertEquals(List.of(false, false, false, false, true), usage.stream().map(Store.Usage::error).toList());
        for (Store.Usage u : usage) {
            assertEquals(CLIENT, u.clientName());
            assertEquals("1.0.0", u.clientVersion());
            assertEquals(USER, u.localUser());
        }
        String logged = dumpTable(db, "mcp_usage");
        for (String argument : List.of("/pets", "PET|", SERVICE, "#adopt")) {
            assertFalse(logged.contains(argument), "usage log must not contain tool arguments: " + argument);
        }
        assertTrue(String.join("\n", stderr).contains("serving"), "server diagnostics go to stderr: " + stderr);
    }

    @Test
    void readsStoredRulesWithSourceEvidenceWithoutInvokingAProvider() throws Exception {
        Path db = copyOfStore("rules.db");
        Store store = new Store();
        Analysis.Route route = store.load(db).routes().stream()
                .filter(r -> r.httpMethod().equals("GET") && r.path().equals("/pets"))
                .findFirst().orElseThrow();
        // Seed the persisted JSON contract independently of the application's in-memory DTOs.
        var evidence = Map.of(
                "file", route.location().file(),
                "line", route.location().line(),
                "target", route.methodId(),
                "kind", "source");
        var finding = Map.of(
                "type", "output", "subject", "pets", "condition", "",
                "outcome", "returns the pet list", "evidence", List.of(evidence));
        var extraction = Map.of(
                "model", "fixture", "extractedAt", "2026-11-29T00:00:00Z",
                "sourceDigest", "fixture-hash", "rules", List.of(finding));
        store.saveRules(db, store.scanId(db), route, JSON.writeValueAsString(extraction));

        try (McpSyncClient c = client(db, Collections.synchronizedList(new ArrayList<>()))) {
            c.initialize();
            JsonNode rules = body(call(c, "get_business_rules", "url", "GET /pets"));
            assertEquals("extracted", rules.path("status").asString());
            JsonNode rule = rules.path("rules").get(0);
            assertEquals(route.location().file(), rule.path("evidence").get(0).path("file").asString());
            assertEquals("extracted", rule.path("status").asString());
        }
    }

    @Test
    void usageLogFailureDoesNotSuppressValidToolResults() throws Exception {
        Path db = copyOfStore("readonly.db");
        assertTrue(db.toFile().setWritable(false), "could not make store read-only");
        List<String> stderr = Collections.synchronizedList(new ArrayList<>());
        try (McpSyncClient c = client(db, stderr)) {
            c.initialize();
            JsonNode flow = body(call(c, "get_api_flow", "url", "POST /pets/1/adopt"));
            assertEquals(1, flow.get("matched").asInt());
            JsonNode table = body(call(c, "find_table_usage", "table", "ADOPTION"));
            assertEquals(1, table.get("usages").size());
        } finally {
            db.toFile().setWritable(true);
        }
        assertTrue(String.join("\n", stderr).contains("usage not recorded"), "failure is reported on stderr: " + stderr);
    }

    /** Raw stdio: every stdout line is a JSON-RPC frame, and the server exits cleanly when stdin closes. */
    @Test
    @SuppressWarnings("try") // Closing stdin is the event under test.
    void stdoutCarriesOnlyJsonRpcAndServerExitsOnStdinEof() throws Exception {
        Path db = copyOfStore("raw.db");
        ProcessBuilder pb = new ProcessBuilder(AppFixture.command("mcp", "--db", db.toString()));
        pb.redirectError(work.resolve("raw.err").toFile());
        Process p = pb.start();
        try (OutputStream in = p.getOutputStream();
             BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            in.write(("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\","
                    + "\"capabilities\":{},\"clientInfo\":{\"name\":\"raw-client\",\"version\":\"0\"}}}\n").getBytes(StandardCharsets.UTF_8));
            in.flush();
            JsonNode init = JSON.readTree(out.readLine());
            assertEquals("2.0", init.get("jsonrpc").asString());
            assertEquals(1, init.get("id").asInt());
            assertEquals("spelunk", init.get("result").get("serverInfo").get("name").asString());

            in.write(("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n"
                    + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}\n").getBytes(StandardCharsets.UTF_8));
            in.flush();
            JsonNode list = JSON.readTree(out.readLine());
            assertEquals(2, list.get("id").asInt());
            assertEquals(4, list.get("result").get("tools").size());

            in.close();
            assertTrue(p.waitFor(30, TimeUnit.SECONDS), "server must exit after stdin EOF");
            assertEquals(0, p.exitValue());
            String line;
            while ((line = out.readLine()) != null) {
                if (!line.isBlank()) {
                    assertEquals("2.0", JSON.readTree(line).get("jsonrpc").asString(), "non JSON-RPC stdout: " + line);
                }
            }
        } finally {
            p.destroyForcibly();
        }
    }

    private static String dumpTable(Path db, String table) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM " + table)) {
            ResultSetMetaData md = rs.getMetaData();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                sb.append(md.getColumnName(i)).append('|');
            }
            while (rs.next()) {
                sb.append('\n');
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    sb.append(rs.getString(i)).append('|');
                }
            }
        }
        return sb.toString();
    }
}
