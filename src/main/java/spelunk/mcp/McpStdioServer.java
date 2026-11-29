package spelunk.mcp;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.springframework.stereotype.Component;
import spelunk.application.ApplicationInfo;
import spelunk.application.SpelunkService;
import tools.jackson.databind.json.JsonMapper;

/**
 * F5 MCP server over stdio, built on the official Java MCP SDK. Registers the four PRD tools and
 * appends one usage row per call (local user, MCP client name/version, tool, result count, error
 * flag; never the arguments). Runs until the client closes stdin.
 */
@Component
public class McpStdioServer {

    public static final String GET_API_FLOW = "get_api_flow";
    public static final String FIND_TABLE_USAGE = "find_table_usage";
    public static final String GET_BUSINESS_RULES = "get_business_rules";
    public static final String IMPACT_OF_CHANGE = "impact_of_change";
    public static final List<String> TOOL_NAMES = List.of(GET_API_FLOW, FIND_TABLE_USAGE, GET_BUSINESS_RULES, IMPACT_OF_CHANGE);

    @FunctionalInterface
    private interface Handler {
        SpelunkService.Result apply(Path db, String argument) throws IOException;
    }

    private final SpelunkService service;
    private final JsonMapper json;

    public McpStdioServer(SpelunkService service, JsonMapper json) {
        this.service = service;
        this.json = json;
    }

    /** Serves MCP over the given streams until {@code in} reaches EOF. */
    public void serve(Path db, InputStream in, OutputStream out, PrintStream log) throws InterruptedException {
        CountDownLatch eof = new CountDownLatch(1);
        InputStream watched = new FilterInputStream(in) {
            @Override
            public int read() throws IOException {
                int b = super.read();
                if (b < 0) {
                    eof.countDown();
                }
                return b;
            }

            @Override
            public int read(byte[] buf, int off, int len) throws IOException {
                int n = super.read(buf, off, len);
                if (n < 0) {
                    eof.countDown();
                }
                return n;
            }
        };
        McpJsonMapper mapper = new JacksonMcpJsonMapper(JsonMapper.builder().build());
        StdioServerTransportProvider transport = new StdioServerTransportProvider(mapper, watched, out);
        McpSyncServer server = McpServer.sync(transport)
                .serverInfo(ApplicationInfo.NAME, ApplicationInfo.VERSION)
                .jsonMapper(mapper)
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .instructions("Spelunk answers questions about a statically analyzed legacy Java web app"
                        + " (Controller -> Service -> DAO/Mapper -> MyBatis SQL -> tables). Every result carries"
                        + " file:line evidence relative to the analyzed root, or a MyBatis statement ID."
                        + " Stored business rules are extracted from source; each rule's status is extracted"
                        + " (not yet checked), verified or mismatched against recorded characterization observations.")
                .tools(toolSpecs(db, log))
                .build();
        log.println("spelunk mcp: serving " + TOOL_NAMES + " over stdio from " + db);
        eof.await();
        server.closeGracefully();
    }

    List<McpServerFeatures.SyncToolSpecification> toolSpecs(Path db, PrintStream log) {
        List<McpServerFeatures.SyncToolSpecification> specs = new ArrayList<>();
        specs.add(spec(GET_API_FLOW, "API call flow",
                "Call tree, calls, MyBatis SQL and tables for the route(s) matching a URL path. Accepts an optional"
                        + " HTTP method prefix (\"POST /orders\"), absolute URLs and Stripes-style query variants.",
                "url", "URL path, e.g. /actions/Catalog.action?viewProduct or GET /account",
                db, log, service::apiFlow));
        specs.add(spec(FIND_TABLE_USAGE, "Table usage",
                "Routes whose call flow reads or writes a table, with the SQL ID, operation and READ/WRITE access.",
                "table", "Table name, case-insensitive, optionally schema-qualified, e.g. ACCOUNT",
                db, log, service::tableUsage));
        specs.add(spec(GET_BUSINESS_RULES, "Business rules",
                "Read stored business rules and source evidence for a URL. Each rule carries ruleNumber, a"
                        + " status (extracted, verified or mismatched) and, for checked rules, the expected and"
                        + " observed characterization values. Returns not_extracted if no rules are saved for the"
                        + " matching scan. This lookup is read-only and does not invoke a model.",
                "url", "URL path of the API",
                db, log, service::businessRules));
        specs.add(spec(IMPACT_OF_CHANGE, "Impact of change",
                "Routes that can transitively reach a method or MyBatis statement. Accepts a method ID"
                        + " (pkg.Type#name(T1,T2)), pkg.Type#name for all overloads, or a statement ID (namespace.id).",
                "method", "Method ID or MyBatis statement ID",
                db, log, service::impact));
        return specs;
    }

    private McpServerFeatures.SyncToolSpecification spec(String name, String title, String description,
                                                         String param, String paramDescription,
                                                         Path db, PrintStream log, Handler handler) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", "string");
        property.put("description", paramDescription);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of(param, property));
        schema.put("required", List.of(param));
        schema.put("additionalProperties", false);
        McpSchema.Tool tool = McpSchema.Tool.builder(name, schema)
                .title(title)
                .description(description)
                .build();
        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((exchange, request) -> call(name, param, db, log, handler, exchange, request))
                .build();
    }

    private McpSchema.CallToolResult call(String tool, String param, Path db, PrintStream log, Handler handler,
                                          McpSyncServerExchange exchange, McpSchema.CallToolRequest request) {
        McpSchema.CallToolResult result;
        int count = 0;
        boolean error;
        Object raw = request.arguments() == null ? null : request.arguments().get(param);
        if (!(raw instanceof String) || ((String) raw).isBlank()) {
            result = error("missing required string argument '" + param + "'");
            error = true;
        } else {
            try {
                SpelunkService.Result r = handler.apply(db, (String) raw);
                count = r.count();
                result = McpSchema.CallToolResult.builder()
                        .addTextContent(json.writeValueAsString(r.body()))
                        .structuredContent(r.body())
                        .isError(false)
                        .build();
                error = false;
            } catch (IOException | RuntimeException e) {
                result = error(e.getMessage() == null ? e.toString() : e.getMessage());
                error = true;
            }
        }
        recordUsage(db, log, exchange, tool, count, error);
        return result;
    }

    private void recordUsage(Path db, PrintStream log, McpSyncServerExchange exchange, String tool, int count,
                             boolean error) {
        McpSchema.Implementation client = exchange == null ? null : exchange.getClientInfo();
        try {
            service.recordUsage(db, localUser(), client == null ? null : client.name(),
                    client == null ? null : client.version(), tool, count, error);
        } catch (IOException | RuntimeException e) {
            // Best effort: a broken usage log must never replace or hide a valid tool result.
            log.println("spelunk mcp: usage not recorded for " + tool + ": " + e);
        }
    }

    static String localUser() {
        String override = System.getenv("SPELUNK_USER");
        return override != null && !override.isBlank() ? override : System.getProperty("user.name");
    }

    private static McpSchema.CallToolResult error(String message) {
        return McpSchema.CallToolResult.builder().addTextContent(message).isError(true).build();
    }
}
