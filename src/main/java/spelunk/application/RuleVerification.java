package spelunk.application;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Compares curated rule expectations with observations from a named characterization suite. */
final class RuleVerification {
    private static final int MAX_REPORT_BYTES = 1024 * 1024;
    private static final int MAX_CASES = 512;

    record Check(int ruleNumber, String suite, String caseId, Map<String, JsonNode> expected,
                 Map<String, JsonNode> observed, List<String> differences, boolean matched) {}

    private record RuleCase(int ruleNumber, String caseId) {}

    private RuleVerification() {}

    static List<Check> compare(JsonMapper json, BusinessRules.Extraction extraction,
                               Path mappingPath, Path observationsPath) throws IOException {
        JsonNode mapping = readObject(json, mappingPath, "mapping");
        if (!extraction.sourceDigest().equals(requiredText(mapping, "sourceDigest"))
                || !extraction.extractedAt().equals(requiredText(mapping, "extractedAt"))) {
            throw invalid("mapping does not match the current extraction; refresh the rules before mapping cases");
        }

        String suite = requiredText(mapping, "suite");
        JsonNode report = readObject(json, observationsPath, "observations");
        if (!extraction.sourceDigest().equals(requiredText(report, "sourceDigest"))) {
            throw invalid("observations are for a different source digest");
        }
        if (!suite.equals(requiredText(report, "suite"))) {
            throw invalid("mapping and observations name different suites");
        }

        Map<String, JsonNode> observations = new HashMap<>();
        for (JsonNode row : requiredArray(report, "cases")) {
            String id = requiredText(row, "id");
            JsonNode observed = requiredObject(row, "observed");
            if (observations.putIfAbsent(id, observed) != null) {
                throw invalid("duplicate observation case " + id);
            }
        }

        Set<RuleCase> seen = new HashSet<>();
        List<Check> checks = new ArrayList<>();
        for (JsonNode row : requiredArray(mapping, "checks")) {
            JsonNode number = row.path("ruleNumber");
            if (!number.isIntegralNumber() || !number.canConvertToInt()
                    || number.asInt() < 1 || number.asInt() > extraction.rules().size()) {
                throw invalid("ruleNumber must identify a rule in the current extraction");
            }
            int ruleNumber = number.asInt();
            String caseId = requiredText(row, "caseId");
            JsonNode observation = observations.get(caseId);
            if (observation == null) {
                throw invalid("no observations for case " + caseId);
            }
            if (!seen.add(new RuleCase(ruleNumber, caseId))) {
                throw invalid("duplicate case " + caseId + " for rule " + ruleNumber);
            }

            Map<String, JsonNode> expected = new LinkedHashMap<>();
            Map<String, JsonNode> observed = new LinkedHashMap<>();
            List<String> differences = new ArrayList<>();
            for (Map.Entry<String, JsonNode> field : requiredObject(row, "expected").properties()) {
                String name = field.getKey();
                JsonNode value = observation.get(name);
                if (value == null) {
                    throw invalid("case " + caseId + " did not observe field " + name);
                }
                expected.put(name, field.getValue());
                observed.put(name, value);
                if (!field.getValue().equals(value)) {
                    differences.add(name);
                }
            }
            checks.add(new Check(ruleNumber, suite, caseId, expected, observed, differences, differences.isEmpty()));
        }
        return List.copyOf(checks);
    }

    private static JsonNode readObject(JsonMapper json, Path path, String label) throws IOException {
        if (!Files.isRegularFile(path)) {
            throw invalid(label + " must point to a regular file");
        }
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(MAX_REPORT_BYTES + 1);
            if (bytes.length > MAX_REPORT_BYTES) {
                throw invalid(label + " file exceeds 1 MiB");
            }
            JsonNode result = json.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                            DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(bytes);
            if (result == null || !result.isObject()) {
                throw invalid(label + " must be a JSON object");
            }
            return result;
        } catch (JacksonException e) {
            throw invalid(label + " is not valid JSON");
        }
    }

    private static JsonNode requiredArray(JsonNode node, String name) throws IOException {
        JsonNode child = node.path(name);
        if (!child.isArray() || child.isEmpty() || child.size() > MAX_CASES) {
            throw invalid(name + " must be a non-empty array with at most " + MAX_CASES + " entries");
        }
        return child;
    }

    private static JsonNode requiredObject(JsonNode node, String name) throws IOException {
        JsonNode child = node.path(name);
        if (!child.isObject() || child.isEmpty()) {
            throw invalid(name + " must be a non-empty object");
        }
        return child;
    }

    private static String requiredText(JsonNode node, String name) throws IOException {
        JsonNode child = node.path(name);
        if (!child.isString() || child.asString().isBlank() || child.asString().length() > 160) {
            throw invalid(name + " must be a non-blank string up to 160 characters");
        }
        return child.asString();
    }

    private static IOException invalid(String message) {
        return new IOException("verification not saved: " + message);
    }
}
