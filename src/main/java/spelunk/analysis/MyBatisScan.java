package spelunk.analysis;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.Locator;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Static scanner for MyBatis mapper XML files.
 *
 * <p>Uses the JDK SAX parser (with a {@link Locator} for line numbers) and never resolves external
 * DTDs or entities. Each {@code select/insert/update/delete} becomes an {@link Analysis.Sql} with a
 * qualified {@code namespace.id}, the rendered SQL text (includes expanded, all dynamic branches
 * merged) and the tables it reads or writes. Anything the scanner had to approximate is reported
 * as a deterministic diagnostic prefixed with {@code "mybatis: "}.
 */
public final class MyBatisScan {
    private MyBatisScan() {}

    private static final Set<String> STATEMENTS = Set.of("select", "insert", "update", "delete");
    private static final Set<String> DYNAMIC = Set.of(
            "if", "choose", "when", "otherwise", "where", "set", "trim", "foreach", "bind");
    private static final Set<String> IBATIS_STATEMENTS =
            Set.of("select", "insert", "update", "delete", "statement", "procedure");
    private static final Pattern PROPERTY = Pattern.compile("\\$\\{([^}]*)}");

    public static void scan(Path root, List<Analysis.Sql> sql, List<String> diagnostics) throws IOException {
        Path base = root.toAbsolutePath().normalize();
        List<Mapper> mappers = new ArrayList<>();
        for (Path file : mapperCandidates(base, diagnostics)) {
            String rel = relative(base, file);
            Node doc;
            try {
                doc = parse(file);
            } catch (SAXParseException e) {
                diagnostics.add("mybatis: " + rel + ":" + Math.max(e.getLineNumber(), 0)
                        + ": XML parse error: " + oneLine(e.getMessage()));
                continue;
            } catch (SAXException e) {
                diagnostics.add("mybatis: " + rel + ":0: XML parse error: " + oneLine(e.getMessage()));
                continue;
            }
            if ("sqlMap".equals(doc.name)) {
                long statements = doc.elements().stream().filter(e -> IBATIS_STATEMENTS.contains(e.name)).count();
                String ns = doc.attrs.getOrDefault("namespace", "").trim();
                diagnostics.add("mybatis: " + rel + ":" + doc.line + ": unsupported iBatis 2 <sqlMap"
                        + (ns.isEmpty() ? "" : " namespace=\"" + ns + "\"") + ">; " + statements
                        + " statement(s) not analyzed");
                continue;
            }
            if (!"mapper".equals(doc.name)) {
                continue; // e.g. mybatis-config.xml, sql-map-config.xml (<sqlMapConfig>)
            }
            String namespace = doc.attrs.getOrDefault("namespace", "").trim();
            if (namespace.isEmpty()) {
                diagnostics.add("mybatis: " + rel + ":" + doc.line + ": mapper without namespace skipped");
                continue;
            }
            mappers.add(new Mapper(rel, namespace, doc));
        }

        // Pass 1: collect <sql> fragments across all mappers so cross-namespace includes resolve.
        Map<String, Fragment> fragments = new HashMap<>();
        for (Mapper m : mappers) {
            for (Node child : m.root.elements()) {
                if (!"sql".equals(child.name)) {
                    continue;
                }
                String id = child.attrs.getOrDefault("id", "").trim();
                if (id.isEmpty()) {
                    diagnostics.add("mybatis: " + m.file + ":" + child.line + ": <sql> without id ignored");
                    continue;
                }
                String qid = m.namespace + "." + id;
                if (fragments.putIfAbsent(qid, new Fragment(m, child)) != null) {
                    diagnostics.add("mybatis: " + m.file + ":" + child.line + ": duplicate <sql> id '" + qid
                            + "', first definition kept");
                }
            }
        }

        // Pass 2: statements in file order, document order.
        for (Mapper m : mappers) {
            Set<String> seen = new LinkedHashSet<>();
            for (Node child : m.root.elements()) {
                if (!STATEMENTS.contains(child.name)) {
                    continue;
                }
                String id = child.attrs.getOrDefault("id", "").trim();
                String where = m.file + ":" + child.line;
                if (id.isEmpty()) {
                    diagnostics.add("mybatis: " + where + ": <" + child.name + "> without id ignored");
                    continue;
                }
                String qid = m.namespace + "." + id;
                if (!seen.add(qid)) {
                    diagnostics.add("mybatis: " + where + ": duplicate statement id '" + qid + "'");
                }
                Render r = new Render(m, fragments, qid, where, diagnostics);
                r.children(child, Map.of(), new ArrayDeque<>());
                String text = normalize(r.out.toString());

                Map<String, Set<String>> access = new LinkedHashMap<>();
                Set<String> unsupported = new LinkedHashSet<>();
                if ("CALLABLE".equalsIgnoreCase(child.attrs.getOrDefault("statementType", "").trim())) {
                    unsupported.add("callable statement");
                }
                Tables.extract(text, access, unsupported, Tables.STATEMENT_VERBS);
                for (String keySql : r.selectKeys) {
                    Map<String, Set<String>> keyAccess = new LinkedHashMap<>();
                    Tables.extract(normalize(keySql), keyAccess, unsupported, Tables.SELECT_KEY_VERBS);
                    keyAccess.keySet().forEach(t -> access.computeIfAbsent(t, k -> new LinkedHashSet<>()).add("READ"));
                }
                List<Analysis.TableAccess> tables = new ArrayList<>();
                if (unsupported.isEmpty()) {
                    access.forEach((t, as) -> as.forEach(a -> tables.add(new Analysis.TableAccess(t, a))));
                }

                if (!r.dynamicTags.isEmpty()) {
                    diagnostics.add("mybatis: " + where + ": dynamic SQL in " + qid + " <"
                            + String.join(">,<", r.dynamicTags) + ">; all branches merged");
                }
                if (r.substitution) {
                    diagnostics.add("mybatis: " + where + ": string substitution ${...} in " + qid
                            + "; text may be incomplete");
                }
                if (!unsupported.isEmpty()) {
                    // Conservative: a partial table set would look complete downstream, so none is reported.
                    diagnostics.add("mybatis: " + where + ": unsupported SQL in " + qid + " ("
                            + String.join(", ", unsupported) + "); tables withheld");
                } else if (tables.isEmpty()) {
                    diagnostics.add("mybatis: " + where + ": no tables found in " + qid);
                }
                sql.add(new Analysis.Sql(qid, child.name.toUpperCase(Locale.ROOT), text,
                        new Analysis.Location(m.file, child.line), tables));
            }
        }
    }

