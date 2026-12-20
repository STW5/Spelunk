package spelunk.application;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import spelunk.analysis.Analysis;
import spelunk.analysis.Queries;
import spelunk.analysis.RuleSource;
import spelunk.storage.Store;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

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

    private final Store store;
    private final RuleModel ruleModel;
    private final JsonMapper json;
    private final Map<Path, Loaded> cache = new LinkedHashMap<>();

    public SpelunkService(Store store, @Lazy RuleModel ruleModel, JsonMapper json) {
        this.store = store;
        this.ruleModel = ruleModel;
        this.json = json;
    }

    // ---------------------------------------------------------------- scan

    public Result scan(Path root, Path db) throws IOException {
        return scan(root, db, Map.of());
    }

    public Result scan(Path root, Path db, Map<String, String> entries) throws IOException {
        Path absRoot = root.toAbsolutePath().normalize();
        Analysis.Report report = Analysis.scan(absRoot, entries);
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("tool", ApplicationInfo.NAME + " " + ApplicationInfo.VERSION);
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

    public Result usageSummary(Path db) throws IOException {
        List<Store.UsageSummary> summary = store.usageSummary(db);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("db", db.toString());
        body.put("summary", summary);
        return new Result(body, summary.size());
    }

    public void recordUsage(Path db, String localUser, String clientName, String clientVersion, String tool,
                            int resultCount, boolean error) throws IOException {
        store.recordUsage(db, localUser, clientName, clientVersion, tool, resultCount, error);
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
                if (Queries.isSourceSymbol(c.calleeId())) {
                    addIfPresent(evidenceIds, c.calleeId());
                }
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
                ? "no entry point matched; run routes to list available selectors"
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

    /** get_business_rules(url): reads rules from the selected scan without calling a model. */
    public synchronized Result businessRules(Path db, String url) throws IOException {
        Loaded l = load(db);
        List<Analysis.Route> routes = l.queries().getApiFlow(url).stream().map(Queries.Flow::route).toList();
        return rulesResponse(url, routes, store.loadRules(db, l.scanId(), routes));
    }

    /** Loads observation comparisons scoped to the selected routes in the current scan. */
    public synchronized Result runtimeRuns(Path db, String url) throws IOException {
        Loaded loaded = load(db);
        List<Queries.Flow> flows = loaded.queries().getApiFlow(url);
        Map<Analysis.Route, String> saved = store.loadRuns(db, loaded.scanId(),
                flows.stream().map(Queries.Flow::route).toList());
        List<RunComparison.Report> reports = new ArrayList<>();
        for (Queries.Flow flow : flows) {
            String payload = saved.get(flow.route());
            if (payload != null) {
                RunComparison.Observation observation;
                try {
                    observation = json.readerFor(RunComparison.Observation.class)
                            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue(payload);
                } catch (JacksonException e) {
                    throw new IOException("invalid saved runtime observation", e);
                }
                reports.add(RunComparison.compare(flow, observation));
            }
        }
        return runtimeResponse(url, flows.isEmpty() ? "no_match" : "not_recorded", reports);
    }

    /** Imports observations for the operator's exact handler and scan. */
    public Result recordRun(Path db, String selector, Path file) throws IOException {
        Loaded loaded;
        synchronized (this) {
            loaded = load(db);
        }
        RunComparison.Observation observation = RunComparison.read(json, file);
        if (!loaded.scanId().equals(observation.scanId())) {
            throw new IOException("runtime observation scanId does not match the current scan");
        }
        List<Queries.Flow> selected = loaded.queries().getApiFlow(selector).stream()
                .filter(flow -> observation.handler().equals(flow.route().methodId())).toList();
        if (selected.isEmpty()) {
            throw new IOException("runtime observation handler must match an entry for the supplied selector");
        }
        Queries.Flow flow = selectRuleFlow(selected, selector);
        store.saveRun(db, loaded.scanId(), flow.route(), json.writeValueAsString(observation));
        return runtimeResponse(selector, "not_recorded", List.of(RunComparison.compare(flow, observation)));
    }

    private static Result runtimeResponse(String selector, String emptyStatus, List<RunComparison.Report> reports) {
        return new Result(Map.of("url", selector, "status", reports.isEmpty() ? emptyStatus : "ready",
                "reports", reports), reports.size());
    }

    private Result rulesResponse(String url, List<Analysis.Route> routes, Map<Analysis.Route, String> stored)
            throws IOException {
        List<Object> rules = new ArrayList<>();
        List<Object> extractions = new ArrayList<>();
        for (var entry : stored.entrySet()) {
            Map<String, Object> sourceRoute = route(entry.getKey());
            BusinessRules.Extraction data = readExtraction(entry.getKey(), entry.getValue());
            Map<Integer, List<RuleVerification.Check>> checks = data.verifications().stream()
                    .collect(Collectors.groupingBy(RuleVerification.Check::ruleNumber));
            Map<String, Object> extraction = new LinkedHashMap<>();
            extraction.put("route", sourceRoute);
            extraction.put("model", data.model());
            extraction.put("extractedAt", data.extractedAt());
            extraction.put("sourceDigest", data.sourceDigest());
            if (!data.rejected().isEmpty()) {
                extraction.put("rejectedRules", data.rejected());
            }
            extractions.add(extraction);
            int ruleNumber = 0;
            for (BusinessRules.Finding finding : data.rules()) {
                Map<String, Object> rule = new LinkedHashMap<>();
                rule.put("ruleNumber", ++ruleNumber);
                rule.put("route", sourceRoute);
                rule.put("type", finding.type());
                rule.put("subject", finding.subject());
                rule.put("condition", finding.condition());
                rule.put("outcome", finding.outcome());
                rule.put("evidence", finding.evidence());
                List<RuleVerification.Check> verification = checks.get(ruleNumber);
                if (verification == null) {
                    rule.put("status", "extracted");
                } else {
                    boolean matched = verification.stream().allMatch(RuleVerification.Check::matched);
                    rule.put("status", matched ? "verified" : "mismatched");
                    rule.put("verification", verification);
                }
                rules.add(rule);
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("url", url);
        if (routes.isEmpty()) {
            body.put("status", "no_match");
        } else if (stored.isEmpty()) {
            body.put("status", "not_extracted");
            body.put("note", "run analyze with an entry selector to store AI findings for this scan");
        } else if (stored.size() < routes.size()) {
            body.put("status", "partially_extracted");
        } else {
            body.put("status", "extracted");
        }
        body.put("rules", rules);
        body.put("matchedRoutes", routes.stream().map(SpelunkService::route).toList());
        body.put("extractions", extractions);
        return new Result(body, rules.size());
    }

    /** Applies one curated mapping and one observation report to the current route extraction. */
    public Result verifyRules(Path db, String url, Path mapping, Path observations) throws IOException {
        Loaded loaded;
        synchronized (this) {
            loaded = load(db);
        }
        List<Queries.Flow> matches = loaded.queries().getApiFlow(url);
        if (matches.isEmpty()) {
            throw new IOException("no entry point matched; run routes to list available selectors");
        }
        Analysis.Route route = selectRuleFlow(matches, url).route();
        String previous = store.loadRules(db, loaded.scanId(), List.of(route)).get(route);
        if (previous == null) {
            throw new IOException("no extraction saved for this route; run extract-rules first");
        }
        BusinessRules.Extraction data = readExtraction(route, previous);
        List<RuleVerification.Check> checks = RuleVerification.compare(json, data, mapping, observations);
        var verified = data.withVerifications(checks);
        String payload = json.writeValueAsString(verified);
        store.replaceRules(db, loaded.scanId(), route, previous, payload);
        return rulesResponse(url, List.of(route), Map.of(route, payload));
    }

    private BusinessRules.Extraction readExtraction(Analysis.Route route, String payload) throws IOException {
        try {
            return json.readerFor(BusinessRules.Extraction.class)
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue(payload);
        } catch (JacksonException e) {
            throw new IOException("invalid saved extraction for " + route.httpMethod() + " " + route.path(), e);
        }
    }

    public Result extractRules(Path db, String url) throws IOException {
        Loaded loaded;
        synchronized (this) {
            loaded = load(db);
        }
        List<Queries.Flow> matches = loaded.queries().getApiFlow(url);
        if (matches.isEmpty()) {
            throw new IOException("no entry point matched; run routes to list available selectors");
        }
        Queries.Flow flow = selectRuleFlow(matches, url);
        Map<String, String> meta = store.meta(db);
        if (!loaded.scanId().equals(meta.get("scan_id"))) {
            throw new IOException("analysis changed before rule extraction; retry against the current scan");
        }
        String sourceRoot = meta.get("root");
        if (sourceRoot == null || sourceRoot.isBlank()) {
            throw new IOException("analysis root is missing; run scan with the source root first");
        }
        List<RuleSource.Snippet> source = RuleSource.collectForScan(Path.of(sourceRoot), flow, loaded.report());
        Set<String> targets = source.stream().map(RuleSource.Snippet::target).collect(Collectors.toSet());
        List<String> warnings = related(loaded.queries().diagnostics(), targets);
        BusinessRules.Extraction result = BusinessRules.extract(ruleModel, json, flow.route(), source, warnings);
        store.saveRules(db, loaded.scanId(), flow.route(), json.writeValueAsString(result));
        return businessRules(db, selector(flow.route()));
    }

    static String selector(Analysis.Route route) {
        return route.methodEntry() ? route.path() : route.httpMethod() + " " + route.path();
    }

    private static Queries.Flow selectRuleFlow(List<Queries.Flow> flows, String url) throws IOException {
        if (flows.size() == 1) {
            return flows.get(0);
        }
        String input = url.strip();
        int separator = input.indexOf(' ');
        if (separator > 0) {
            String method = input.substring(0, separator);
            String path = input.substring(separator + 1).stripLeading();
            List<Queries.Flow> exact = flows.stream()
                    .filter(flow -> method.equalsIgnoreCase(flow.route().httpMethod()) && path.equals(flow.route().path()))
                    .toList();
            if (exact.size() == 1) {
                return exact.get(0);
            }
        }
        throw new IOException("multiple routes matched; use an exact HTTP method and route path");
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
        if (r.methodEntry()) {
            m.put("kind", "method");
            m.put("selector", r.path());
            if (Analysis.isPhpSymbol(r.methodId())) {
                m.put("language", "php");
            }
        } else {
            m.put("httpMethod", r.httpMethod());
        }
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
        String entry = flow.route().methodEntry() ? flow.route().path()
                : flow.route().httpMethod() + " " + flow.route().path();
        lines.add(entry + " -> " + root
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
            boolean resolved = Queries.isSourceSymbol(callee);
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
