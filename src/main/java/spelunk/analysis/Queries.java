package spelunk.analysis;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * M2 query layer over an {@link Analysis.Report}. Pure in-memory; no I/O.
 *
 * <p>Edges are taken as-is from the report. A call whose callee is neither a parseable method ID
 * ({@code fq.Class#name(T1,T2)}) nor a known SQL ID is treated as unresolved: it is kept in the
 * flow as evidence, never traversed, and reported via {@link #diagnostics()}. A method maps to a
 * MyBatis statement by {@code declaringClass + "." + methodName}; if several known overloads map
 * to the same statement, or a statement ID is declared more than once, the link is withheld from
 * flows/table usage and reported as a diagnostic instead.
 */
public final class Queries {

    public record Flow(Analysis.Route route, List<Analysis.Call> calls, List<Analysis.Sql> sql) {
        public Flow {
            calls = List.copyOf(calls);
            sql = List.copyOf(sql);
        }
    }

    public record TableUsage(Analysis.Route route, Analysis.Sql sql, Analysis.TableAccess access) {}

    private static final Pattern SCHEME_HOST = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*://[^/?#]*");
    private static final Pattern HTTP_METHOD_PREFIX = Pattern.compile("^([A-Za-z]+)\\s+(\\S.*)$");

    private final List<Analysis.Route> routes;
    private final Map<String, List<Analysis.Call>> outgoing = new LinkedHashMap<>();
    private final Map<String, Set<String>> incoming = new LinkedHashMap<>();
    private final Set<String> knownMethods = new LinkedHashSet<>();
    private final Map<String, List<Analysis.Sql>> sqlById = new LinkedHashMap<>();
    /** Unambiguous method -> statement links used for flows and table usage. */
    private final Map<String, Analysis.Sql> sqlByMethod = new LinkedHashMap<>();
    /** All candidate methods per statement ID (conservative; used for impact analysis). */
    private final Map<String, List<String>> methodsBySqlId = new LinkedHashMap<>();
    private final List<String> diagnostics = new ArrayList<>();
    private final Map<Analysis.Route, Flow> flowCache = new ConcurrentHashMap<>();

    public Queries(Analysis.Report report) {
        if (report == null) {
            throw new IllegalArgumentException("report must not be null");
        }
        this.routes = List.copyOf(new LinkedHashSet<>(nullSafe(report.routes())));
        if (report.diagnostics() != null) {
            diagnostics.addAll(report.diagnostics());
        }
        indexSql(nullSafe(report.sql()));
        for (Analysis.Route route : routes) {
            if (isSourceSymbol(route.methodId())) {
                knownMethods.add(route.methodId());
            } else {
                diagnostics.add("queries: route " + describe(route) + " has unparseable handler '"
                        + route.methodId() + "'; flow will be empty");
            }
        }
        indexCalls(nullSafe(report.calls()));
        linkSql();
    }

    /** Diagnostics from the report plus those raised while indexing it. */
    public List<String> diagnostics() {
        return Collections.unmodifiableList(diagnostics);
    }

    /**
     * Flows for every route matching {@code path}. A selector starting with {@code entry:} matches a
     * registered Java entry point exactly. For HTTP routes, accepts an optional HTTP method prefix
     * ({@code "POST /orders/1"}), absolute URLs, trailing slashes, ;jsessionid and query strings.
     * Literal path matches win over pattern matches ({@code {id}}, {@code *}, {@code **}). Route
     * variants that differ only in query keys (e.g. Stripes {@code ?viewCategory}) are all
     * returned when the input has no query, otherwise only those whose keys are all present.
     */
    public List<Flow> getApiFlow(String path) {
        List<Flow> result = new ArrayList<>();
        for (Analysis.Route route : matchRoutes(path)) {
            result.add(flowFor(route));
        }
        return result;
    }

    /**
     * Routes whose flow reaches a statement touching {@code table}. Matching is case-insensitive,
     * ignores identifier quoting, and compares by qualified-name suffix: {@code account} matches
     * {@code jpetstore.ACCOUNT}; {@code jpetstore.account} matches {@code ACCOUNT} (schema
     * unknown) but not {@code other.ACCOUNT}.
     */
    public List<TableUsage> findTableUsage(String table) {
        List<String> wanted = tableSegments(table);
        if (wanted.isEmpty()) {
            return List.of();
        }
        Set<TableUsage> result = new LinkedHashSet<>();
        for (Analysis.Route route : routes) {
            for (Analysis.Sql sql : flowFor(route).sql()) {
                for (Analysis.TableAccess access : nullSafe(sql.tables())) {
                    if (access != null && tableMatches(wanted, tableSegments(access.table()))) {
                        result.add(new TableUsage(route, sql, access));
                    }
                }
            }
        }
        return new ArrayList<>(result);
    }

    /**
     * Routes that can transitively reach {@code methodId}. Accepts an exact method ID, a
     * {@code Class#name} without parameters (all known overloads), a signature whose parameter
     * types differ only by package qualification, or a MyBatis statement ID. Over-approximates on
     * ambiguity, which is the safe direction for impact analysis.
     */
    public List<Analysis.Route> impactOfChange(String methodId) {
        Set<String> starts = resolveTargets(methodId);
        if (starts.isEmpty()) {
            return List.of();
        }
        Set<String> visited = new HashSet<>(starts);
        Deque<String> queue = new ArrayDeque<>(starts);
        while (!queue.isEmpty()) {
            String node = queue.poll();
            for (String caller : incoming.getOrDefault(node, Set.of())) {
                if (visited.add(caller)) {
                    queue.add(caller);
                }
            }
        }
        List<Analysis.Route> result = new ArrayList<>();
        for (Analysis.Route route : routes) {
            if (route.methodId() != null && visited.contains(route.methodId())) {
                result.add(route);
            }
        }
        return result;
    }

    // ---------------------------------------------------------------- indexing

    private void indexSql(List<Analysis.Sql> sqls) {
        for (Analysis.Sql sql : sqls) {
            if (sql == null || sql.id() == null || sql.id().isBlank()) {
                diagnostics.add("queries: SQL statement without id at " + describe(sql == null ? null : sql.location()));
                continue;
            }
            sqlById.computeIfAbsent(sql.id(), k -> new ArrayList<>()).add(sql);
        }
        for (Map.Entry<String, List<Analysis.Sql>> e : sqlById.entrySet()) {
            if (e.getValue().size() > 1) {
                List<String> where = new ArrayList<>();
                for (Analysis.Sql s : e.getValue()) {
                    where.add(describe(s.location()));
                }
                diagnostics.add("queries: ambiguous SQL id '" + e.getKey() + "' declared " + e.getValue().size()
                        + " times " + where + "; not linked");
            }
        }
    }

    private void indexCalls(List<Analysis.Call> calls) {
        for (Analysis.Call call : calls) {
            if (call == null || call.callerId() == null) {
                continue;
            }
            outgoing.computeIfAbsent(call.callerId(), k -> new ArrayList<>()).add(call);
            if (isSourceSymbol(call.callerId())) {
                knownMethods.add(call.callerId());
            }
            String callee = call.calleeId();
            if (isSourceSymbol(callee)) {
                knownMethods.add(callee);
            } else if (callee == null || !sqlById.containsKey(callee)) {
                diagnostics.add("queries: unresolved callee '" + callee + "' from " + call.callerId()
                        + " at " + describe(call.location()) + "; not traversed");
                continue;
            }
            incoming.computeIfAbsent(callee, k -> new LinkedHashSet<>()).add(call.callerId());
        }
    }

    private void linkSql() {
        Map<String, List<String>> methodsByKey = new LinkedHashMap<>();
        for (String method : knownMethods) {
            if (isMethodId(method)) {
                methodsByKey.computeIfAbsent(sqlKey(method), k -> new ArrayList<>()).add(method);
            }
        }
        for (Map.Entry<String, List<String>> e : methodsByKey.entrySet()) {
            List<Analysis.Sql> sqls = sqlById.get(e.getKey());
            if (sqls == null) {
                continue;
            }
            methodsBySqlId.put(e.getKey(), e.getValue());
            if (sqls.size() > 1) {
                continue; // already reported as ambiguous SQL id
            }
            if (e.getValue().size() > 1) {
                diagnostics.add("queries: ambiguous mapping to SQL id '" + e.getKey() + "' from overloads "
                        + new TreeSet<>(e.getValue()) + "; not linked");
                continue;
            }
            sqlByMethod.put(e.getValue().get(0), sqls.get(0));
        }
    }

    // ---------------------------------------------------------------- flows

    private Flow flowFor(Analysis.Route route) {
        return flowCache.computeIfAbsent(route, this::computeFlow);
    }

    private Flow computeFlow(Analysis.Route route) {
        Set<Analysis.Call> calls = new LinkedHashSet<>();
        Set<Analysis.Sql> sqls = new LinkedHashSet<>();
        if (!isSourceSymbol(route.methodId())) {
            return new Flow(route, List.of(), List.of());
        }
        Set<String> visited = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        visited.add(route.methodId());
        queue.add(route.methodId());
        while (!queue.isEmpty()) {
            String method = queue.poll();
            Analysis.Sql mapped = sqlByMethod.get(method);
            if (mapped != null) {
                sqls.add(mapped);
            }
            for (Analysis.Call call : outgoing.getOrDefault(method, List.of())) {
                calls.add(call);
                String callee = call.calleeId();
                List<Analysis.Sql> direct = callee == null ? null : sqlById.get(callee);
                if (direct != null && direct.size() == 1) {
                    sqls.add(direct.get(0));
                }
                if (isSourceSymbol(callee) && visited.add(callee)) {
                    queue.add(callee);
                }
            }
        }
        return new Flow(route, new ArrayList<>(calls), new ArrayList<>(sqls));
    }

    // ---------------------------------------------------------------- route matching

    private List<Analysis.Route> matchRoutes(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) {
            return List.of();
        }
        String input = rawInput.trim();
        if (input.startsWith(Analysis.ENTRY_PREFIX)) {
            return routes.stream().filter(route -> route.methodEntry() && input.equals(route.path())).toList();
        }
        return matchHttpRoutes(input);
    }

    private List<Analysis.Route> matchHttpRoutes(String input) {
        String httpMethod = null;
        java.util.regex.Matcher m = HTTP_METHOD_PREFIX.matcher(input);
        if (m.matches() && !m.group(1).contains("/")) {
            httpMethod = m.group(1).toUpperCase(Locale.ROOT);
            input = m.group(2).trim();
        }
        ParsedPath query = ParsedPath.parse(input);

        List<Analysis.Route> literal = new ArrayList<>();
        List<Analysis.Route> pattern = new ArrayList<>();
        for (Analysis.Route route : routes) {
            if (route.path() == null || route.methodEntry() || !methodMatches(httpMethod, route.httpMethod())) {
                continue;
            }
            ParsedPath candidate = ParsedPath.parse(route.path());
            if (candidate.path.equals(query.path)) {
                literal.add(route);
            } else if (pathPatternMatches(candidate.segments(), 0, query.segments(), 0)) {
                pattern.add(route);
            }
        }
        return selectVariants(literal.isEmpty() ? pattern : literal, query);
    }

    private static List<Analysis.Route> selectVariants(List<Analysis.Route> matched, ParsedPath query) {
        if (query.queryKeys.isEmpty()) {
            return matched;
        }
        List<Analysis.Route> keyed = new ArrayList<>();
        List<Analysis.Route> unkeyed = new ArrayList<>();
        for (Analysis.Route route : matched) {
            Set<String> keys = ParsedPath.parse(route.path()).queryKeys;
            if (keys.isEmpty()) {
                unkeyed.add(route);
            } else if (query.queryKeys.containsAll(keys)) {
                keyed.add(route);
            }
        }
        return keyed.isEmpty() ? unkeyed : keyed;
    }

    private static boolean methodMatches(String wanted, String routeMethod) {
        if (wanted == null || routeMethod == null || routeMethod.isBlank()) {
            return true;
        }
        String rm = routeMethod.trim().toUpperCase(Locale.ROOT);
        return rm.equals("ANY") || rm.equals("*") || rm.equals("ALL") || rm.equals(wanted);
    }

    private static boolean pathPatternMatches(String[] pat, int i, String[] in, int j) {
        if (i == pat.length) {
            return j == in.length;
        }
        String p = pat[i];
        if (p.equals("**")) {
            for (int k = j; k <= in.length; k++) {
                if (pathPatternMatches(pat, i + 1, in, k)) {
                    return true;
                }
            }
            return false;
        }
        if (j == in.length) {
            return false;
        }
        return segmentMatches(p, in[j]) && pathPatternMatches(pat, i + 1, in, j + 1);
    }

    private static boolean segmentMatches(String pattern, String value) {
        if (pattern.indexOf('{') < 0 && pattern.indexOf('*') < 0) {
            return pattern.equals(value);
        }
        StringBuilder regex = new StringBuilder();
        StringBuilder literal = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (depth > 0) {
                if (c == '{') {
                    depth++;
                } else if (c == '}' && --depth == 0) {
                    regex.append("[^/]+");
                }
            } else if (c == '{') {
                regex.append(Pattern.quote(literal.toString()));
                literal.setLength(0);
                depth = 1;
            } else if (c == '*') {
                regex.append(Pattern.quote(literal.toString()));
                literal.setLength(0);
                regex.append("[^/]*");
            } else {
                literal.append(c);
            }
        }
        if (depth > 0) {
            return pattern.equals(value); // malformed template; compare literally
        }
        regex.append(Pattern.quote(literal.toString()));
        return value.matches(regex.toString());
    }

    private record ParsedPath(String path, Set<String> queryKeys) {
        static ParsedPath parse(String raw) {
            String s = SCHEME_HOST.matcher(raw.trim()).replaceFirst("");
            int hash = s.indexOf('#');
            if (hash >= 0) {
                s = s.substring(0, hash);
            }
            Set<String> keys = new LinkedHashSet<>();
            int q = s.indexOf('?');
            if (q >= 0) {
                for (String part : s.substring(q + 1).split("&")) {
                    int eq = part.indexOf('=');
                    String key = (eq >= 0 ? part.substring(0, eq) : part).trim();
                    if (!key.isEmpty()) {
                        keys.add(key);
                    }
                }
                s = s.substring(0, q);
            }
            StringBuilder path = new StringBuilder();
            for (String seg : s.split("/")) {
                int semi = seg.indexOf(';');
                String clean = semi >= 0 ? seg.substring(0, semi) : seg;
                if (!clean.isEmpty()) {
                    path.append('/').append(clean);
                }
            }
            return new ParsedPath(path.length() == 0 ? "/" : path.toString(), keys);
        }

        String[] segments() {
            return path.equals("/") ? new String[0] : path.substring(1).split("/");
        }
    }

    // ---------------------------------------------------------------- impact targets

    private Set<String> resolveTargets(String raw) {
        Set<String> targets = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return targets;
        }
        String id = raw.trim();
        if (Analysis.isPhpSymbol(id)) {
            id = PhpFlow.normalize(id);
        }
        if (knownMethods.contains(id)) {
            targets.add(id);
            return targets;
        }
        if (sqlById.containsKey(id) || methodsBySqlId.containsKey(id)) {
            targets.add(id); // direct statement-ID callers
            targets.addAll(methodsBySqlId.getOrDefault(id, List.of()));
            return targets;
        }
        int hash = id.indexOf('#');
        if (hash <= 0) {
            return targets;
        }
        if (id.indexOf('(', hash) < 0) {
            String prefix = id + "(";
            for (String method : knownMethods) {
                if (method.startsWith(prefix)) {
                    targets.add(method);
                }
            }
            return targets;
        }
        String wanted = simpleSignature(id);
        for (String method : knownMethods) {
            if (isMethodId(method) && simpleSignature(method).equals(wanted)) {
                targets.add(method);
            }
        }
        return targets;
    }

    /** Class#name(T1,T2) with parameter types reduced to simple names, generics and spaces removed. */
    static String simpleSignature(String methodId) {
        int open = methodId.indexOf('(');
        int close = methodId.lastIndexOf(')');
        if (open < 0 || close < open) {
            return methodId;
        }
        String params = stripGenerics(methodId.substring(open + 1, close));
        List<String> simple = new ArrayList<>();
        for (String p : params.split(",")) {
            String t = p.replace(" ", "");
            if (t.isEmpty()) {
                continue;
            }
            String suffix = "";
            if (t.endsWith("...")) {
                suffix = "...";
                t = t.substring(0, t.length() - 3);
            }
            while (t.endsWith("[]")) {
                suffix = "[]" + suffix;
                t = t.substring(0, t.length() - 2);
            }
            int dot = Math.max(t.lastIndexOf('.'), t.lastIndexOf('$'));
            simple.add(t.substring(dot + 1) + suffix);
        }
        return methodId.substring(0, open) + "(" + String.join(",", simple) + ")";
    }

    private static String stripGenerics(String s) {
        StringBuilder out = new StringBuilder();
        int depth = 0;
        for (char c : s.toCharArray()) {
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                depth = Math.max(0, depth - 1);
            } else if (depth == 0) {
                out.append(c);
            }
        }
        return out.toString();
    }

    // ---------------------------------------------------------------- tables

    /** Applies the same case, quoting and qualification rules as table usage lookup. */
    public static boolean sameTableName(String observed, String analyzed) {
        return tableMatches(tableSegments(observed), tableSegments(analyzed));
    }

    private static List<String> tableSegments(String table) {
        if (table == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String seg : table.trim().split("\\.")) {
            String clean = seg.replace("`", "").replace("\"", "").replace("[", "").replace("]", "")
                    .trim().toLowerCase(Locale.ROOT);
            if (!clean.isEmpty()) {
                out.add(clean);
            }
        }
        return out;
    }

    /** True if the shorter qualified name is a segment-suffix of the longer one. */
    private static boolean tableMatches(List<String> a, List<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        int n = Math.min(a.size(), b.size());
        for (int k = 1; k <= n; k++) {
            if (!a.get(a.size() - k).equals(b.get(b.size() - k))) {
                return false;
            }
        }
        return true;
    }

    // ---------------------------------------------------------------- helpers

    public static boolean isMethodId(String id) {
        if (id == null || Analysis.isPhpSymbol(id)) {
            return false;
        }
        int hash = id.indexOf('#');
        int open = id.indexOf('(', hash + 1);
        return hash > 0 && open > hash + 1 && id.endsWith(")");
    }

    public static boolean isSourceSymbol(String id) {
        return isMethodId(id) || Analysis.isPhpSymbol(id);
    }

    public static String sqlKey(String methodId) {
        int hash = methodId.indexOf('#');
        int open = methodId.indexOf('(', hash);
        return methodId.substring(0, hash) + "." + methodId.substring(hash + 1, open);
    }

    private static <T> List<T> nullSafe(List<T> list) {
        return list == null ? List.of() : list;
    }

    private static String describe(Analysis.Location location) {
        return location == null ? "<unknown>" : location.file() + ":" + location.line();
    }

    private static String describe(Analysis.Route route) {
        return route.httpMethod() + " " + route.path() + " (" + describe(route.location()) + ")";
    }
}
