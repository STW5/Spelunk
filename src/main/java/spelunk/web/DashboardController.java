package spelunk.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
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
 * Read-only HTTP view of one operator-configured analysis store.
 *
 * <p>The store path comes only from {@code spelunk.web.database} (env {@code SPELUNK_WEB_DATABASE});
 * clients cannot choose a database or source root, trigger scans, read files or call a model. Bodies
 * are the {@link SpelunkService} payloads without the top-level {@code db}/{@code meta}/{@code root}
 * keys; relative {@code file:line} locations and evidence are kept. Every response is
 * {@code Cache-Control: no-store}. Errors are {@code {"error": "..."}} with generic messages:
 * 400 for a blank or malformed parameter, 503 when the store is missing or cannot be read.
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
    private final Path db;

    public DashboardController(SpelunkService service,
                               @Value("${spelunk.web.database:spelunk.db}") String database) {
        this.service = service;
        this.db = Path.of(database.isBlank() ? "spelunk.db" : database.strip());
    }

    @GetMapping("/routes")
    public ResponseEntity<Map<String, Object>> routes() {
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
    public ResponseEntity<Map<String, Object>> flow(@RequestParam(name = "url", required = false) String url) {
        return query("url", url, service::apiFlow);
    }

    @GetMapping("/rules")
    public ResponseEntity<Map<String, Object>> rules(@RequestParam(name = "url", required = false) String url) {
        return query("url", url, service::businessRules);
    }

    @GetMapping("/tables")
    public ResponseEntity<Map<String, Object>> tables(@RequestParam(name = "name", required = false) String name) {
        return query("name", name, service::tableUsage);
    }

    @GetMapping("/impact")
    public ResponseEntity<Map<String, Object>> impact(@RequestParam(name = "target", required = false) String target) {
        return query("target", target, service::impact);
    }

    // ---------------------------------------------------------------- helpers

    private ResponseEntity<Map<String, Object>> query(String name, String raw, Query query) {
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
