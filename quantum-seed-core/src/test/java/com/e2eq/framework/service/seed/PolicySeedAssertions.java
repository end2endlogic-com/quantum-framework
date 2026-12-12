package com.e2eq.framework.service.seed;

import com.e2eq.framework.model.security.PolicyFinding;
import java.io.IOException;
import java.nio.file.Path;

/** Consumer test helper, published in quantum-seed-core's tests classifier. */
public final class PolicySeedAssertions {
    private PolicySeedAssertions() {}
    public static void assertValid(Path directory) throws IOException {
        var findings = PolicySeedLint.lint(directory);
        findings.forEach(System.err::println);
        if (findings.stream().anyMatch(f -> f.level() == PolicyFinding.Level.ERROR))
            throw new AssertionError("Invalid policy seed set: " + findings);
    }
}
