package com.e2eq.framework.model.security.intent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Language-agnostic reader that extracts functional vocabulary ({@code area -> domain -> actions})
 * and per-endpoint permission bindings from any OpenAPI JSON document carrying
 * {@code x-quantum-permission} operation extensions and/or a root {@code x-quantum-vocabulary}.
 *
 * <p>Works identically for Java (Quarkus {@code FunctionalPermissionOpenApiFilter}),
 * Python (FastAPI {@code openapi_extra}), Rust ({@code utoipa}/{@code aide}), Go, or Node APIs—
 * enabling {@link PolicyLinter}, {@code PolicyTestHarness}, and {@code McpSecurityTools} to
 * validate and simulate policies for polyglot backends without Java-only build artifacts.
 */
public final class OpenApiVocabularyReader {

    public static final String EXTENSION_PERMISSION = "x-quantum-permission";
    public static final String EXTENSION_VOCABULARY = "x-quantum-vocabulary";

    private static final Set<String> HTTP_METHODS = Set.of(
            "get", "post", "put", "patch", "delete", "head", "options", "trace");

    private static final ObjectMapper JSON = new ObjectMapper();

    @RegisterForReflection
    public record EndpointBinding(
            String httpMethod,
            String path,
            String operationId,
            String area,
            String functionalDomain,
            String action) {
        public String permissionKey() {
            return area + "/" + functionalDomain + "/" + action;
        }
    }

    @RegisterForReflection
    public record OpenApiVocabulary(
            Map<String, Map<String, List<String>>> vocabulary,
            List<EndpointBinding> endpoints) {
    }

    private OpenApiVocabularyReader() {
    }

    public static OpenApiVocabulary readJson(String openApiJson) {
        if (openApiJson == null || openApiJson.isBlank()) {
            throw new IllegalArgumentException("openApiJson must not be blank");
        }
        try {
            return read(JSON.readTree(openApiJson));
        } catch (IOException e) {
            throw new IllegalArgumentException("Unable to parse OpenAPI JSON: " + e.getMessage(), e);
        }
    }

    public static OpenApiVocabulary read(JsonNode root) {
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("OpenAPI document root must be a JSON object");
        }
        Map<String, Map<String, Set<String>>> vocab = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        List<EndpointBinding> endpoints = new ArrayList<>();

        // 1) Optional root x-quantum-vocabulary
        JsonNode rootVocab = root.get(EXTENSION_VOCABULARY);
        if (rootVocab != null && rootVocab.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> areas = rootVocab.fields();
            while (areas.hasNext()) {
                Map.Entry<String, JsonNode> areaEntry = areas.next();
                String area = areaEntry.getKey();
                JsonNode domainsNode = areaEntry.getValue();
                if (domainsNode == null || !domainsNode.isObject()) continue;
                Iterator<Map.Entry<String, JsonNode>> domains = domainsNode.fields();
                while (domains.hasNext()) {
                    Map.Entry<String, JsonNode> domEntry = domains.next();
                    String domain = domEntry.getKey();
                    JsonNode actionsNode = domEntry.getValue();
                    if (actionsNode == null || !actionsNode.isArray()) continue;
                    Set<String> actions = ensureAreaDomain(vocab, area, domain);
                    for (JsonNode actionNode : actionsNode) {
                        String act = actionNode.asText("").trim();
                        if (!act.isEmpty()) {
                            actions.add(act);
                        }
                    }
                }
            }
        }

        // 2) Per-operation x-quantum-permission on paths
        JsonNode pathsNode = root.get("paths");
        if (pathsNode != null && pathsNode.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> paths = pathsNode.fields();
            while (paths.hasNext()) {
                Map.Entry<String, JsonNode> pathEntry = paths.next();
                String path = pathEntry.getKey();
                JsonNode pathItem = pathEntry.getValue();
                if (pathItem == null || !pathItem.isObject()) continue;

                Iterator<Map.Entry<String, JsonNode>> ops = pathItem.fields();
                while (ops.hasNext()) {
                    Map.Entry<String, JsonNode> opEntry = ops.next();
                    String method = opEntry.getKey();
                    if (!HTTP_METHODS.contains(method.toLowerCase(Locale.ROOT))) continue;
                    JsonNode opNode = opEntry.getValue();
                    if (opNode == null || !opNode.isObject()) continue;

                    JsonNode permNode = opNode.get(EXTENSION_PERMISSION);
                    if (permNode == null || permNode.isNull()) continue;

                    String[] triple = parsePermissionExtension(permNode);
                    if (triple == null) continue;

                    String operationId = opNode.path("operationId").asText("").trim();
                    ensureAreaDomain(vocab, triple[0], triple[1]).add(triple[2]);
                    endpoints.add(new EndpointBinding(
                            method.toUpperCase(Locale.ROOT),
                            path,
                            operationId.isEmpty() ? null : operationId,
                            triple[0],
                            triple[1],
                            triple[2]));
                }
            }
        }

        Map<String, Map<String, List<String>>> sortedVocab = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, Map<String, Set<String>>> areaEntry : vocab.entrySet()) {
            Map<String, List<String>> domMap = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (Map.Entry<String, Set<String>> domEntry : areaEntry.getValue().entrySet()) {
                List<String> actions = new ArrayList<>(domEntry.getValue());
                actions.sort(String::compareToIgnoreCase);
                domMap.put(domEntry.getKey(), List.copyOf(actions));
            }
            sortedVocab.put(areaEntry.getKey(), domMap);
        }

        endpoints.sort(Comparator.comparing(EndpointBinding::path)
                .thenComparing(EndpointBinding::httpMethod));

        return new OpenApiVocabulary(sortedVocab, List.copyOf(endpoints));
    }

    private static String[] parsePermissionExtension(JsonNode permNode) {
        if (permNode.isTextual()) {
            String[] parts = permNode.asText("").trim().split("/");
            if (parts.length == 3 && !parts[0].isBlank() && !parts[1].isBlank() && !parts[2].isBlank()) {
                return new String[]{parts[0].trim(), parts[1].trim(), parts[2].trim()};
            }
            return null;
        }
        if (permNode.isObject()) {
            String area = text(permNode, "area");
            String domain = text(permNode, "functionalDomain");
            if (domain == null) {
                domain = text(permNode, "domain");
            }
            String action = text(permNode, "action");
            if (area != null && domain != null && action != null) {
                return new String[]{area, domain, action};
            }
            String shorthand = text(permNode, "permission");
            if (shorthand != null) {
                String[] parts = shorthand.split("/");
                if (parts.length == 3 && !parts[0].isBlank() && !parts[1].isBlank() && !parts[2].isBlank()) {
                    return new String[]{parts[0].trim(), parts[1].trim(), parts[2].trim()};
                }
            }
        }
        return null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || !child.isTextual()) return null;
        String val = child.asText("").trim();
        return val.isEmpty() ? null : val;
    }

    private static Set<String> ensureAreaDomain(
            Map<String, Map<String, Set<String>>> vocab, String area, String domain) {
        return vocab.computeIfAbsent(area.trim(), k -> new TreeMap<>(String.CASE_INSENSITIVE_ORDER))
                .computeIfAbsent(domain.trim(), k -> new TreeSet<>(String.CASE_INSENSITIVE_ORDER));
    }
}
