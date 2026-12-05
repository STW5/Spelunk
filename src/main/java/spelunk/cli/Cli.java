package spelunk.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnNotWebApplication;
import org.springframework.stereotype.Component;
import spelunk.application.SpelunkService;
import spelunk.mcp.McpStdioServer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Command-line front end. Results are JSON on stdout; errors go to stderr with exit code 1 (runtime)
 * or 2 (usage).
 *
 * <pre>
 * spelunk scan &lt;root&gt;      [--db spelunk.db] [--entry name=SymbolId]  persist the graph
 * spelunk routes              [--db ...]          stored scan summary and route list
 * spelunk flow &lt;url&gt;        [--db ...] [--tree] get_api_flow
 * spelunk table &lt;name&gt;      [--db ...]          find_table_usage
 * spelunk impact &lt;method&gt;   [--db ...]          impact_of_change
 * spelunk analyze &lt;selector&gt; [--db ...]      extract and save model findings for one entry point
 * spelunk verify-rules &lt;url&gt; &lt;mapping.json&gt; &lt;observations.json&gt; [--db ...]
 *                                                 record characterization results against stored rules
 * spelunk rules &lt;url&gt;       [--db ...]          get_business_rules (stored rules)
 * spelunk diagnostics         [--db ...]          analyzer and query diagnostics
 * spelunk usage               [--db ...]          MCP usage log summary
 * spelunk mcp                 [--db ...]          MCP server on stdio
 * </pre>
 */
@Component
@ConditionalOnNotWebApplication
public class Cli implements ApplicationRunner, ExitCodeGenerator {

    static final String DEFAULT_DB = "spelunk.db";

    static final String USAGE = String.join("\n",
            "usage: spelunk <command> [args] [--db <file>]",
            "  web [Spring options] start the HTTP dashboard",
            "  scan <root>          scan Java/MyBatis and registered PHP source entries",
            "  routes               stored scan summary and entry points",
            "  flow <selector> [--tree]  call flow, SQL and tables",
            "  table <name>         routes that read/write a table (find_table_usage)",
            "  impact <method>      routes affected by a method or SQL ID change (impact_of_change)",
            "  analyze <selector>   send reachable code to the configured model and save its findings",
            "  extract-rules <selector>  alias for analyze",
            "  verify-rules <url> <mapping.json> <observations.json>",
            "                       compare characterization observations with stored rules and save the result",
            "  rules <selector>     stored business rules",
            "  record-run <selector> <observations.json>  compare and save a recorded run",
            "  runs <selector>      read a saved run comparison",
            "  diagnostics          analyzer and query diagnostics",
            "  usage                MCP usage summary (who/tool/count; arguments are never stored)",
            "  mcp                  run the MCP server on stdio",
            "options:",
            "  --db <file>          SQLite store (default: " + DEFAULT_DB + ")",
            "  --entry <alias=SymbolId>  register a Java method, php:<callable>, or php:file:<relative-path>",
            "                       use entry:<alias> as its selector, or an HTTP method and path");

    private final SpelunkService service;
    private final McpStdioServer mcp;
    private final JsonMapper json;
    private int exitCode;

    public Cli(SpelunkService service, McpStdioServer mcp, JsonMapper json) {
        this.service = service;
        this.mcp = mcp;
        this.json = json;
    }

    @Override
    public void run(ApplicationArguments args) {
        exitCode = run(args.getSourceArgs(), System.out, System.err);
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }

