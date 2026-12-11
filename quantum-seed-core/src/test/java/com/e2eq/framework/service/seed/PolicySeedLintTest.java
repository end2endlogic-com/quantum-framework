package com.e2eq.framework.service.seed;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class PolicySeedLintTest {
    @TempDir Path temp;
    private Path fixture(String name) throws Exception {
        return Path.of(getClass().getResource("/policy-lint/" + name).toURI());
    }
    @Test void helperAcceptsDeclaredBaseline() throws Exception { PolicySeedAssertions.assertValid(fixture("valid")); }
    @Test void helperRejectsMissingBaseline() throws Exception {
        Path pack = fixture("missing");
        assertThrows(AssertionError.class, () -> PolicySeedAssertions.assertValid(pack));
    }
    @Test void readsJsonlAndNdjsonByManifestDestination() throws Exception {
        for (String suffix : new String[]{"jsonl", "ndjson"}) {
            Path pack = Files.createDirectory(temp.resolve(suffix));
            Files.writeString(pack.resolve("manifest.yaml"), "seedPack: test\nversion: 1.0.0\ndatasets:\n  - collection: policy\n    file: arbitrary." + suffix + "\n    naturalKey: [refName]\n");
            Files.writeString(pack.resolve("arbitrary." + suffix), "{\"refName\":\"rules\",\"applicationId\":\"app\",\"realmRefName\":\"*\"}\n{\"refName\":\"baseline\",\"applicationId\":\"app\",\"realmRefName\":\"*\",\"kind\":\"BASELINE\",\"baseline\":{\"effect\":\"DENY\"}}\n");
            PolicySeedAssertions.assertValid(pack);
        }
    }
    @Test void missingDirectoryOrManifestIsNotSuccessfulLint() {
        assertThrows(java.io.IOException.class, () -> PolicySeedLint.lint(temp.resolve("absent")));
        assertThrows(java.io.IOException.class, () -> PolicySeedLint.lint(temp));
    }
}
