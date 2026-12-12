package com.e2eq.framework.service.seed;

import com.e2eq.framework.model.security.*;
import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Explicit offline lint entry point. Nothing invokes this during startup or the framework build. */
public final class PolicySeedLint {
    private PolicySeedLint() {}

    public static List<PolicyFinding> lint(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) throw new IOException("Seed pack directory does not exist: " + directory);
        ObjectMapper mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        List<Policy> policies = new ArrayList<>();
        List<Path> manifests;
        try (var files = Files.walk(directory)) {
            manifests = files.filter(p -> p.getFileName().toString().equals("manifest.yaml")).sorted().toList();
        }
        if (manifests.isEmpty()) throw new IOException("No seed pack manifest.yaml found under " + directory);
        for (Path path : manifests) {
            SeedPackManifest manifest;
            try (var in = Files.newInputStream(path)) { manifest = SeedPackManifest.load(in, path.toString()); }
            for (var dataset : manifest.getDatasets()) {
                if (!PolicySeedDatasets.isPolicy(dataset)) continue;
                Path file = path.getParent().resolve(dataset.getFile()).normalize();
                String name = file.getFileName().toString();
                if (!(name.endsWith(".json") || name.endsWith(".jsonl") || name.endsWith(".ndjson")))
                    throw new IOException("Unsupported policy dataset format: " + file);
                // Jackson's stream supports JSON arrays and whitespace/newline-delimited objects.
                try (var parser = mapper.getFactory().createParser(file.toFile())) {
                    while (parser.nextToken() != null) {
                        JsonNode value = mapper.readTree(parser);
                        if (value.isArray()) {
                            for (JsonNode row : value) policies.add(mapper.treeToValue(row, Policy.class));
                        } else if (value.isObject()) policies.add(mapper.treeToValue(value, Policy.class));
                        else throw new IOException("Policy dataset must contain objects: " + file);
                    }
                }
            }
        }
        return new PolicySetValidator().validate(policies);
    }
}