    int run(String[] argv, PrintStream out, PrintStream err) {
        List<String> positional = new ArrayList<>();
        Path db = Path.of(DEFAULT_DB);
        Map<String, String> entries = new LinkedHashMap<>();
        boolean tree = false;
        for (int i = 0; i < argv.length; i++) {
            String a = argv[i];
            if (a.equals("--db")) {
                if (i + 1 >= argv.length) {
                    return usage(err, "--db needs a file");
                }
                db = Path.of(argv[++i]);
            } else if (a.startsWith("--db=")) {
                db = Path.of(a.substring("--db=".length()));
            } else if (a.equals("--entry") || a.startsWith("--entry=")) {
                if (a.equals("--entry") && (i + 1 >= argv.length || argv[i + 1].startsWith("--"))) {
                    return usage(err, "--entry needs alias=SymbolId");
                }
                String registration = a.equals("--entry") ? argv[++i] : a.substring("--entry=".length());
                int separator = registration.indexOf('=');
                if (separator <= 0 || separator == registration.length() - 1) {
                    return usage(err, "--entry needs alias=SymbolId");
                }
                String alias = registration.substring(0, separator).strip();
                if (entries.putIfAbsent(alias, registration.substring(separator + 1).strip()) != null) {
                    return usage(err, "duplicate entry alias: " + alias);
                }
            } else if (a.equals("--tree")) {
                tree = true;
            } else if (a.equals("-h") || a.equals("--help") || a.equals("help")) {
                out.println(USAGE);
                return 0;
            } else if (a.startsWith("--")) {
                return usage(err, "unknown option " + a);
            } else {
                positional.add(a);
            }
        }
        if (positional.isEmpty()) {
            return usage(err, "missing command");
        }
        String command = positional.get(0);
        if (!entries.isEmpty() && !command.equals("scan")) {
            return usage(err, "--entry is available only with scan");
        }
        List<String> rest = positional.subList(1, positional.size());
        try {
            switch (command) {
                case "scan":
                    return emit(out, service.scan(Path.of(one(rest, "root")), db, entries));
                case "routes":
                    none(rest);
                    return emit(out, service.summary(db));
                case "flow": {
                    SpelunkService.Result r = service.apiFlow(db, one(rest, "selector"));
                    if (tree) {
                        printTree(out, r);
                        return 0;
                    }
                    return emit(out, r);
                }
                case "table":
                    return emit(out, service.tableUsage(db, one(rest, "table")));
                case "impact":
                    return emit(out, service.impact(db, one(rest, "method")));
                case "rules":
                    return emit(out, service.businessRules(db, one(rest, "selector")));
                case "analyze", "extract-rules":
                    return emit(out, service.extractRules(db, one(rest, "selector")));
                case "record-run":
                    if (rest.size() != 2) {
                        throw new UsageException("expected <selector> <observations.json>");
                    }
                    return emit(out, service.recordRun(db, rest.get(0), Path.of(rest.get(1))));
                case "runs":
                    return emit(out, service.runtimeRuns(db, one(rest, "selector")));
                case "verify-rules": {
                    if (rest.size() != 3) {
                        throw new UsageException("expected <url> <mapping.json> <observations.json>");
                    }
                    return emit(out, service.verifyRules(db, rest.get(0), Path.of(rest.get(1)), Path.of(rest.get(2))));
                }
                case "diagnostics":
                    none(rest);
                    return emit(out, service.diagnostics(db));
                case "usage":
                    none(rest);
                    return emit(out, service.usageSummary(db));
                case "mcp":
                    none(rest);
                    // stdout belongs to JSON-RPC from here on; diagnostics go to stderr.
                    mcp.serve(db, System.in, out, err);
                    return 0;
                default:
                    return usage(err, "unknown command '" + command + "'");
            }
        } catch (UsageException e) {
            return usage(err, e.getMessage());
        } catch (IOException | RuntimeException e) {
            err.println("spelunk: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        }
    }

    private int emit(PrintStream out, SpelunkService.Result r) {
        out.println(json.writeValueAsString(r.body()));
        return 0;
    }

    @SuppressWarnings("unchecked")
    private static void printTree(PrintStream out, SpelunkService.Result r) {
        List<Object> flows = (List<Object>) r.body().get("flows");
        if (flows.isEmpty()) {
            out.println("no entry point matched " + r.body().get("url"));
            return;
        }
        for (Object f : flows) {
            for (Object line : (List<Object>) ((Map<String, Object>) f).get("callTree")) {
                out.println(line);
            }
            out.println();
        }
        List<Object> diags = (List<Object>) r.body().get("relatedDiagnostics");
        if (!diags.isEmpty()) {
            out.println("related diagnostics:");
            for (Object d : diags) {
                out.println("  " + d);
            }
        }
    }

    private static String one(List<String> rest, String name) {
        if (rest.size() != 1) {
            throw new UsageException("expected exactly one <" + name + "> argument");
        }
        return rest.get(0);
    }

    private static void none(List<String> rest) {
        if (!rest.isEmpty()) {
            throw new UsageException("unexpected argument " + rest);
        }
    }

    private static int usage(PrintStream err, String message) {
        err.println("spelunk: " + message);
        err.println(USAGE);
        return 2;
    }

    private static final class UsageException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }
}
