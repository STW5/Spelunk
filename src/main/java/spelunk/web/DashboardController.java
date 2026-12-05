package spelunk.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import spelunk.application.SpelunkService;

/**
 * Read-only HTTP view of operator-configured analysis stores, one per registered project.
 *
 * <p>Store paths come only from server configuration ({@link ProjectRegistry}); a request may name a
 * registered project with {@code ?project=<id>} and otherwise reads the default project. Clients
 * cannot choose a database or source root, trigger scans, read files or call a model. Each request
 * resolves its own store path; there is no shared "current" project. Bodies
 * are the {@link SpelunkService} payloads without the top-level {@code db}/{@code meta}/{@code root}
 * keys; relative {@code file:line} locations and evidence are kept. Every response is
 * {@code Cache-Control: no-store}. Errors are {@code {"error": "..."}} with generic messages:
 * 404 for a blank or unregistered {@code project} (never echoed, no fallback), 400 for a blank or
 * malformed query parameter, 503 when the store is missing or cannot be read.
 */
@RestController
@ConditionalOnWebApplication
@RequestMapping(path = "/api", produces = "application/json")
public class DashboardController {

    static final int MAX_PARAM_LENGTH = 512;

    private static final Logger LOG = LoggerFactory.getLogger(DashboardController.class);
    private static final Set<String> SERVER_KEYS = Set.of("db", "meta", "root");
    private static final String DIAGNOSTICS = "relatedDiagnostics";

    @FunctionalInterface
    private interface Query {
        SpelunkService.Result run(Path db, String value) throws IOException;
    }

    private final SpelunkService service;
    private final ProjectRegistry registry;

    public DashboardController(SpelunkService service, ProjectRegistry registry) {
        this.service = service;
        this.registry = registry;
    }

    /** Registered projects for the selector; store paths stay on the server. */
    @GetMapping("/projects")
    public ResponseEntity<Map<String, Object>> projects() {
        List<Map<String, Object>> projects = registry.projects().stream().map(p -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", p.id());
            item.put("name", p.name());
            return item;
        }).toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projects", projects);
        body.put("defaultProject", registry.defaultProject().id());
        return ok(body);
    }

    @GetMapping("/routes")
    public ResponseEntity<Map<String, Object>> routes(
            @RequestParam(name = "project", required = false) String project) {
        Optional<ProjectRegistry.Project> selected = registry.select(project);
        if (selected.isEmpty()) {
            return projectNotFound();
        }
        Path db = selected.get().database();
        Map<String, Object> body = new LinkedHashMap<>();
        if (!Files.isRegularFile(db)) { // never let a read create the store
            body.put("ready", false);
            body.put("routes", List.of());
            return ok(body);
        }
        try {
            body.put("ready", true);
            body.put("routes", service.summary(db).body().get("routeList"));
            return ok(body);
        } catch (IOException | RuntimeException e) {
            return unavailable(e);
        }
    }

    @GetMapping("/flow")
    public ResponseEntity<Map<String, Object>> flow(
            @RequestParam(name = "project", required = false) String project,
            @RequestParam(name = "url", required = false) String url) {
        return query(project, "url", url, service::apiFlow);
    }

    @GetMapping("/rules")
    public ResponseEntity<Map<String, Object>> rules(
            @RequestParam(name = "project", required = false) String project,
            @RequestParam(name = "url", required = false) String url) {
        return query(project, "url", url, service::businessRules);
    }

    @GetMapping("/runs")
    public ResponseEntity<Map<String, Object>> runs(
            @RequestParam(name = "project", required = false) String project,
            @RequestParam(name = "url", required = false) String url) {
        return query(project, "url", url, service::runtimeRuns);
    }

    @GetMapping("/tables")
    public ResponseEntity<Map<String, Object>> tables(
            @RequestParam(name = "project", required = false) String project,
            @RequestParam(name = "name", required = false) String name) {
        return query(project, "name", name, service::tableUsage);
    }

    @GetMapping("/impact")
    public ResponseEntity<Map<String, Object>> impact(
            @RequestParam(name = "project", required = false) String project,
            @RequestParam(name = "target", required = false) String target) {
        return query(project, "target", target, service::impact);
    }

    // ---------------------------------------------------------------- helpers

    private ResponseEntity<Map<String, Object>> query(String project, String name, String raw, Query query) {
        Optional<ProjectRegistry.Project> selected = registry.select(project);
        if (selected.isEmpty()) {
            return projectNotFound();
        }
        Path db = selected.get().database();
        String value = raw == null ? "" : raw.strip();
        if (value.isEmpty()) {
            return error(HttpStatus.BAD_REQUEST, "parameter '" + name + "' is required");
        }
        if (value.length() > MAX_PARAM_LENGTH || value.chars().anyMatch(Character::isISOControl)) {
            return error(HttpStatus.BAD_REQUEST, "parameter '" + name + "' is not valid");
        }
        if (!Files.isRegularFile(db)) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "analysis store is not available");
        }
        try {
            return ok(publicBody(query.run(db, value).body()));
        } catch (IOException | RuntimeException e) {
            return unavailable(e);
        }
    }

    /** Service body minus server-side keys and diagnostics that embed free-form parser messages. */
    static Map<String, Object> publicBody(Map<String, Object> body) {
        Map<String, Object> out = new LinkedHashMap<>(body);
        out.keySet().removeAll(SERVER_KEYS);
        if (out.get(DIAGNOSTICS) instanceof List<?> diagnostics) {
            out.put(DIAGNOSTICS, diagnostics.stream().filter(DashboardController::isStructuredDiagnostic).toList());
        }
        return out;
    }

    /**
     * Analyzer diagnostics are built from relative locations and IDs, except MyBatis XML parse/read
     * errors, which append the parser's own message (it may name a host path or system ID).
     */
    private static boolean isStructuredDiagnostic(Object d) {
        if (!(d instanceof String s)) {
            return false;
        }
        return !(s.startsWith("mybatis: ") && (s.contains("XML parse error") || s.contains("XML read error")));
    }

    private static ResponseEntity<Map<String, Object>> ok(Map<String, Object> body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static ResponseEntity<Map<String, Object>> projectNotFound() {
        return error(HttpStatus.NOT_FOUND, "project not found");
    }

    private static ResponseEntity<Map<String, Object>> unavailable(Exception e) {
        // Details (paths, SQLite messages) stay in the operator's log, never in the response.
        LOG.warn("web query failed: {}", e.toString());
        return error(HttpStatus.SERVICE_UNAVAILABLE, "analysis store could not be read");
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message);
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }
}
