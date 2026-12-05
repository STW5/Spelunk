package spelunk.analysis;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Problem;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.CharLiteralExpr;
import com.github.javaparser.ast.expr.DoubleLiteralExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.LongLiteralExpr;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.nodeTypes.NodeWithStatements;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.MemoryTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * F1 Java side: Spring MVC route extraction and the source-level controller → service → mapper
 * call graph.
 *
 * <p><b>Method IDs.</b> {@code declaring.Type#name(P1,P2)}. Declaring types are fully qualified
 * (nested types joined with '.'). Parameter types are erased (no generics), resolved to a fully
 * qualified name when the source tree, an import, the package, or {@code java.lang} determines it,
 * and otherwise kept as written (for example an unqualified type variable {@code T}). Arrays and
 * varargs are written {@code []}. Callee IDs for SqlSession-style calls with a constant first
 * argument are the statement ID string itself (for example {@code ns.Mapper.select}).
 *
 * <p><b>Relevance.</b> A scan with registered Java entry points includes methods on all indexed
 * source types. In an HTTP-only scan, only methods of <i>component</i> types are scanned as callers
 * and only calls into component types become edges. A source type is a component when it carries a Spring/MyBatis
 * stereotype ({@code @Controller}, {@code @RestController}, {@code @Service}, {@code @Repository},
 * {@code @Component}, {@code @Mapper}), when its simple name (minus a trailing {@code Impl}) ends with
 * Controller/Service/Dao/DAO/Mapper/Repository/Facade, or when it is a source supertype or subtype
 * of a component. Calls into domain objects (getters, setters, value types) and libraries are
 * intentionally omitted.
 *
 * <p><b>Dispatch.</b> A call on an interface or abstract method yields an edge to the declared
 * method. If exactly one concrete source implementation exists, a dispatch edge from the declared
 * method to the implementation is added (located at the implementation). With several
 * implementations, an explicit {@code @Qualifier}/{@code @Resource(name)}/{@code @Named}, a single
 * {@code @Primary} bean, or Spring's field-name fallback selects one and the call goes straight to
 * it; otherwise every implementation gets a dispatch edge and an {@code AMBIGUOUS_DISPATCH}
 * diagnostic is reported. Interfaces without source implementations (MyBatis mappers) keep the
 * edge to the interface method.
 *
 * <p>Diagnostics have the form {@code java-flow: CODE file:line detail} and are appended in file,
 * then source order. Files are visited sorted by relative path; {@code src/test/**}, hidden
 * directories, and {@code target}/{@code build}/{@code out}/{@code node_modules} are skipped.
 */
public final class JavaFlow {

    private JavaFlow() {}

    public static void scan(Path root, List<Analysis.Route> routes, List<Analysis.Call> calls,
                            List<String> diagnostics) throws IOException {
        scan(root, routes, calls, diagnostics, Map.of());
    }

    static void scan(Path root, List<Analysis.Route> routes, List<Analysis.Call> calls,
                     List<String> diagnostics, Map<String, String> entries) throws IOException {
        new Scanner(root.toAbsolutePath().normalize(), routes, calls, diagnostics, entries).run(null);
    }

    /** Extracts the graph and requested evidence from the same parsed Java text. */
    static Map<String, MethodSource> scanWithSources(Path root, List<Analysis.Route> routes, List<Analysis.Call> calls,
                                                     List<String> diagnostics, Set<String> methods,
                                                     Map<String, String> entries) throws IOException {
        Scanner scanner = new Scanner(root.toAbsolutePath().normalize(), routes, calls, diagnostics, entries);
        Map<String, String> texts = new HashMap<>();
        scanner.run(texts);
        return scanner.methodSources(methods, texts);
    }

    /**
     * Source range of a method declaration, from its first annotation/modifier through its closing
     * token. Lines are physical (1-based); columns are 1-based character offsets, end inclusive.
     * {@code text} is exactly that range, so a neighbor declared on the same line is excluded.
     */
    record MethodSource(String id, String file, int line, int column, int lastLine, int lastColumn,
                        boolean hasBody, String text) implements Analysis.SourceSymbol {}

    /**
     * Looks up the requested method IDs (as {@link #scan} writes them) among the same source files
     * that {@link #scan} discovers. IDs not declared in those files are absent from the result;
     * files reached through a symbolic link or resolving outside {@code root} are never read.
     */
    static Map<String, MethodSource> methodSources(Path root, Set<String> ids, List<String> diagnostics)
            throws IOException {
        return new Scanner(root.toAbsolutePath().normalize(), new ArrayList<>(), new ArrayList<>(), diagnostics, Map.of())
                .methodSources(ids);
    }

    /** Text from (line, column) through (lastLine, lastColumn) inclusive; 1-based, JavaParser line ends. */
    static String slice(String text, int line, int column, int lastLine, int lastColumn) {
        List<Integer> starts = new ArrayList<>();
        starts.add(0);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\r') {
                if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                starts.add(i + 1);
            } else if (c == '\n') {
                starts.add(i + 1);
            }
        }
        if (line < 1 || lastLine < line || lastLine > starts.size() || column < 1 || lastColumn < 1) {
            return null;
        }
        int from = starts.get(line - 1) + column - 1;
        int to = starts.get(lastLine - 1) + lastColumn;
        if (from > to || to > text.length()) {
            return null;
        }
        return text.substring(from, to);
    }

    // ------------------------------------------------------------------------------------------

    private static final Set<String> STEREOTYPES =
            Set.of("Controller", "RestController", "Service", "Repository", "Component", "Mapper");
    private static final Set<String> CONTROLLERS = Set.of("Controller", "RestController");
    private static final List<String> COMPONENT_SUFFIXES =
            List.of("Controller", "Service", "Dao", "DAO", "Mapper", "Repository", "Facade");
    private static final Map<String, String> SHORTCUT_MAPPINGS = Map.of(
            "GetMapping", "GET", "PostMapping", "POST", "PutMapping", "PUT",
            "DeleteMapping", "DELETE", "PatchMapping", "PATCH");
    private static final Set<String> OBJECT_METHODS =
            Set.of("toString", "equals", "hashCode", "getClass", "notify", "notifyAll", "wait", "clone", "finalize");
    private static final Set<String> SQL_METHODS = Set.of(
            "selectOne", "selectList", "selectMap", "selectCursor", "select", "insert", "update", "delete",
            "queryForObject", "queryForList", "queryForMap");
    private static final Set<String> SQL_RECEIVERS =
            Set.of("SqlSession", "SqlSessionTemplate", "SqlMapClient", "SqlMapClientTemplate");
    private static final Set<String> SQL_ACCESSORS =
            Set.of("getSqlSession", "getSqlSessionTemplate", "getSqlMapClient", "getSqlMapClientTemplate");
    private static final Set<String> PRIMITIVES =
            Set.of("boolean", "byte", "char", "short", "int", "long", "float", "double", "void");
    private static final Map<String, String> BOXES = Map.of(
            "boolean", "java.lang.Boolean", "byte", "java.lang.Byte", "char", "java.lang.Character",
            "short", "java.lang.Short", "int", "java.lang.Integer", "long", "java.lang.Long",
            "float", "java.lang.Float", "double", "java.lang.Double");
    private static final Map<String, Set<String>> WIDENING = Map.of(
            "byte", Set.of("short", "int", "long", "float", "double"),
            "short", Set.of("int", "long", "float", "double"),
            "char", Set.of("int", "long", "float", "double"),
            "int", Set.of("long", "float", "double"),
            "long", Set.of("float", "double"),
            "float", Set.of("double"));
    private static final String NULL_TYPE = "<null>";

    private static final class TypeInfo {
        final String fqn;
        final String simple;
        final String file;
        final TypeDeclaration<?> decl;
        final boolean isInterface;
        final boolean isAbstract;
        final List<String> supers = new ArrayList<>();
        final Map<String, FieldInfo> fields = new LinkedHashMap<>();
        final List<MethodInfo> methods = new ArrayList<>();
        final Set<String> annotations = new LinkedHashSet<>();
        String beanName;
        boolean primary;
        boolean component;

        TypeInfo(String fqn, String file, TypeDeclaration<?> decl, boolean isInterface, boolean isAbstract) {
            this.fqn = fqn;
            this.simple = decl.getNameAsString();
            this.file = file;
            this.decl = decl;
            this.isInterface = isInterface;
            this.isAbstract = isAbstract;
        }

        boolean concrete() {
            return !isInterface && !isAbstract;
        }
    }

    private static final class FieldInfo {
        final String name;
        final String type;
        String qualifier;

        FieldInfo(String name, String type, String qualifier) {
            this.name = name;
            this.type = type;
            this.qualifier = qualifier;
        }
    }

    private record MethodInfo(String id, TypeInfo owner, String name, String sig, List<String> params,
                              boolean varargs, boolean isAbstract, String returnType, int line,
                              MethodDeclaration decl) {}

    private enum Kind { RESOLVED, LIBRARY, NOT_FOUND, AMBIGUOUS, UNKNOWN_SCOPE }

    private record Resolution(Kind kind, MethodInfo method, TypeInfo target, List<MethodInfo> candidates,
                              FieldInfo via, String detail) {
        static Resolution of(Kind kind, TypeInfo target, String detail) {
            return new Resolution(kind, null, target, List.of(), null, detail);
        }
    }

    private record Scope(String type, FieldInfo field) {
        static final Scope UNKNOWN = new Scope(null, null);
    }

    // ------------------------------------------------------------------------------------------

    private static final class Scanner {
        private final Path root;
        private final List<Analysis.Route> routes;
        private final List<Analysis.Call> calls;
        private final List<String> diagnostics;
        private final Map<String, String> entries;
        private final Map<String, TypeInfo> types = new LinkedHashMap<>();
        private final Map<TypeDeclaration<?>, TypeInfo> byDecl = new HashMap<>();
        private final Map<String, MethodInfo> methodsById = new HashMap<>();
        private final Set<String> duplicateTypes = new HashSet<>();
        private final Set<String> duplicateMethods = new HashSet<>();
        private final Map<String, List<TypeInfo>> bySimpleName = new HashMap<>();
        private final Set<String> includedMethodNames = new HashSet<>();
        private final Set<Analysis.Call> emitted = new HashSet<>();
        private final Map<String, Boolean> jdkTypeCache = new HashMap<>();

        Scanner(Path root, List<Analysis.Route> routes, List<Analysis.Call> calls, List<String> diagnostics,
                Map<String, String> entries) {
            this.root = root;
            this.routes = routes;
            this.calls = calls;
            this.diagnostics = diagnostics;
            this.entries = entries;
        }

        void run(Map<String, String> texts) throws IOException {
            Map<String, CompilationUnit> units = load(texts);
            MemoryTypeSolver sourceTypes = new MemoryTypeSolver();
            CombinedTypeSolver solver = new CombinedTypeSolver(new ReflectionTypeSolver(true), sourceTypes);
            JavaSymbolSolver symbolSolver = new JavaSymbolSolver(solver);
            units.values().forEach(symbolSolver::inject);
            JavaParserFacade facade = JavaParserFacade.get(solver);
            types.values().forEach(type -> sourceTypes.addDeclaration(type.fqn, facade.getTypeDeclaration(type.decl)));
            markComponents();

            for (Map.Entry<String, CompilationUnit> e : units.entrySet()) {
                for (TypeDeclaration<?> td : e.getValue().findAll(TypeDeclaration.class)) {
                    TypeInfo t = byDecl.get(td);
                    if (t != null) {
                        extractRoutes(t);
                    }
                }
            }
            registerEntries();
            for (Map.Entry<String, CompilationUnit> e : units.entrySet()) {
                for (TypeDeclaration<?> td : e.getValue().findAll(TypeDeclaration.class)) {
                    TypeInfo t = byDecl.get(td);
                    if (t != null && included(t)) {
                        for (MethodInfo m : t.methods) {
                            extractCalls(t, m);
                        }
                    }
                }
            }
        }

        private boolean included(TypeInfo type) {
            return type.component || !entries.isEmpty();
        }

        private void registerEntries() throws IOException {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                String selector = Analysis.ENTRY_PREFIX + entry.getKey();
                String id = entry.getValue();
                MethodInfo method = methodsById.get(id);
                if (method == null) {
                    throw new IOException(selector + ": Java method not found: " + id + entryMethodHint(id));
                }
                if (duplicateTypes.contains(method.owner.fqn) || duplicateMethods.contains(id)) {
                    throw new IOException(selector + ": Java method is declared more than once: " + id);
                }
                if (method.line < 1 || method.decl.getBody().isEmpty()) {
                    throw new IOException(selector + ": use a Java method with a source body: " + id);
                }
                routes.add(new Analysis.Route(Analysis.METHOD_ENTRY, selector, id,
                        new Analysis.Location(method.owner.file, method.line)));
            }
        }

        private String entryMethodHint(String id) {
            int hash = id == null ? -1 : id.indexOf('#');
            if (hash > 0) {
                int open = id.indexOf('(', hash);
                String stem = open < 0 ? id : id.substring(0, open);
                List<String> candidates = methodsById.keySet().stream()
                        .filter(candidate -> candidate.startsWith(stem + "(")).sorted().limit(8).toList();
                if (!candidates.isEmpty()) {
                    return ". Matching declarations: " + String.join(", ", candidates);
                }
            }
            return ". Use the fully qualified declaring type and exact signature, such as example.Handler#receive(int)";
        }

        /**
         * Parses every discovered file, then indexes types and members. With {@code texts} non-null the
         * files are decoded here (lenient UTF-8, BOM dropped), parsed from that exact text with one column
         * per character, and the text is recorded per relative path so that node ranges slice it exactly.
         */
        private Map<String, CompilationUnit> load(Map<String, String> texts) throws IOException {
            List<Path> files = javaFiles();
            ParserConfiguration config = new ParserConfiguration()
                    .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_17)
                    .setCharacterEncoding(StandardCharsets.UTF_8);
            if (texts != null) {
                config.setTabSize(1);
            }
            JavaParser parser = new JavaParser(config);
            Path realRoot = texts == null ? null : root.toRealPath();
            Map<String, CompilationUnit> units = new LinkedHashMap<>();
            for (Path file : files) {
                String rel = rel(file);
                ParseResult<CompilationUnit> result;
                String text = null;
                if (texts == null) {
                    result = parser.parse(file);
                } else {
                    if (Files.isSymbolicLink(file) || !file.toRealPath().startsWith(realRoot)) {
                        continue;
                    }
                    text = decode(Files.readAllBytes(file));
                    result = parser.parse(text);
                }
                if (!result.isSuccessful() || result.getResult().isEmpty()) {
                    Problem p = result.getProblems().isEmpty() ? null : result.getProblems().get(0);
                    int line = p == null ? 1 : p.getLocation().flatMap(r -> r.getBegin().getRange())
                            .map(r -> r.begin.line).orElse(1);
                    String msg = p == null ? "unknown parse error" : p.getMessage().lines().findFirst().orElse("");
                    diag("PARSE_ERROR", rel, line, msg);
                    continue;
                }
                CompilationUnit cu = result.getResult().get();
                units.put(rel, cu);
                if (texts != null) {
                    texts.put(rel, text);
                }
            }
            units.forEach(this::indexTypes);
            for (TypeInfo t : types.values()) {
                indexMembers(t);
            }
            return units;
        }

        private static String decode(byte[] bytes) {
            String text;
            try {
                text = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
                        .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            } catch (java.nio.charset.CharacterCodingException e) {
                throw new IllegalStateException(e); // unreachable with REPLACE
            }
            return text.startsWith("﻿") ? text.substring(1) : text;
        }

        /** Exact source of each requested method that is declared in a discovered source file. */
        Map<String, MethodSource> methodSources(Set<String> ids) throws IOException {
            Map<String, String> texts = new HashMap<>();
            load(texts);
            return methodSources(ids, texts);
        }

        private Map<String, MethodSource> methodSources(Set<String> ids, Map<String, String> texts) {
            Map<String, MethodSource> out = new LinkedHashMap<>();
            for (String id : ids) {
                MethodInfo m = methodsById.get(id);
                if (m == null) {
                    continue;
                }
                MethodDeclaration md = m.decl;
                String text = texts.get(m.owner.file);
                if (text == null || md.getBegin().isEmpty() || md.getEnd().isEmpty()) {
                    continue;
                }
                var b = md.getBegin().get();
                var e = md.getEnd().get();
                String slice = slice(text, b.line, b.column, e.line, e.column);
                if (slice == null) {
                    continue;
                }
                out.put(id, new MethodSource(id, m.owner.file, b.line, b.column, e.line, e.column,
                        md.getBody().isPresent(), slice));
            }
            return out;
        }

        // ---------------------------------------------------------------- discovery & indexing

        private List<Path> javaFiles() throws IOException {
            return SourceFiles.find(root, file -> file.getFileName().toString().endsWith(".java"), diagnostics);
        }

        private String rel(Path file) {
            return root.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
        }

        private void indexTypes(String rel, CompilationUnit cu) {
            for (TypeDeclaration<?> td : cu.findAll(TypeDeclaration.class)) {
                boolean isInterface = false;
                boolean isAbstract = false;
                if (td instanceof ClassOrInterfaceDeclaration c) {
                    if (c.isLocalClassDeclaration()) {
                        continue;
                    }
                    isInterface = c.isInterface();
                    isAbstract = c.isAbstract();
                } else if (!(td instanceof EnumDeclaration) && !(td instanceof RecordDeclaration)) {
                    continue;
                }
                Optional<String> fqn = td.getFullyQualifiedName();
                if (fqn.isEmpty()) {
                    continue;
                }
                if (types.containsKey(fqn.get())) {
                    diag("DUPLICATE_TYPE", rel, line(td), fqn.get() + " already declared in "
                            + types.get(fqn.get()).file + "; keeping the first");
                    duplicateTypes.add(fqn.get());
                    continue;
                }
                TypeInfo t = new TypeInfo(fqn.get(), rel, td, isInterface, isAbstract);
                types.put(t.fqn, t);
                byDecl.put(td, t);
                bySimpleName.computeIfAbsent(t.simple, k -> new ArrayList<>()).add(t);
            }
        }

        private void indexMembers(TypeInfo t) {
            TypeDeclaration<?> td = t.decl;
            for (AnnotationExpr a : td.getAnnotations()) {
                String name = a.getName().getIdentifier();
                t.annotations.add(name);
                if (STEREOTYPES.contains(name) || name.equals("Named")) {
                    String v = annotationString(a, "value", t);
                    if (v != null && !v.isEmpty()) {
                        t.beanName = v;
                    }
                }
                if (name.equals("Primary")) {
                    t.primary = true;
                }
            }
            if (t.beanName == null) {
                t.beanName = decapitalize(t.simple);
            }
            if (td instanceof ClassOrInterfaceDeclaration c) {
                c.getExtendedTypes().forEach(st -> t.supers.add(resolveType(st, td)));
                c.getImplementedTypes().forEach(st -> t.supers.add(resolveType(st, td)));
            } else if (td instanceof EnumDeclaration en) {
                en.getImplementedTypes().forEach(st -> t.supers.add(resolveType(st, td)));
            } else if (td instanceof RecordDeclaration rd) {
                rd.getImplementedTypes().forEach(st -> t.supers.add(resolveType(st, td)));
            }
            for (FieldDeclaration fd : td.getFields()) {
                String qualifier = qualifierOf(fd, t);
                for (VariableDeclarator v : fd.getVariables()) {
                    t.fields.put(v.getNameAsString(),
                            new FieldInfo(v.getNameAsString(), resolveType(v.getType(), td), qualifier));
                }
            }
            // Constructor / setter injection: @Qualifier on a parameter assigned to a field.
            List<com.github.javaparser.ast.body.CallableDeclaration<?>> callables = new ArrayList<>();
            callables.addAll(td.getConstructors());
            callables.addAll(td.getMethods());
            for (var callable : callables) {
                for (Parameter p : callable.getParameters()) {
                    String q = qualifierOf(p, t);
                    if (q == null) {
                        continue;
                    }
                    for (AssignExpr as : callable.findAll(AssignExpr.class)) {
                        if (as.getValue() instanceof NameExpr v && v.getNameAsString().equals(p.getNameAsString())) {
                            String target = as.getTarget() instanceof FieldAccessExpr fa && fa.getScope() instanceof ThisExpr
                                    ? fa.getNameAsString()
                                    : as.getTarget() instanceof NameExpr n ? n.getNameAsString() : null;
                            FieldInfo f = target == null ? null : t.fields.get(target);
                            if (f != null && f.qualifier == null) {
                                f.qualifier = q;
                            }
                        }
                    }
                }
            }
            for (MethodDeclaration md : td.getMethods()) {
                List<String> params = new ArrayList<>();
                for (Parameter p : md.getParameters()) {
                    params.add(resolveType(p.getType(), md) + (p.isVarArgs() ? "[]" : ""));
                }
                boolean varargs = !md.getParameters().isEmpty()
                        && md.getParameters().get(md.getParameters().size() - 1).isVarArgs();
                String sig = md.getNameAsString() + "(" + String.join(",", params) + ")";
                MethodInfo m = new MethodInfo(t.fqn + "#" + sig, t, md.getNameAsString(), sig, List.copyOf(params),
                        varargs, md.getBody().isEmpty(), resolveType(md.getType(), md), nameLine(md), md);
                t.methods.add(m);
                if (methodsById.putIfAbsent(m.id, m) != null) {
                    duplicateMethods.add(m.id);
                }
            }
        }

        private String qualifierOf(NodeWithAnnotations<?> node, TypeInfo ctx) {
            for (AnnotationExpr a : node.getAnnotations()) {
                String name = a.getName().getIdentifier();
                String key = switch (name) {
                    case "Qualifier", "Named" -> "value";
                    case "Resource" -> "name";
                    default -> null;
                };
                if (key != null) {
                    String v = annotationString(a, key, ctx);
                    if (v != null && !v.isEmpty()) {
                        return v;
                    }
                }
            }
            return null;
        }

        private void markComponents() {
            for (TypeInfo t : types.values()) {
                String base = t.simple.endsWith("Impl") ? t.simple.substring(0, t.simple.length() - 4) : t.simple;
                t.component = t.annotations.stream().anyMatch(STEREOTYPES::contains)
                        || COMPONENT_SUFFIXES.stream().anyMatch(base::endsWith);
            }
            boolean changed = true;
            while (changed) {
                changed = false;
                for (TypeInfo t : types.values()) {
                    for (String s : t.supers) {
                        TypeInfo st = types.get(s);
                        if (st == null || st.component == t.component) {
                            continue;
                        }
                        st.component = true;
                        t.component = true;
                        changed = true;
                    }
                }
            }
            for (TypeInfo t : types.values()) {
                if (included(t)) {
                    t.methods.forEach(m -> includedMethodNames.add(m.name));
                }
            }
        }

        // ---------------------------------------------------------------- type names

        private String resolveType(Type type, Node context) {
            if (type.isPrimitiveType()) {
                return type.asPrimitiveType().asString();
            }
            if (type.isVoidType()) {
                return "void";
            }
            if (type.isArrayType()) {
                return resolveType(type.asArrayType().getComponentType(), context) + "[]";
            }
            if (type.isClassOrInterfaceType()) {
                ClassOrInterfaceType c = type.asClassOrInterfaceType();
                if (isTypeParameter(c.getNameAsString(), context) && c.getScope().isEmpty()) {
                    return c.getNameAsString();
                }
                return resolveTypeName(c.getNameWithScope(), context);
            }
            return type.asString();
        }

        private static boolean isTypeParameter(String name, Node context) {
            for (Node n = context; n != null; n = n.getParentNode().orElse(null)) {
                if (n instanceof com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters<?> wt
                        && wt.getTypeParameters().stream().anyMatch(tp -> tp.getNameAsString().equals(name))) {
                    return true;
                }
            }
            return false;
        }

        /** Resolves a possibly dotted type name; returns the name unchanged when it cannot be determined. */
        private String resolveTypeName(String name, Node context) {
            if (types.containsKey(name)) {
                return name;
            }
            int dot = name.indexOf('.');
            String first = dot < 0 ? name : name.substring(0, dot);
            String rest = dot < 0 ? "" : name.substring(dot);
            String head = resolveSimpleTypeName(first, context);
            if (head != null) {
                return head + rest;
            }
            return name;
        }

        private String resolveSimpleTypeName(String simple, Node context) {
            for (Node n = context; n != null; n = n.getParentNode().orElse(null)) {
                if (n instanceof TypeDeclaration<?> td) {
                    TypeInfo t = byDecl.get(td);
                    if (t == null) {
                        continue;
                    }
                    if (t.simple.equals(simple)) {
                        return t.fqn;
                    }
                    String member = memberType(t, simple, new HashSet<>());
                    if (member != null) {
                        return member;
                    }
                }
            }
            Optional<CompilationUnit> cu = context.findCompilationUnit();
            if (cu.isEmpty()) {
                return null;
            }
            for (ImportDeclaration imp : cu.get().getImports()) {
                if (!imp.isStatic() && !imp.isAsterisk()) {
                    String in = imp.getNameAsString();
                    if (in.equals(simple) || in.endsWith("." + simple)) {
                        return in;
                    }
                }
            }
            String pkg = cu.get().getPackageDeclaration().map(p -> p.getNameAsString() + ".").orElse("");
            if (types.containsKey(pkg + simple)) {
                return pkg + simple;
            }
            for (ImportDeclaration imp : cu.get().getImports()) {
                if (!imp.isStatic() && imp.isAsterisk() && types.containsKey(imp.getNameAsString() + "." + simple)) {
                    return imp.getNameAsString() + "." + simple;
                }
            }
            if (jdkType("java.lang." + simple)) {
                return "java.lang." + simple;
            }
            return null;
        }

        private String memberType(TypeInfo t, String simple, Set<String> seen) {
            if (!seen.add(t.fqn)) {
                return null;
            }
            if (types.containsKey(t.fqn + "." + simple)) {
                return t.fqn + "." + simple;
            }
            for (String s : t.supers) {
                TypeInfo st = types.get(s);
                String m = st == null ? null : memberType(st, simple, seen);
                if (m != null) {
                    return m;
                }
            }
            return null;
        }

        private boolean jdkType(String name) {
            return jdkTypeCache.computeIfAbsent(name, n -> jdkClass(n) != null);
        }

        private static Class<?> jdkClass(String name) {
            try {
                return Class.forName(name, false, ClassLoader.getPlatformClassLoader());
            } catch (ClassNotFoundException | LinkageError e) {
                return null;
            }
        }

        // ---------------------------------------------------------------- routes

        private void extractRoutes(TypeInfo t) {
            TypeDeclaration<?> td = t.decl;
            List<String> prefixes = List.of("");
            Optional<AnnotationExpr> classMapping = td.getAnnotations().stream()
                    .filter(a -> a.getName().getIdentifier().equals("RequestMapping")).findFirst();
            if (classMapping.isPresent()) {
                List<String> p = mappingPaths(classMapping.get(), t);
                if (p == null) {
                    diag("UNRESOLVED_ROUTE_PATH", t.file, line(classMapping.get()),
                            t.fqn + ": class-level mapping path is not a constant; routes of this class skipped");
                    return;
                }
                prefixes = p;
            }
            boolean controller = t.annotations.stream().anyMatch(CONTROLLERS::contains);
            for (MethodInfo m : t.methods) {
                for (AnnotationExpr a : m.decl.getAnnotations()) {
                    String name = a.getName().getIdentifier();
                    List<String> verbs;
                    if (SHORTCUT_MAPPINGS.containsKey(name)) {
                        verbs = List.of(SHORTCUT_MAPPINGS.get(name));
                    } else if (name.equals("RequestMapping")) {
                        verbs = requestMethods(a);
                    } else {
                        continue;
                    }
                    if (!controller) {
                        diag("ROUTE_WITHOUT_CONTROLLER", t.file, line(a),
                                m.id + " has @" + name + " but " + t.simple + " is not @Controller/@RestController");
                    }
                    List<String> paths = mappingPaths(a, t);
                    if (paths == null) {
                        diag("UNRESOLVED_ROUTE_PATH", t.file, line(a), m.id + ": mapping path is not a constant");
                        continue;
                    }
                    for (String prefix : prefixes) {
                        for (String path : paths) {
                            String full = combine(prefix, path);
                            for (String verb : verbs) {
                                routes.add(new Analysis.Route(verb, full, m.id, new Analysis.Location(t.file, line(a))));
                            }
                        }
                    }
                }
            }
        }

        /** Spring-style pattern combination; "" and "/" stay distinct aliases. */
        static String combine(String prefix, String path) {
            String result;
            if (prefix.isEmpty()) {
                result = path;
            } else if (path.isEmpty()) {
                result = prefix;
            } else if (prefix.endsWith("/") && path.startsWith("/")) {
                result = prefix + path.substring(1);
            } else if (prefix.endsWith("/") || path.startsWith("/")) {
                result = prefix + path;
            } else {
                result = prefix + "/" + path;
            }
            if (result.isEmpty()) {
                return "/";
            }
            return result.startsWith("/") ? result : "/" + result;
        }

        private List<String> mappingPaths(AnnotationExpr a, TypeInfo ctx) {
            Expression value = null;
            if (a instanceof SingleMemberAnnotationExpr s) {
                value = s.getMemberValue();
            } else if (a instanceof NormalAnnotationExpr n) {
                for (MemberValuePair p : n.getPairs()) {
                    if (p.getNameAsString().equals("value") || p.getNameAsString().equals("path")) {
                        value = p.getValue();
                    }
                }
            }
            if (value == null) {
                return List.of("");
            }
            List<String> paths = evalStrings(value, ctx, 0);
            if (paths != null && paths.isEmpty()) {
                return List.of("");
            }
            return paths;
        }

        private static List<String> requestMethods(AnnotationExpr a) {
            if (a instanceof NormalAnnotationExpr n) {
                for (MemberValuePair p : n.getPairs()) {
                    if (p.getNameAsString().equals("method")) {
                        List<Expression> items = p.getValue() instanceof ArrayInitializerExpr arr
                                ? arr.getValues() : List.of(p.getValue());
                        List<String> verbs = new ArrayList<>();
                        for (Expression e : items) {
                            if (e instanceof FieldAccessExpr fa) {
                                verbs.add(fa.getNameAsString());
                            } else if (e instanceof NameExpr ne) {
                                verbs.add(ne.getNameAsString());
                            }
                        }
                        if (!verbs.isEmpty()) {
                            return verbs;
                        }
                    }
                }
            }
            return List.of("ANY");
        }

        // ---------------------------------------------------------------- constants

        private String annotationString(AnnotationExpr a, String key, TypeInfo ctx) {
            Expression v = null;
            if (a instanceof SingleMemberAnnotationExpr s && key.equals("value")) {
                v = s.getMemberValue();
            } else if (a instanceof NormalAnnotationExpr n) {
                for (MemberValuePair p : n.getPairs()) {
                    if (p.getNameAsString().equals(key)) {
                        v = p.getValue();
                    }
                }
            }
            if (v == null) {
                return null;
            }
            List<String> s = evalStrings(v, ctx, 0);
            return s != null && s.size() == 1 ? s.get(0) : null;
        }

        /** Evaluates string constants, arrays of them, and concatenations; null when not constant. */
        private List<String> evalStrings(Expression e, TypeInfo ctx, int depth) {
            if (depth > 8) {
                return null;
            }
            if (e instanceof StringLiteralExpr s) {
                return List.of(s.asString());
            }
            if (e instanceof TextBlockLiteralExpr tb) {
                return List.of(tb.asString());
            }
            if (e instanceof EnclosedExpr en) {
                return evalStrings(en.getInner(), ctx, depth + 1);
            }
            if (e instanceof ArrayInitializerExpr arr) {
                List<String> out = new ArrayList<>();
                for (Expression item : arr.getValues()) {
                    List<String> v = evalStrings(item, ctx, depth + 1);
                    if (v == null) {
                        return null;
                    }
                    out.addAll(v);
                }
                return out;
            }
            if (e instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS) {
                List<String> l = evalStrings(b.getLeft(), ctx, depth + 1);
                List<String> r = evalStrings(b.getRight(), ctx, depth + 1);
                if (l == null || r == null || l.size() != 1 || r.size() != 1) {
                    return null;
                }
                return List.of(l.get(0) + r.get(0));
            }
            if (e instanceof NameExpr n) {
                for (TypeInfo t = ctx; t != null; t = outer(t)) {
                    Expression init = constantInit(t, n.getNameAsString(), new HashSet<>());
                    if (init != null) {
                        return evalStrings(init, t, depth + 1);
                    }
                }
                return null;
            }
            if (e instanceof FieldAccessExpr fa) {
                String typeName = resolveTypeName(fa.getScope().toString(), ctx.decl);
                TypeInfo t = types.get(typeName);
                Expression init = t == null ? null : constantInit(t, fa.getNameAsString(), new HashSet<>());
                return init == null ? null : evalStrings(init, t, depth + 1);
            }
            return null;
        }

        private Expression constantInit(TypeInfo t, String name, Set<String> seen) {
            if (!seen.add(t.fqn)) {
                return null;
            }
            for (FieldDeclaration fd : t.decl.getFields()) {
                if (!fd.isFinal() && !t.isInterface) {
                    continue;
                }
                for (VariableDeclarator v : fd.getVariables()) {
                    if (v.getNameAsString().equals(name) && v.getInitializer().isPresent()) {
                        return v.getInitializer().get();
                    }
                }
            }
            for (String s : t.supers) {
                TypeInfo st = types.get(s);
                Expression init = st == null ? null : constantInit(st, name, seen);
                if (init != null) {
                    return init;
                }
            }
            return null;
        }

        private TypeInfo outer(TypeInfo t) {
            Node p = t.decl.getParentNode().orElse(null);
            while (p != null && !(p instanceof TypeDeclaration<?>)) {
                p = p.getParentNode().orElse(null);
            }
            return p == null ? null : byDecl.get(p);
        }

        // ---------------------------------------------------------------- calls

        @SuppressWarnings("unchecked") // findAncestor(Class<N>...) varargs
        private void extractCalls(TypeInfo t, MethodInfo caller) {
            MethodDeclaration md = caller.decl;
            List<Expression> sites = new ArrayList<>();
            md.findAll(MethodCallExpr.class).stream()
                    .filter(c -> c.findAncestor(MethodDeclaration.class).orElse(null) == md)
                    .forEach(sites::add);
            md.findAll(MethodReferenceExpr.class).stream()
                    .filter(c -> c.findAncestor(MethodDeclaration.class).orElse(null) == md)
                    .forEach(sites::add);
            sites.sort(Comparator.comparing((Expression e) -> siteLine(e)).thenComparing(e -> siteColumn(e)));
            for (Expression site : sites) {
                if (site instanceof MethodCallExpr call) {
                    visitCall(t, caller, call);
                } else {
                    visitReference(t, caller, (MethodReferenceExpr) site);
                }
            }
        }

        private void visitCall(TypeInfo t, MethodInfo caller, MethodCallExpr call) {
            int line = siteLine(call);
            if (call.getScope().isPresent() && SQL_METHODS.contains(call.getNameAsString())
                    && isSqlReceiver(call.getScope().get(), t, caller.decl)) {
                if (call.getArguments().isEmpty()) {
                    return;
                }
                List<String> id = evalStrings(call.getArgument(0), t, 0);
                if (id != null && id.size() == 1) {
                    emit(caller.id, id.get(0), t.file, line);
                } else {
                    diag("DYNAMIC_SQL_ID", t.file, line, caller.id + ": statement ID of "
                            + call.getNameAsString() + "(...) is not a constant: " + call.getArgument(0));
                }
                return;
            }
            Resolution r = resolve(call, t, caller.decl);
            report(t, caller, r, call.getNameAsString(), call.toString(), line);
        }

        private void visitReference(TypeInfo t, MethodInfo caller, MethodReferenceExpr ref) {
            String name = ref.getIdentifier();
            if (name.equals("new")) {
                return;
            }
            int line = siteLine(ref);
            Expression scopeExpr = ref.getScope();
            TypeInfo target;
            FieldInfo via = null;
            if (scopeExpr instanceof TypeExpr te) {
                target = types.get(resolveType(te.getType(), caller.decl));
            } else {
                Scope s = scopeType(scopeExpr, t, caller.decl);
                if (s.type == null) {
                    if (includedMethodNames.contains(name)) {
                        diag("UNRESOLVED_CALL", t.file, line, caller.id + " -> " + ref + ": receiver type unknown");
                    }
                    return;
                }
                target = sourceType(s.type);
                via = s.field;
            }
            if (target == null) {
                return;
            }
            List<MethodInfo> cands = collectMethods(target, name);
            Resolution r;
            if (cands.size() == 1) {
                r = new Resolution(Kind.RESOLVED, cands.get(0), target, cands, via, null);
            } else if (cands.isEmpty()) {
                r = Resolution.of(Kind.NOT_FOUND, target, "no source method '" + name + "' in " + target.fqn);
            } else {
                r = new Resolution(Kind.AMBIGUOUS, null, target, cands, via, "method reference to overloaded method");
            }
            report(t, caller, r, name, ref.toString(), line);
        }

        private void report(TypeInfo t, MethodInfo caller, Resolution r, String name, String text, int line) {
            switch (r.kind) {
                case RESOLVED -> {
                    if (included(r.method.owner)) {
                        emitDispatch(t, caller, r, line);
                    }
                }
                case NOT_FOUND -> {
                    if (r.target != null && included(r.target)) {
                        diag("UNRESOLVED_CALL", t.file, line, caller.id + " -> " + text + ": " + r.detail);
                    }
                }
                case AMBIGUOUS -> {
                    if (r.target != null && included(r.target)) {
                        diag("AMBIGUOUS_CALL", t.file, line, caller.id + " -> " + text + ": " + r.detail
                                + "; candidates " + r.candidates.stream().map(MethodInfo::id).sorted().toList());
                    }
                }
                case UNKNOWN_SCOPE -> {
                    if (includedMethodNames.contains(name)) {
                        diag("UNRESOLVED_CALL", t.file, line, caller.id + " -> " + text + ": receiver type unknown");
                    }
                }
                case LIBRARY -> { }
            }
        }

        private void emitDispatch(TypeInfo t, MethodInfo caller, Resolution r, int line) {
            MethodInfo m = r.method;
            boolean virtual = m.owner.isInterface || m.isAbstract;
            if (!virtual) {
                emit(caller.id, m.id, t.file, line);
                return;
            }
            List<MethodInfo> impls = implementations(m);
            if (impls.size() <= 1) {
                emit(caller.id, m.id, t.file, line);
                for (MethodInfo impl : impls) {
                    emit(m.id, impl.id, impl.owner.file, impl.line);
                }
                return;
            }
            // Naming conventions can identify graph candidates, but do not establish injection in explicit-entry mode.
            boolean springDispatch = entries.isEmpty();
            MethodInfo chosen = springDispatch ? select(impls, r.via) : null;
            if (chosen != null) {
                emit(caller.id, chosen.id, t.file, line);
                return;
            }
            emit(caller.id, m.id, t.file, line);
            for (MethodInfo impl : impls) {
                emit(m.id, impl.id, impl.owner.file, impl.line);
            }
            diag("AMBIGUOUS_DISPATCH", t.file, line, caller.id + " -> " + m.id + ": "
                    + impls.size() + " source implementations " + impls.stream().map(i -> i.owner.fqn).toList()
                    + (springDispatch ? " and no qualifier or @Primary selects one" : " and the runtime target is unknown"));
        }

        private MethodInfo select(List<MethodInfo> impls, FieldInfo via) {
            if (via != null && via.qualifier != null) {
                List<MethodInfo> q = impls.stream().filter(i -> via.qualifier.equals(i.owner.beanName)).toList();
                if (q.size() == 1) {
                    return q.get(0);
                }
            }
            List<MethodInfo> primary = impls.stream().filter(i -> i.owner.primary).toList();
            if (primary.size() == 1) {
                return primary.get(0);
            }
            if (via != null && via.qualifier == null) {
                List<MethodInfo> byName = impls.stream().filter(i -> via.name.equals(i.owner.beanName)).toList();
                if (byName.size() == 1) {
                    return byName.get(0);
                }
            }
            return null;
        }

        private List<MethodInfo> implementations(MethodInfo m) {
            List<MethodInfo> out = new ArrayList<>();
            List<TypeInfo> sorted = new ArrayList<>(types.values());
            sorted.sort(Comparator.comparing(x -> x.fqn));
            for (TypeInfo c : sorted) {
                if (c == m.owner || !c.concrete() || !isSubtype(c.fqn, m.owner.fqn)) {
                    continue;
                }
                MethodInfo impl = findBySig(c, m.sig, new HashSet<>());
                if (impl != null && !impl.isAbstract && !out.contains(impl)) {
                    out.add(impl);
                }
            }
            return out;
        }

        private MethodInfo findBySig(TypeInfo t, String sig, Set<String> seen) {
            if (!seen.add(t.fqn)) {
                return null;
            }
            for (MethodInfo m : t.methods) {
                if (m.sig.equals(sig) && !m.isAbstract) {
                    return m;
                }
            }
            for (String s : t.supers) {
                TypeInfo st = types.get(s);
                if (st != null && !st.isInterface) {
                    MethodInfo m = findBySig(st, sig, seen);
                    if (m != null) {
                        return m;
                    }
                }
            }
            return null;
        }

        private void emit(String caller, String callee, String file, int line) {
            Analysis.Call c = new Analysis.Call(caller, callee, new Analysis.Location(file, line));
            if (emitted.add(c)) {
                calls.add(c);
            }
        }

        private boolean isSqlReceiver(Expression scope, TypeInfo t, MethodDeclaration md) {
            if (scope instanceof MethodCallExpr mc && mc.getScope().isEmpty()
                    && SQL_ACCESSORS.contains(mc.getNameAsString())) {
                return true;
            }
            if (scope instanceof MethodCallExpr || scope instanceof ObjectCreationExpr) {
                return false;
            }
            Scope s = scopeType(scope, t, md);
            return s.type != null && SQL_RECEIVERS.contains(simpleName(s.type)) && sourceType(s.type) == null;
        }

        // ---------------------------------------------------------------- method resolution

        private Resolution resolve(MethodCallExpr call, TypeInfo ctx, MethodDeclaration md) {
            String name = call.getNameAsString();
            TypeInfo target;
            FieldInfo via = null;
            List<MethodInfo> cands;
            if (call.getScope().isEmpty()) {
                target = ctx;
                cands = List.of();
                for (TypeInfo t = ctx; t != null && cands.isEmpty(); t = outer(t)) {
                    target = t;
                    cands = collectMethods(t, name);
                }
                if (cands.isEmpty()) {
                    TypeInfo imported = staticImportTarget(ctx, name);
                    if (imported != null) {
                        target = imported;
                        cands = collectMethods(imported, name);
                    } else {
                        return Resolution.of(hasNonSourceSuper(ctx) || OBJECT_METHODS.contains(name)
                                || staticallyImported(ctx, name) ? Kind.LIBRARY : Kind.NOT_FOUND,
                                ctx, "no source method '" + name + "' visible in " + ctx.fqn);
                    }
                }
            } else {
                Expression scopeExpr = call.getScope().get();
                Scope s = scopeExpr instanceof SuperExpr ? new Scope(superClass(ctx), null)
                        : scopeType(scopeExpr, ctx, md);
                if (s.type == null) {
                    return Resolution.of(Kind.UNKNOWN_SCOPE, null, null);
                }
                target = sourceType(s.type);
                if (target == null) {
                    return Resolution.of(Kind.LIBRARY, null, null);
                }
                via = s.field;
                cands = collectMethods(target, name);
            }
            if (cands.isEmpty()) {
                if (OBJECT_METHODS.contains(name)) {
                    return Resolution.of(Kind.LIBRARY, target, null);
                }
                String why = hasNonSourceSuper(target)
                        ? " (may be inherited from non-source supertype " + nonSourceSupers(target) + ")" : "";
                return Resolution.of(Kind.NOT_FOUND, target, "no source method '" + name + "' in " + target.fqn + why);
            }
            int argc = call.getArguments().size();
            List<MethodInfo> byArity = cands.stream().filter(m -> arityMatches(m, argc)).toList();
            if (byArity.isEmpty()) {
                return new Resolution(Kind.NOT_FOUND, null, target, cands, via,
                        "no overload of '" + name + "' in " + target.fqn + " takes " + argc + " argument(s)");
            }
            if (byArity.size() == 1) {
                return new Resolution(Kind.RESOLVED, byArity.get(0), target, cands, via, null);
            }
            MethodInfo bySolver = solverResolve(call);
            if (bySolver != null && byArity.contains(bySolver)) {
                return new Resolution(Kind.RESOLVED, bySolver, target, cands, via, null);
            }
            List<String> argTypes = new ArrayList<>();
            for (Expression a : call.getArguments()) {
                argTypes.add(scopeType(a, ctx, md).type);
            }
            List<MethodInfo> applicable = byArity.stream().filter(m -> applicable(m, argTypes)).toList();
            if (applicable.size() == 1) {
                return new Resolution(Kind.RESOLVED, applicable.get(0), target, cands, via, null);
            }
            if (applicable.isEmpty()) {
                return new Resolution(Kind.AMBIGUOUS, null, target, byArity, via,
                        "argument types " + argTypes + " match no overload");
            }
            List<MethodInfo> specific = applicable.stream()
                    .filter(m -> applicable.stream().allMatch(o -> o == m || moreSpecific(m, o, argc)))
                    .toList();
            if (specific.size() == 1 && !argTypes.contains(null)) {
                return new Resolution(Kind.RESOLVED, specific.get(0), target, cands, via, null);
            }
            return new Resolution(Kind.AMBIGUOUS, null, target, applicable, via,
                    "overload not determined from argument types " + argTypes);
        }

        private MethodInfo solverResolve(MethodCallExpr call) {
            try {
                ResolvedMethodDeclaration r = call.resolve();
                Optional<Node> ast = r.toAst();
                if (ast.isPresent() && ast.get() instanceof MethodDeclaration decl) {
                    List<String> params = new ArrayList<>();
                    for (Parameter p : decl.getParameters()) {
                        params.add(resolveType(p.getType(), decl) + (p.isVarArgs() ? "[]" : ""));
                    }
                    String id = r.declaringType().getQualifiedName() + "#" + decl.getNameAsString()
                            + "(" + String.join(",", params) + ")";
                    return methodsById.get(id);
                }
            } catch (RuntimeException | StackOverflowError e) {
                // fall back to source-level overload selection
            }
            return null;
        }

        private static boolean arityMatches(MethodInfo m, int argc) {
            int n = m.params.size();
            return m.varargs ? argc >= n - 1 : argc == n;
        }

        private boolean applicable(MethodInfo m, List<String> args) {
            for (int i = 0; i < args.size(); i++) {
                String param = paramAt(m, i, args.size());
                String arg = args.get(i);
                boolean ok = compatible(arg, param)
                        || (m.varargs && i == m.params.size() - 1 && args.size() == m.params.size()
                        && compatible(arg, m.params.get(i)));
                if (!ok) {
                    return false;
                }
            }
            return true;
        }

        private boolean moreSpecific(MethodInfo m, MethodInfo o, int argc) {
            for (int i = 0; i < argc; i++) {
                if (!compatible(paramAt(m, i, argc), paramAt(o, i, argc))) {
                    return false;
                }
            }
            return true;
        }

        private static String paramAt(MethodInfo m, int i, int argc) {
            int n = m.params.size();
            if (m.varargs && i >= n - 1) {
                String last = m.params.get(n - 1);
                return last.substring(0, last.length() - 2);
            }
            return m.params.get(i);
        }

        private boolean compatible(String arg, String param) {
            if (arg == null || param == null || arg.equals(param)) {
                return true;
            }
            if (arg.equals(NULL_TYPE)) {
                return !PRIMITIVES.contains(param);
            }
            boolean argPrim = PRIMITIVES.contains(arg);
            boolean paramPrim = PRIMITIVES.contains(param);
            if (argPrim && paramPrim) {
                return WIDENING.getOrDefault(arg, Set.of()).contains(param);
            }
            if (argPrim) {
                return param.equals(BOXES.get(arg)) || param.equals("java.lang.Object")
                        || compatible(BOXES.get(arg), param);
            }
            if (paramPrim) {
                String unboxed = BOXES.entrySet().stream().filter(e -> e.getValue().equals(arg))
                        .map(Map.Entry::getKey).findFirst().orElse(null);
                return unboxed != null && (unboxed.equals(param) || WIDENING.getOrDefault(unboxed, Set.of()).contains(param));
            }
            if (param.equals("java.lang.Object")) {
                return true;
            }
            if (!param.contains(".") || !arg.contains(".")) {
                // Unresolved name or type variable on either side: compare simple names, else stay lenient
                // only for type variables / unknown names that are not source types.
                if (simpleName(arg).equals(simpleName(param))) {
                    return true;
                }
                return !param.contains(".") && !bySimpleName.containsKey(param) && !jdkType("java.lang." + param);
            }
            if (arg.endsWith("[]") || param.endsWith("[]")) {
                return arg.endsWith("[]") && param.endsWith("[]")
                        && compatible(arg.substring(0, arg.length() - 2), param.substring(0, param.length() - 2));
            }
            if (types.containsKey(arg)) {
                return isSubtype(arg, param);
            }
            Class<?> a = jdkClass(arg);
            Class<?> p = jdkClass(param);
            return a != null && p != null && p.isAssignableFrom(a);
        }

        private boolean isSubtype(String sub, String sup) {
            Deque<String> work = new ArrayDeque<>(List.of(sub));
            Set<String> seen = new HashSet<>();
            while (!work.isEmpty()) {
                String cur = work.pop();
                if (cur.equals(sup)) {
                    return true;
                }
                TypeInfo t = types.get(cur);
                if (t != null && seen.add(cur)) {
                    work.addAll(t.supers);
                }
            }
            return false;
        }

        /** Methods named {@code name} visible on {@code t}: own first, then source supertypes; overridden ones dropped. */
        private List<MethodInfo> collectMethods(TypeInfo t, String name) {
            Map<String, MethodInfo> bySig = new LinkedHashMap<>();
            Deque<TypeInfo> work = new ArrayDeque<>(List.of(t));
            Set<String> seen = new HashSet<>();
            while (!work.isEmpty()) {
                TypeInfo cur = work.removeFirst();
                if (!seen.add(cur.fqn)) {
                    continue;
                }
                for (MethodInfo m : cur.methods) {
                    if (m.name.equals(name)) {
                        bySig.putIfAbsent(m.sig, m);
                    }
                }
                for (String s : cur.supers) {
                    TypeInfo st = types.get(s);
                    if (st != null) {
                        work.addLast(st);
                    }
                }
            }
            return new ArrayList<>(bySig.values());
        }

        private boolean hasNonSourceSuper(TypeInfo t) {
            return !nonSourceSupers(t).isEmpty();
        }

        private List<String> nonSourceSupers(TypeInfo t) {
            Set<String> out = new TreeSet<>();
            Deque<TypeInfo> work = new ArrayDeque<>(List.of(t));
            Set<String> seen = new HashSet<>();
            while (!work.isEmpty()) {
                TypeInfo cur = work.pop();
                if (!seen.add(cur.fqn)) {
                    continue;
                }
                for (String s : cur.supers) {
                    TypeInfo st = types.get(s);
                    if (st == null) {
                        out.add(s);
                    } else {
                        work.add(st);
                    }
                }
            }
            return new ArrayList<>(out);
        }

        private String superClass(TypeInfo t) {
            if (t.decl instanceof ClassOrInterfaceDeclaration c && !c.isInterface() && !c.getExtendedTypes().isEmpty()) {
                return t.supers.get(0);
            }
            return "java.lang.Object";
        }

        private TypeInfo staticImportTarget(TypeInfo ctx, String name) {
            Optional<CompilationUnit> cu = ctx.decl.findCompilationUnit();
            if (cu.isEmpty()) {
                return null;
            }
            for (ImportDeclaration imp : cu.get().getImports()) {
                if (!imp.isStatic()) {
                    continue;
                }
                String in = imp.getNameAsString();
                String typeName = imp.isAsterisk() ? in : in.endsWith("." + name) ? in.substring(0, in.lastIndexOf('.')) : null;
                TypeInfo t = typeName == null ? null : types.get(typeName);
                if (t != null && !collectMethods(t, name).isEmpty()) {
                    return t;
                }
            }
            return null;
        }

        private static boolean staticallyImported(TypeInfo ctx, String name) {
            return ctx.decl.findCompilationUnit().map(cu -> cu.getImports().stream()
                    .anyMatch(i -> i.isStatic() && (i.isAsterisk() || i.getNameAsString().endsWith("." + name))))
                    .orElse(false);
        }

        private TypeInfo sourceType(String name) {
            TypeInfo t = types.get(name);
            if (t == null && !name.contains(".")) {
                List<TypeInfo> same = bySimpleName.getOrDefault(name, List.of());
                if (same.size() == 1) {
                    return same.get(0);
                }
            }
            return t;
        }

        // ---------------------------------------------------------------- expression types

        /** Static type (erased, qualified when known) of an expression, plus the field it reads, if any. */
        private Scope scopeType(Expression e, TypeInfo ctx, MethodDeclaration md) {
            if (e instanceof StringLiteralExpr || e instanceof TextBlockLiteralExpr) {
                return new Scope("java.lang.String", null);
            }
            if (e instanceof IntegerLiteralExpr) {
                return new Scope("int", null);
            }
            if (e instanceof LongLiteralExpr) {
                return new Scope("long", null);
            }
            if (e instanceof BooleanLiteralExpr) {
                return new Scope("boolean", null);
            }
            if (e instanceof CharLiteralExpr) {
                return new Scope("char", null);
            }
            if (e instanceof DoubleLiteralExpr d) {
                String v = d.getValue();
                return new Scope(v.endsWith("f") || v.endsWith("F") ? "float" : "double", null);
            }
            if (e instanceof NullLiteralExpr) {
                return new Scope(NULL_TYPE, null);
            }
            if (e instanceof ThisExpr th) {
                if (th.getTypeName().isPresent()) {
                    return new Scope(resolveTypeName(th.getTypeName().get().asString(), ctx.decl), null);
                }
                return new Scope(ctx.fqn, null);
            }
            if (e instanceof EnclosedExpr en) {
                return scopeType(en.getInner(), ctx, md);
            }
            if (e instanceof CastExpr c) {
                return new Scope(resolveType(c.getType(), e), null);
            }
            if (e instanceof ObjectCreationExpr oc) {
                return new Scope(resolveType(oc.getType(), e), null);
            }
            if (e instanceof NameExpr n) {
                Scope s = nameType(n, ctx, md);
                if (s != null) {
                    return s;
                }
            }
            if (e instanceof FieldAccessExpr fa) {
                if (fa.getScope() instanceof ThisExpr) {
                    FieldInfo f = field(ctx, fa.getNameAsString());
                    if (f != null) {
                        return new Scope(f.type, f);
                    }
                }
                String asType = resolveTypeName(fa.toString(), e);
                if (types.containsKey(asType)) {
                    return new Scope(asType, null);
                }
            }
            String solved = solverType(e);
            if (solved != null) {
                return new Scope(solved, null);
            }
            if (e instanceof FieldAccessExpr fa) {
                Scope owner = scopeType(fa.getScope(), ctx, md);
                TypeInfo ot = owner.type == null ? null : types.get(owner.type);
                FieldInfo f = ot == null ? null : field(ot, fa.getNameAsString());
                if (f != null) {
                    return new Scope(f.type, f);
                }
            }
            if (e instanceof MethodCallExpr mc) {
                Resolution r = resolve(mc, ctx, md);
                if (r.kind == Kind.RESOLVED) {
                    return new Scope(r.method.returnType, null);
                }
            }
            return Scope.UNKNOWN;
        }

        private Scope nameType(NameExpr n, TypeInfo ctx, MethodDeclaration md) {
            String name = n.getNameAsString();
            for (Node p = n.getParentNode().orElse(null); p != null && p != md; p = p.getParentNode().orElse(null)) {
                if (p instanceof LambdaExpr l) {
                    for (Parameter lp : l.getParameters()) {
                        if (lp.getNameAsString().equals(name)) {
                            if (lp.getType().isUnknownType()) {
                                String solved = solverType(n);
                                return new Scope(solved, null);
                            }
                            return new Scope(resolveType(lp.getType(), lp), null);
                        }
                    }
                }
            }
            for (Parameter p : md.getParameters()) {
                if (p.getNameAsString().equals(name)) {
                    return new Scope(resolveType(p.getType(), p) + (p.isVarArgs() ? "[]" : ""), null);
                }
            }
            VariableDeclarator local = visibleLocal(n, name, md);
            if (local != null) {
                if (local.getType().isVarType()) {
                    return new Scope(solverType(n), null);
                }
                return new Scope(resolveType(local.getType(), local), null);
            }
            for (TypeInfo t = ctx; t != null; t = outer(t)) {
                FieldInfo f = field(t, name);
                if (f != null) {
                    return new Scope(f.type, f);
                }
            }
            String asType = resolveSimpleTypeName(name, n);
            if (asType != null && types.containsKey(asType)) {
                return new Scope(asType, null);
            }
            return null;
        }

        /**
         * The local variable named {@code name} whose scope contains {@code use}: walks the enclosing
         * statements up to {@code md} and only considers declarations that precede the use within the
         * same block, switch entry, declaration list, {@code for} header, enhanced-for or try resources.
         */
        private static VariableDeclarator visibleLocal(Node use, String name, MethodDeclaration md) {
            Node child = use;
            for (Node p = use.getParentNode().orElse(null); p != null && p != md;
                    child = p, p = p.getParentNode().orElse(null)) {
                List<Node> before = new ArrayList<>();
                if (p instanceof NodeWithStatements<?> ws) {
                    for (Statement s : ws.getStatements()) {
                        if (s == child) {
                            break;
                        }
                        if (s instanceof ExpressionStmt es) {
                            before.add(es.getExpression());
                        }
                    }
                } else if (p instanceof VariableDeclarationExpr vde) {
                    for (VariableDeclarator v : vde.getVariables()) {
                        if (v == child) {
                            break;
                        }
                        before.add(v);
                    }
                } else if (p instanceof ForStmt fs) {
                    for (Expression init : fs.getInitialization()) {
                        if (init == child) {
                            break;
                        }
                        before.add(init);
                    }
                } else if (p instanceof ForEachStmt fe && child == fe.getBody()) {
                    before.add(fe.getVariable());
                } else if (p instanceof TryStmt ts && (child == ts.getTryBlock() || child instanceof Expression)) {
                    // Resources are in scope for later resources and the try block, not catch/finally.
                    for (Expression r : ts.getResources()) {
                        if (r == child) {
                            break;
                        }
                        before.add(r);
                    }
                }
                for (Node b : before) {
                    if (b instanceof VariableDeclarator v && v.getNameAsString().equals(name)) {
                        return v;
                    }
                    if (b instanceof VariableDeclarationExpr vde) {
                        for (VariableDeclarator v : vde.getVariables()) {
                            if (v.getNameAsString().equals(name)) {
                                return v;
                            }
                        }
                    }
                }
            }
            return null;
        }

        private FieldInfo field(TypeInfo t, String name) {
            Deque<TypeInfo> work = new ArrayDeque<>(List.of(t));
            Set<String> seen = new HashSet<>();
            while (!work.isEmpty()) {
                TypeInfo cur = work.removeFirst();
                if (!seen.add(cur.fqn)) {
                    continue;
                }
                FieldInfo f = cur.fields.get(name);
                if (f != null) {
                    return f;
                }
                for (String s : cur.supers) {
                    TypeInfo st = types.get(s);
                    if (st != null) {
                        work.addLast(st);
                    }
                }
            }
            return null;
        }

        private static String solverType(Expression e) {
            try {
                return erasure(e.calculateResolvedType());
            } catch (RuntimeException | StackOverflowError ex) {
                return null;
            }
        }

        private static String erasure(ResolvedType t) {
            if (t.isPrimitive()) {
                return t.asPrimitive().describe();
            }
            if (t.isNull()) {
                return NULL_TYPE;
            }
            if (t.isArray()) {
                String c = erasure(t.asArrayType().getComponentType());
                return c == null ? null : c + "[]";
            }
            if (t.isReferenceType()) {
                return t.asReferenceType().getQualifiedName();
            }
            return null;
        }

        // ---------------------------------------------------------------- utilities

        private void diag(String code, String file, int line, String detail) {
            diagnostics.add("java-flow: " + code + " " + file + ":" + line + " " + detail);
        }

        private static int line(Node n) {
            return n.getBegin().map(p -> p.line).orElse(0);
        }

        private static int nameLine(MethodDeclaration md) {
            return md.getName().getBegin().map(p -> p.line).orElse(line(md));
        }

        private static int siteLine(Node n) {
            if (n instanceof MethodCallExpr c) {
                return c.getName().getBegin().map(p -> p.line).orElse(line(n));
            }
            return line(n);
        }

        private static int siteColumn(Node n) {
            if (n instanceof MethodCallExpr c) {
                return c.getName().getBegin().map(p -> p.column).orElse(0);
            }
            return n.getBegin().map(p -> p.column).orElse(0);
        }

        private static String simpleName(String name) {
            int dot = name.lastIndexOf('.');
            return dot < 0 ? name : name.substring(dot + 1);
        }

        private static String decapitalize(String s) {
            if (s.isEmpty() || (s.length() > 1 && Character.isUpperCase(s.charAt(0)) && Character.isUpperCase(s.charAt(1)))) {
                return s;
            }
            return Character.toLowerCase(s.charAt(0)) + s.substring(1);
        }
    }
}