    // ---------------------------------------------------------------- file discovery and parsing

    private static List<Path> mapperCandidates(Path base, List<String> diagnostics) throws IOException {
        List<Path> out = new ArrayList<>();
        List<Path> files = SourceFiles.find(base,
                file -> file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml"), diagnostics);
        for (Path p : files) {
            try {
                String head = new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1);
                if (head.contains("<mapper") || head.contains("<sqlMap")) {
                    out.add(p);
                }
            } catch (IOException cause) {
                diagnostics.add("mybatis: " + relative(base, p) + ": XML read error: "
                        + cause.getClass().getSimpleName());
            }
        }
        return out;
    }

    private static String relative(Path base, Path file) {
        return base.relativize(file).toString().replace('\\', '/');
    }

    private static Node parse(Path file) throws IOException, SAXException {
        SAXParser parser;
        try {
            SAXParserFactory f = SAXParserFactory.newInstance();
            f.setNamespaceAware(false);
            f.setValidating(false);
            f.setXIncludeAware(false);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            parser = f.newSAXParser();
            parser.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            parser.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException("JDK SAX parser cannot be configured safely", e);
        }
        TreeBuilder handler = new TreeBuilder();
        XMLReader reader = parser.getXMLReader();
        reader.setContentHandler(handler);
        reader.setErrorHandler(handler);
        reader.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
        try (InputStream in = Files.newInputStream(file)) {
            reader.parse(new InputSource(in));
        }
        return handler.root;
    }

