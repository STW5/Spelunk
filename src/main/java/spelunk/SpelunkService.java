package spelunk;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Query façade shared by the CLI and the MCP server. Loads the persisted graph from SQLite (reloading
 * when a re-scan replaces it, detected by the stored {@code scan_id}) and shapes {@link Queries} results into deterministic,
 * JSON-ready maps. Every item carries its evidence location ({@code file:line}, relative to the
 * analyzed root) or SQL ID.
 */
@Service
public class SpelunkService {

    /** A tool payload plus the number of primary results, used for usage counting. */
    public record Result(Map<String, Object> body, int count) {}

    private record Loaded(String scanId, Analysis.Report report, Queries queries) {}

    static final String RULES_MILESTONE = "M3";

    private final Store store;
    private final Map<Path, Loaded> cache = new LinkedHashMap<>();

    public SpelunkService(Store store) {
        this.store = store;
    }

    // ---------------------------------------------------------------- scan

    public Result scan(Path root, Path db) throws IOException {
        Path absRoot = root.toAbsolutePath().normalize();
        Analysis.Report report = Analysis.scan(absRoot);
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("tool", SpelunkApplication.NAME + " " + SpelunkApplication.VERSION);
        meta.put("root", absRoot.toString());
        store.save(db, report, meta);
        synchronized (this) {
            cache.remove(db.toAbsolutePath().normalize());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("db", db.toString());
        body.put("root", absRoot.toString());
        body.putAll(counts(report));
        return new Result(body, report.routes().size());
    }

    public synchronized Result summary(Path db) throws IOException {
        Loaded l = load(db);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("db", db.toString());
        body.put("meta", store.meta(db));
        body.putAll(counts(l.report()));
        List<Object> routes = new ArrayList<>();
        for (Analysis.Route r : l.report().routes()) {
            routes.add(route(r));
        }
        body.put("routeList", routes);
        return new Result(body, routes.size());
    }

    public synchronized Result diagnostics(Path db) throws IOException {
        Loaded l = load(db);
        List<String> all = l.queries().diagnostics();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("db", db.toString());
        body.put("count", all.size());
        body.put("diagnostics", all);
        return new Result(body, all.size());
    }

    // ---------------------------------------------------------------- the four PRD tools

    /** get_api_flow(url): call tree, calls, SQL and tables for every route matching {@code url}. */
    public synchronized Result apiFlow(Path db, String url) throws IOException {
        Loaded l = load(db);
        List<Queries.Flow> flows = l.queries().getApiFlow(url);
        List<Object> out = new ArrayList<>();
        Set<String> evidenceIds = new LinkedHashSet<>();
        for (Queries.Flow f : flows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("route", route(f.route()));
            m.put("callTree", callTree(f));
            List<Object> calls = new ArrayList<>();
            for (Analysis.Call c : f.calls()) {
                calls.add(call(c));
                addIfPresent(evidenceIds, c.callerId());
            }
            m.put("calls", calls);
            List<Object> sql = new ArrayList<>();
            Map<String, Map<String, Object>> tables = new LinkedHashMap<>();
            for (Analysis.Sql s : f.sql()) {
                sql.add(sql(s, true));
                addIfPresent(evidenceIds, s.id());
                for (Analysis.TableAccess t : s.tables()) {
                    Map<String, Object> tm = tables.computeIfAbsent(t.table() + "|" + t.access(), k -> {
                        Map<String, Object> x = new LinkedHashMap<>();
                        x.put("table", t.table());
                        x.put("access", t.access());
                        x.put("sqlIds", new ArrayList<String>());
                        return x;
                    });
                    @SuppressWarnings("unchecked")
                    List<String> ids = (List<String>) tm.get("sqlIds");
                    if (!ids.contains(s.id())) {
                        ids.add(s.id());
                    }
                }
            }
            m.put("sql", sql);
            m.put("tables", new ArrayList<>(tables.values()));
            addIfPresent(evidenceIds, f.route().methodId());
            out.add(m);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("url", url);
        body.put("matched", flows.size());
        body.put("flows", out);
        body.put("relatedDiagnostics", related(l.queries().diagnostics(), evidenceIds));
        body.put("note", flows.isEmpty()
                ? "no route matched; try `routes` to list extracted routes"
                : "static analysis only; locations are relative to the analyzed root");
        return new Result(body, flows.size());
    }

    /** find_table_usage(table): routes whose flow reads or writes {@code table}. */
    public synchronized Result tableUsage(Path db, String table) throws IOException {
        Loaded l = load(db);
        List<Queries.TableUsage> usages = l.queries().findTableUsage(table);
        List<Object> out = new ArrayList<>();
        Set<String> routeKeys = new LinkedHashSet<>();
        Set<String> evidenceIds = new LinkedHashSet<>();
        for (Queries.TableUsage u : usages) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("route", route(u.route()));
            m.put("table", u.access().table());
            m.put("access", u.access().access());
            m.put("sqlId", u.sql().id());
            m.put("operation", u.sql().operation());
            m.put("sqlAt", at(u.sql().location()));
            out.add(m);
            routeKeys.add(u.route().httpMethod() + " " + u.route().path() + " " + u.route().methodId());
            addIfPresent(evidenceIds, u.sql().id());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("table", table);
        body.put("routes", routeKeys.size());
        body.put("usages", out);
        body.put("relatedDiagnostics", related(l.queries().diagnostics(), evidenceIds));
        return new Result(body, out.size());
    }

    /** impact_of_change(method): routes that can reach a method ID or MyBatis statement ID. */
    public synchronized Result impact(Path db, String method) throws IOException {
        Loaded l = load(db);
        List<Analysis.Route> routes = l.queries().impactOfChange(method);
        List<Object> out = new ArrayList<>();
        for (Analysis.Route r : routes) {
            out.add(route(r));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("target", method);
        body.put("affected", out.size());
        body.put("routes", out);
        body.put("note", out.isEmpty()
                ? "no route reaches this target, or it is not a known method ID (pkg.Type#name(T1,T2)) or SQL ID"
                : "over-approximates on ambiguous overloads; see diagnostics");
        return new Result(body, out.size());
    }

    /** get_business_rules(url): F2 is not implemented before M3, so rules are reported unavailable. */
    public synchronized Result businessRules(Path db, String url) throws IOException {
        Loaded l = load(db);
        List<Object> matched = new ArrayList<>();
        for (Queries.Flow f : l.queries().getApiFlow(url)) {
            matched.add(route(f.route()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("url", url);
        body.put("status", "unavailable");
        body.put("availableFrom", RULES_MILESTONE);
        body.put("reason", "F2 business-rule extraction is not implemented yet; no rule is reported as"
                + " extracted, verified or mismatched. Use get_api_flow for the statically extracted flow.");
        body.put("rules", List.of());
        body.put("matchedRoutes", matched);
        return new Result(body, 0);
    }

    // ---------------------------------------------------------------- shaping

    static Map<String, Object> counts(Analysis.Report report) {
        Set<String> tables = new HashSet<>();
        for (Analysis.Sql s : report.sql()) {
            for (Analysis.TableAccess t : s.tables()) {
                tables.add(t.table());
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("routes", report.routes().size());
        m.put("calls", report.calls().size());
        m.put("sql", report.sql().size());
        m.put("tables", tables.size());
        m.put("diagnostics", report.diagnostics().size());
        return m;
    }

    private static Map<String, Object> route(Analysis.Route r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("httpMethod", r.httpMethod());
        m.put("path", r.path());
        m.put("handler", r.methodId());
        m.put("at", at(r.location()));
        return m;
    }

    private static Map<String, Object> call(Analysis.Call c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("caller", c.callerId());
        m.put("callee", c.calleeId());
        m.put("at", at(c.location()));
        return m;
    }

    private static Map<String, Object> sql(Analysis.Sql s, boolean withText) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.id());
        m.put("operation", s.operation());
        m.put("at", at(s.location()));
        List<Object> tables = new ArrayList<>();
        for (Analysis.TableAccess t : s.tables()) {
            Map<String, Object> tm = new LinkedHashMap<>();
            tm.put("table", t.table());
            tm.put("access", t.access());
            tables.add(tm);
        }
        m.put("tables", tables);
        if (withText) {
            m.put("text", s.text());
        }
        return m;
    }

    /**
     * Indented call tree from the route handler. Each method is expanded once; repeats are marked
     * so cycles terminate. SQL lines are attached where a callee is the statement ID or maps to it by
     * {@code declaringType.methodName}.
     */
    static List<String> callTree(Queries.Flow flow) {
        Map<String, List<Analysis.Call>> byCaller = new LinkedHashMap<>();
        for (Analysis.Call c : flow.calls()) {
            byCaller.computeIfAbsent(c.callerId(), k -> new ArrayList<>()).add(c);
        }
        Map<String, Analysis.Sql> sqlById = new LinkedHashMap<>();
        for (Analysis.Sql s : flow.sql()) {
            sqlById.putIfAbsent(s.id(), s);
        }
        List<String> lines = new ArrayList<>();
        String root = flow.route().methodId();
        lines.add(flow.route().httpMethod() + " " + flow.route().path() + " -> " + root
                + " (" + at(flow.route().location()) + ")");
        Set<String> expanded = new HashSet<>();
        if (root != null) {
            expanded.add(root);
            appendSql(lines, 1, root, sqlById);
            appendChildren(lines, 1, root, byCaller, sqlById, expanded);
        }
        return lines;
    }

    private static void appendChildren(List<String> lines, int depth, String caller,
                                       Map<String, List<Analysis.Call>> byCaller,
                                       Map<String, Analysis.Sql> sqlById, Set<String> expanded) {
        for (Analysis.Call c : byCaller.getOrDefault(caller, List.of())) {
            String callee = c.calleeId();
            String indent = "  ".repeat(depth);
            Analysis.Sql direct = callee == null ? null : sqlById.get(callee);
            if (direct != null) {
                lines.add(indent + sqlLine(direct) + " (call at " + at(c.location()) + ")");
                continue;
            }
            boolean resolved = Queries.isMethodId(callee);
            boolean first = resolved && expanded.add(callee);
            String suffix = !resolved ? " [unresolved]" : first ? "" : " [already shown]";
            lines.add(indent + callee + " (" + at(c.location()) + ")" + suffix);
            if (first) {
                appendSql(lines, depth + 1, callee, sqlById);
                appendChildren(lines, depth + 1, callee, byCaller, sqlById, expanded);
            }
        }
    }

    private static void appendSql(List<String> lines, int depth, String method, Map<String, Analysis.Sql> sqlById) {
        if (!Queries.isMethodId(method)) {
            return;
        }
        Analysis.Sql s = sqlById.get(Queries.sqlKey(method));
        if (s != null) {
            lines.add("  ".repeat(depth) + sqlLine(s));
        }
    }

    private static String sqlLine(Analysis.Sql s) {
        List<String> t = new ArrayList<>();
        for (Analysis.TableAccess a : s.tables()) {
            t.add(a.table() + ":" + a.access());
        }
        return "SQL " + s.id() + " [" + s.operation() + "] " + t + " (" + at(s.location()) + ")";
    }

    static String at(Analysis.Location loc) {
        return loc == null ? null : loc.file() + ":" + loc.line();
    }

    private static List<String> related(List<String> diagnostics, Set<String> ids) {
        List<String> out = new ArrayList<>();
        if (ids.isEmpty()) {
            return out;
        }
        for (String d : diagnostics) {
            for (String id : ids) {
                if (d != null && d.contains(id)) {
                    out.add(d);
                    break;
                }
            }
        }
        return out;
    }

    private static void addIfPresent(Set<String> set, String value) {
        if (value != null && !value.isBlank()) {
            set.add(value);
        }
    }

    // ---------------------------------------------------------------- loading

    private Loaded load(Path db) throws IOException {
        Path key = db.toAbsolutePath().normalize();
        String scanId = store.scanId(key); // throws the readable "run scan first" error
        Loaded cached = cache.get(key);
        if (cached != null && cached.scanId().equals(scanId)) {
            return cached;
        }
        Analysis.Report report = store.load(key);
        Loaded fresh = new Loaded(scanId, report, new Queries(report));
        cache.put(key, fresh);
        return fresh;
    }
}
