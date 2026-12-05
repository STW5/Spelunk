package spelunk.application;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import spelunk.analysis.Analysis;
import spelunk.analysis.Queries;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Compares supplied runtime observations with a scan. It never executes the inspected code. */
final class RunComparison {
    private static final int MAX_BYTES = 1024 * 1024;
    private static final Set<String> OPERATIONS = Set.of("insert", "update", "delete");

    record CallPair(String caller, String callee) {}

    record Change(String table, String operation, int rows) {}

    record ObservedCase(String id, List<CallPair> calls, JsonNode response, List<Change> databaseChanges) {}

    record Observation(String scanId, String handler, String suite, String sourceRevision,
                       String recordedAt, List<ObservedCase> cases) {}

    record CallComparison(String caller, String callee, List<String> locations, int observedCount, String status) {}

    record ChangeComparison(String table, String operation, int rows, String status) {}

    record ComparedCase(String id, List<CallComparison> calls, JsonNode response,
                        List<ChangeComparison> databaseChanges) {}

    record Report(String selector, String handler, String suite, String sourceRevision, String recordedAt,
                  List<String> staticWrites, Map<String, Set<String>> staticWriteOperations,
                  String databaseCoverage, List<ComparedCase> cases) {}

    private RunComparison() {}

    static Observation read(JsonMapper json, Path file) throws IOException {
        byte[] bytes;
        try (InputStream input = Files.newInputStream(file)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) {
            throw invalid("file exceeds 1 MiB");
        }
        JsonNode root;
        try {
            root = json.readerFor(JsonNode.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                            DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue(bytes);
        } catch (JacksonException e) {
            throw invalid("expected a single JSON object");
        }
        if (root == null || !root.isObject()) {
            throw invalid("expected a single JSON object");
        }
        String scanId = text(root, "scanId", 128);
        String handler = Analysis.canonicalSymbolId(text(root, "handler", 512));
        String suite = text(root, "suite", 128);
        String sourceRevision = text(root, "sourceRevision", 128);
        List<ObservedCase> cases = new ArrayList<>();
        Set<String> caseIds = new LinkedHashSet<>();
        for (JsonNode item : array(root, "cases", 1, 20)) {
            String id = text(item, "id", 128);
            if (!caseIds.add(id)) {
                throw invalid("case IDs must be unique");
            }
            JsonNode response = item.path("response");
            if (!response.isObject()) {
                throw invalid("response must be an object");
            }
            List<CallPair> calls = new ArrayList<>();
            for (JsonNode call : array(item, "calls", 0, 2_000)) {
                calls.add(new CallPair(Analysis.canonicalSymbolId(text(call, "caller", 512)),
                        Analysis.canonicalSymbolId(text(call, "callee", 512))));
            }
            List<Change> changes = new ArrayList<>();
            for (JsonNode change : array(item, "databaseChanges", 0, 500)) {
                String table = text(change, "table", 256);
                String operation = text(change, "operation", 6).toLowerCase(Locale.ROOT);
                JsonNode rows = change.path("rows");
                if (!OPERATIONS.contains(operation) || !rows.isIntegralNumber() || !rows.canConvertToInt()
                        || rows.asInt() < 0) {
                    throw invalid("database changes require insert, update or delete and nonnegative integer rows");
                }
                changes.add(new Change(table, operation, rows.asInt()));
            }
            cases.add(new ObservedCase(id, calls, response, changes));
        }
        return new Observation(scanId, handler, suite, sourceRevision, Instant.now().toString(), cases);
    }

    static Report compare(Queries.Flow flow, Observation observation) {
        Map<CallPair, Set<String>> staticCalls = new LinkedHashMap<>();
        for (Analysis.Call edge : flow.calls()) {
            if (edge.callerId() == null || edge.calleeId() == null) {
                continue;
            }
            CallPair pair = new CallPair(edge.callerId(), edge.calleeId());
            Set<String> sites = staticCalls.computeIfAbsent(pair, ignored -> new LinkedHashSet<>());
            String location = SpelunkService.at(edge.location());
            if (location != null) {
                sites.add(location);
            }
        }
        Map<String, String> staticWrites = new LinkedHashMap<>();
        Map<String, Set<String>> writeOperations = new LinkedHashMap<>();
        boolean hasSqlEvidence = !Analysis.isPhpSymbol(flow.route().methodId()) && !flow.sql().isEmpty();
        if (hasSqlEvidence) {
            for (Analysis.Sql sql : flow.sql()) {
                for (Analysis.TableAccess table : sql.tables()) {
                    if ("WRITE".equalsIgnoreCase(table.access())) {
                        String key = table.table().toLowerCase(Locale.ROOT);
                        String name = staticWrites.computeIfAbsent(key, ignored -> table.table());
                        Set<String> operations = writeOperations.computeIfAbsent(name, ignored -> new LinkedHashSet<>());
                        if (sql.operation() != null) {
                            operations.add(sql.operation().toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }
        }

        List<ComparedCase> cases = new ArrayList<>();
        for (ObservedCase observed : observation.cases()) {
            Map<CallPair, Integer> counts = new LinkedHashMap<>();
            for (CallPair pair : observed.calls()) {
                counts.merge(pair, 1, Integer::sum);
            }
            List<CallComparison> calls = new ArrayList<>();
            for (var pair : staticCalls.entrySet()) {
                Integer count = counts.remove(pair.getKey());
                calls.add(new CallComparison(pair.getKey().caller(), pair.getKey().callee(),
                        List.copyOf(pair.getValue()), count == null ? 0 : count,
                        count == null ? "static_only" : "matched"));
            }
            for (var pair : counts.entrySet()) {
                calls.add(new CallComparison(pair.getKey().caller(), pair.getKey().callee(),
                        List.of(), pair.getValue(), "observed_only"));
            }
            List<ChangeComparison> changes = observed.databaseChanges().stream().map(change -> {
                String status = "unavailable";
                if (hasSqlEvidence) {
                    List<Set<String>> matchingTables = writeOperations.entrySet().stream()
                            .filter(table -> Queries.sameTableName(change.table(), table.getKey()))
                            .map(Map.Entry::getValue).toList();
                    if (matchingTables.isEmpty()) {
                        status = "not_in_static_writes";
                    } else {
                        status = matchingTables.size() == 1 && matchingTables.get(0).contains(change.operation())
                                ? "static_write" : "static_table_only";
                    }
                }
                return new ChangeComparison(change.table(), change.operation(), change.rows(), status);
            }).toList();
            cases.add(new ComparedCase(observed.id(), calls, observed.response(), changes));
        }
        return new Report(SpelunkService.selector(flow.route()), observation.handler(), observation.suite(),
                observation.sourceRevision(), observation.recordedAt(), List.copyOf(staticWrites.values()), writeOperations,
                hasSqlEvidence ? "mybatis" : "unavailable", cases);
    }

    private static String text(JsonNode object, String name, int limit) throws IOException {
        JsonNode node = object.path(name);
        String value = node.isString() ? node.asString().strip() : "";
        if (value.isEmpty() || value.length() > limit || value.chars().anyMatch(Character::isISOControl)) {
            throw invalid(name + " must be a nonblank string of at most " + limit + " characters");
        }
        return value;
    }

    private static JsonNode array(JsonNode object, String name, int min, int max) throws IOException {
        JsonNode node = object.path(name);
        if (!node.isArray() || node.size() < min || node.size() > max) {
            throw invalid(name + " must be an array with " + min + " to " + max + " items");
        }
        return node;
    }

    private static IOException invalid(String reason) {
        return new IOException("invalid runtime observation: " + reason);
    }
}