    /** Minimal element tree with start-tag line numbers. Children are Node or String (text). */
    private static final class Node {
        final String name;
        final Map<String, String> attrs;
        final int line;
        final List<Object> children = new ArrayList<>();

        Node(String name, Map<String, String> attrs, int line) {
            this.name = name;
            this.attrs = attrs;
            this.line = line;
        }

        List<Node> elements() {
            List<Node> out = new ArrayList<>();
            for (Object c : children) {
                if (c instanceof Node n) {
                    out.add(n);
                }
            }
            return out;
        }
    }

    private static final class TreeBuilder extends DefaultHandler {
        Locator locator;
        Node root;
        final Deque<Node> stack = new ArrayDeque<>();

        @Override
        public void setDocumentLocator(Locator locator) {
            this.locator = locator;
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes atts) {
            Map<String, String> attrs = new LinkedHashMap<>();
            for (int i = 0; i < atts.getLength(); i++) {
                attrs.put(atts.getQName(i), atts.getValue(i));
            }
            Node n = new Node(qName, attrs, locator == null ? 0 : locator.getLineNumber());
            if (stack.isEmpty()) {
                root = n;
            } else {
                stack.peek().children.add(n);
            }
            stack.push(n);
        }

        @Override
        public void endElement(String uri, String localName, String qName) {
            stack.pop();
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            if (!stack.isEmpty()) {
                List<Object> kids = stack.peek().children;
                String s = new String(ch, start, length);
                if (!kids.isEmpty() && kids.get(kids.size() - 1) instanceof String prev) {
                    kids.set(kids.size() - 1, prev + s);
                } else {
                    kids.add(s);
                }
            }
        }

        @Override
        public void error(SAXParseException e) throws SAXException {
            throw e;
        }
    }

    private record Mapper(String file, String namespace, Node root) {}

    private record Fragment(Mapper mapper, Node node) {}

    // ---------------------------------------------------------------- SQL rendering

    private static final class Render {
        final Mapper mapper;
        final Map<String, Fragment> fragments;
        final String qid;
        final String where;
        final List<String> sink;
        final StringBuilder out = new StringBuilder();
        final Set<String> dynamicTags = new TreeSet<>();
        final List<String> selectKeys = new ArrayList<>();
        boolean substitution;

        Render(Mapper mapper, Map<String, Fragment> fragments, String qid, String where, List<String> sink) {
            this.mapper = mapper;
            this.fragments = fragments;
            this.qid = qid;
            this.where = where;
            this.sink = sink;
        }

        Render child(Mapper m) {
            return new Render(m, fragments, qid, where, sink);
        }

        void children(Node node, Map<String, String> props, Deque<String> includeStack) {
            for (Object c : node.children) {
                if (c instanceof String s) {
                    text(s, props);
                } else {
                    element((Node) c, props, includeStack);
                }
            }
        }

        void text(String s, Map<String, String> props) {
            Matcher m = PROPERTY.matcher(s);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String value = props.get(m.group(1).trim());
                if (value == null) {
                    substitution = true;
                    value = "?";
                }
                m.appendReplacement(sb, Matcher.quoteReplacement(value));
            }
            m.appendTail(sb);
            out.append(sb);
        }

        void element(Node n, Map<String, String> props, Deque<String> includeStack) {
            switch (n.name) {
                case "include" -> include(n, props, includeStack);
                case "selectKey" -> {
                    Render key = child(currentMapper(includeStack));
                    key.children(n, props, includeStack);
                    selectKeys.add(key.out.toString());
                }
                case "where" -> {
                    dynamicTags.add(n.name);
                    out.append(" WHERE ");
                    children(n, props, includeStack);
                    out.append(' ');
                }
                case "set" -> {
                    dynamicTags.add(n.name);
                    out.append(" SET ");
                    children(n, props, includeStack);
                    out.append(' ');
                }
                case "trim" -> {
                    dynamicTags.add(n.name);
                    out.append(' ').append(n.attrs.getOrDefault("prefix", "")).append(' ');
                    children(n, props, includeStack);
                    out.append(' ').append(n.attrs.getOrDefault("suffix", "")).append(' ');
                }
                case "foreach" -> {
                    dynamicTags.add(n.name);
                    out.append(' ').append(n.attrs.getOrDefault("open", "")).append(' ');
                    children(n, props, includeStack);
                    out.append(' ').append(n.attrs.getOrDefault("close", "")).append(' ');
                }
                default -> {
                    if (DYNAMIC.contains(n.name)) {
                        dynamicTags.add(n.name);
                    } else {
                        sink.add("mybatis: " + where + ": unsupported element <" + n.name + "> in " + qid
                                + "; children rendered as text");
                    }
                    out.append(' ');
                    children(n, props, includeStack);
                    out.append(' ');
                }
            }
        }

        private Mapper currentMapper(Deque<String> includeStack) {
            if (includeStack.isEmpty()) {
                return mapper;
            }
            Fragment f = fragments.get(includeStack.peek());
            return f == null ? mapper : f.mapper();
        }

        void include(Node n, Map<String, String> props, Deque<String> includeStack) {
            Render tmp = child(mapper);
            tmp.text(n.attrs.getOrDefault("refid", "").trim(), props);
            substitution |= tmp.substitution;
            String refid = tmp.out.toString();
            Mapper ctx = currentMapper(includeStack);
            String qualified = refid.contains(".") && fragments.containsKey(refid) ? refid : ctx.namespace() + "." + refid;
            Fragment f = fragments.get(qualified);
            if (f == null && fragments.containsKey(refid)) {
                qualified = refid;
                f = fragments.get(refid);
            }
            if (f == null) {
                sink.add("mybatis: " + where + ": unresolved <include refid=\"" + refid
                        + "\"> in " + qid);
                return;
            }
            if (includeStack.contains(qualified)) {
                sink.add("mybatis: " + where + ": circular <include refid=\"" + refid
                        + "\"> in " + qid);
                return;
            }
            Map<String, String> inner = new HashMap<>(props);
            for (Node p : n.elements()) {
                if ("property".equals(p.name)) {
                    Render v = child(mapper);
                    v.text(p.attrs.getOrDefault("value", ""), props);
                    inner.put(p.attrs.getOrDefault("name", "").trim(), v.out.toString());
                }
            }
            includeStack.push(qualified);
            out.append(' ');
            children(f.node(), inner, includeStack);
            out.append(' ');
            includeStack.pop();
        }
    }

    private static String normalize(String s) {
        return s.replaceAll("\\s+", " ").trim();
    }

    private static String oneLine(String s) {
        return s == null ? "" : normalize(s);
    }

    // ---------------------------------------------------------------- table extraction

    /** Token-level table extraction: FROM lists (incl. comma joins), JOINs, INSERT INTO, UPDATE, DELETE FROM. */
    static final class Tables {
        private static final Set<String> NOT_ALIAS = Set.of(
                "WHERE", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "OUTER", "CROSS", "NATURAL", "ON", "USING",
                "GROUP", "ORDER", "HAVING", "LIMIT", "OFFSET", "UNION", "INTERSECT", "EXCEPT", "MINUS", "SET",
                "VALUES", "SELECT", "FOR", "WITH", "AS", "STRAIGHT_JOIN", "FETCH", "WINDOW", "RETURNING");

        /** Leading verbs whose table references this extractor models. */
        static final Set<String> STATEMENT_VERBS = Set.of("SELECT", "INSERT", "UPDATE", "DELETE", "WITH", "(");
        /** {@code <selectKey>} bodies may also be a bare {@code VALUES ...} expression. */
        static final Set<String> SELECT_KEY_VERBS = Set.of("SELECT", "VALUES", "WITH", "(");
        /** Functions whose argument syntax uses FROM without naming a table. */
        private static final Set<String> FROM_FUNCTIONS = Set.of("EXTRACT", "TRIM");

        private Tables() {}

        /**
         * Adds table accesses to {@code access}. Constructs whose target set this token scanner cannot
         * determine completely are added to {@code unsupported}; callers must then withhold the tables.
         */
        static void extract(String sqlText, Map<String, Set<String>> access, Set<String> unsupported,
                            Set<String> verbs) {
            List<String> toks = tokenize(sqlText);
            if (toks.isEmpty()) {
                return;
            }
            for (int i = 0; i < toks.size(); i++) {
                String k = toks.get(i).toUpperCase(Locale.ROOT);
                String next = i + 1 < toks.size() ? toks.get(i + 1).toUpperCase(Locale.ROOT) : "";
                String prev = i > 0 ? toks.get(i - 1) : ";";
                boolean head = prev.equals(";");
                if (k.equals("MERGE") && (head || next.equals("INTO"))) {
                    unsupported.add("MERGE");
                } else if (k.equals("REPLACE") && next.equals("INTO")) {
                    unsupported.add("REPLACE INTO");
                } else if (k.equals("INSERT") && (next.equals("ALL") || next.equals("FIRST"))) {
                    unsupported.add("multi-table INSERT " + next);
                } else if ((head || prev.equals("{"))
                        && (k.equals("CALL") || k.equals("EXEC") || k.equals("EXECUTE"))) {
                    unsupported.add("callable statement");
                } else if (head && k.equals("{")) {
                    if (!next.equals("CALL")) {
                        unsupported.add("JDBC escape syntax");
                    }
                } else if (head && !k.equals(";") && !verbs.contains(k)) {
                    // Every statement head (first token, or first after ';') must be a modeled verb.
                    unsupported.add(k.equals("?") ? "statement starts with a parameter or substitution"
                            : "unsupported SQL verb " + k);
                }
            }
            analyze(toks, 0, toks.size(), access);
        }

        private static void analyze(List<String> t, int from, int to, Map<String, Set<String>> access) {
            // Token before each currently open '(' (function name, keyword, or punctuation).
            Deque<String> open = new ArrayDeque<>();
            int i = from;
            while (i < to) {
                String k = t.get(i).toUpperCase(Locale.ROOT);
                switch (k) {
                    case "(" -> {
                        open.push(i > from ? t.get(i - 1).toUpperCase(Locale.ROOT) : "");
                        i++;
                    }
                    case ")" -> {
                        if (!open.isEmpty()) {
                            open.pop();
                        }
                        i++;
                    }
                    case "FROM" -> {
                        if (!open.isEmpty() && FROM_FUNCTIONS.contains(open.peek())) {
                            i++; // EXTRACT(YEAR FROM col), TRIM(LEADING '0' FROM col)
                        } else if (i > from && t.get(i - 1).equalsIgnoreCase("DELETE")) {
                            i = tableRef(t, i + 1, to, "WRITE", access);
                        } else {
                            i = tableList(t, i + 1, to, "READ", access);
                        }
                    }
                    case "JOIN", "STRAIGHT_JOIN" -> i = tableRef(t, i + 1, to, "READ", access);
                    case "INTO" -> {
                        if (i > from && t.get(i - 1).equalsIgnoreCase("INSERT")
                                || i > from + 1 && t.get(i - 2).equalsIgnoreCase("INSERT")) {
                            i = tableRef(t, i + 1, to, "WRITE", access);
                        } else {
                            i++;
                        }
                    }
                    case "UPDATE" -> {
                        String prev = i > from ? t.get(i - 1).toUpperCase(Locale.ROOT) : "";
                        if (prev.equals("FOR") || prev.equals("KEY")) {
                            i++;
                        } else {
                            i = tableList(t, i + 1, to, "WRITE", access);
                        }
                    }
                    case "DELETE" -> {
                        if (i + 1 < to && !t.get(i + 1).equalsIgnoreCase("FROM") && isIdent(t.get(i + 1))) {
                            i = tableRef(t, i + 1, to, "WRITE", access); // DELETE t WHERE ...
                        } else {
                            i++;
                        }
                    }
                    default -> i++;
                }
            }
        }

        private static int tableList(List<String> t, int i, int to, String acc, Map<String, Set<String>> access) {
            i = tableRef(t, i, to, acc, access);
            while (i < to && t.get(i).equals(",")) {
                i = tableRef(t, i + 1, to, acc, access);
            }
            return i;
        }

        /** Reads one table reference (or derived table) plus its optional alias; returns next index. */
        private static int tableRef(List<String> t, int i, int to, String acc, Map<String, Set<String>> access) {
            if (i >= to) {
                return i;
            }
            if (t.get(i).equals("(")) {
                int close = matching(t, i, to);
                analyze(t, i + 1, close, access);
                i = Math.min(close + 1, to);
            } else if (isIdent(t.get(i)) && !NOT_ALIAS.contains(t.get(i).toUpperCase(Locale.ROOT))) {
                access.computeIfAbsent(t.get(i).toUpperCase(Locale.ROOT), x -> new LinkedHashSet<>()).add(acc);
                i++;
            } else {
                return i;
            }
            if (i < to && t.get(i).equalsIgnoreCase("AS")) {
                i++;
            }
            if (i < to && isIdent(t.get(i)) && !NOT_ALIAS.contains(t.get(i).toUpperCase(Locale.ROOT))) {
                i++;
            }
            return i;
        }

        private static int matching(List<String> t, int open, int to) {
            int depth = 0;
            for (int i = open; i < to; i++) {
                if (t.get(i).equals("(")) {
                    depth++;
                } else if (t.get(i).equals(")") && --depth == 0) {
                    return i;
                }
            }
            return to;
        }

        private static boolean isIdent(String s) {
            char c = s.charAt(0);
            return Character.isLetter(c) || c == '_';
        }

        /** Identifiers (dotted, quotes stripped), punctuation; literals, comments and parameters dropped. */
        static List<String> tokenize(String s) {
            List<String> out = new ArrayList<>();
            int n = s.length();
            int i = 0;
            while (i < n) {
                char c = s.charAt(i);
                if (Character.isWhitespace(c)) {
                    i++;
                } else if (c == '-' && i + 1 < n && s.charAt(i + 1) == '-') {
                    while (i < n && s.charAt(i) != '\n') i++;
                } else if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                    int end = s.indexOf("*/", i + 2);
                    i = end < 0 ? n : end + 2;
                } else if ((c == '#' || c == '$') && i + 1 < n && s.charAt(i + 1) == '{') {
                    int end = s.indexOf('}', i + 2);
                    i = end < 0 ? n : end + 1;
                    out.add("?");
                } else if (c == '\'') {
                    i++;
                    while (i < n) {
                        if (s.charAt(i) == '\'') {
                            if (i + 1 < n && s.charAt(i + 1) == '\'') {
                                i += 2;
                                continue;
                            }
                            break;
                        }
                        i++;
                    }
                    i++;
                    out.add("?");
                } else if (Character.isLetter(c) || c == '_' || c == '"' || c == '`' || c == '[') {
                    StringBuilder id = new StringBuilder();
                    while (true) {
                        i = identPart(s, i, id);
                        if (i < n && s.charAt(i) == '.' && i + 1 < n && startsIdent(s.charAt(i + 1))) {
                            id.append('.');
                            i++;
                        } else {
                            break;
                        }
                    }
                    out.add(id.toString());
                } else if (Character.isDigit(c)) {
                    while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '.')) i++;
                    out.add("0");
                } else {
                    out.add(String.valueOf(c));
                    i++;
                }
            }
            return out;
        }

        private static boolean startsIdent(char c) {
            return Character.isLetter(c) || c == '_' || c == '"' || c == '`' || c == '[';
        }

        private static int identPart(String s, int i, StringBuilder id) {
            char c = s.charAt(i);
            if (c == '"' || c == '`' || c == '[') {
                char close = c == '[' ? ']' : c;
                int end = s.indexOf(close, i + 1);
                if (end < 0) end = s.length();
                id.append(s, i + 1, end);
                return Math.min(end + 1, s.length());
            }
            while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_' || s.charAt(i) == '$')) {
                id.append(s.charAt(i++));
            }
            return i;
        }
    }
}
