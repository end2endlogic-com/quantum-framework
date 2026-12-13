package com.e2eq.framework.service.seed;

import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.PolicyFinding;
import com.e2eq.framework.security.runtime.PolicyBaselineReporter;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;

class PolicyBaselineSeedGateTest {
    @Test void strictRefusesErrorsWithFindingsButNeverWarnings() {
        PolicyBaselineSeedGate gate = new PolicyBaselineSeedGate();
        var finding = new PolicyFinding(PolicyFinding.Code.BASELINE_MISSING, PolicyFinding.Level.ERROR,
            "rules", null, null, "missing application baseline", "declare baseline");
        List<PolicyFinding> findings = new ArrayList<>(List.of(finding));
        gate.reporter = new PolicyBaselineReporter() {
            @Override public boolean enabled() { return true; }
            @Override public boolean strict() { return true; }
            @Override public List<PolicyFinding> report(Supplier<? extends Collection<Policy>> ignored) { return findings; }
        };
        assertTrue(assertThrows(SeedLoadingException.class, () -> gate.admit(null, null, null))
            .getMessage().contains("BASELINE_MISSING"));
        findings.clear(); findings.add(new PolicyFinding(PolicyFinding.Code.SHADOWED_RULE, PolicyFinding.Level.WARNING,
            "rules", "deny", "allow", "shadowed", "make final"));
        assertDoesNotThrow(() -> gate.admit(null, null, null));
    }
    @Test void defaultOffDoesNotReadDescriptorDatasetsStoreOrValidate() {
        PolicyBaselineSeedGate gate = new PolicyBaselineSeedGate();
        gate.reporter = new PolicyBaselineReporter() {
            @Override public List<PolicyFinding> report(Supplier<? extends Collection<Policy>> p) {
                throw new AssertionError("seed must not report when OFF");
            }
        };
        assertDoesNotThrow(() -> gate.admit(null, null, d -> { throw new AssertionError("must not read"); }));
    }

    @Test void enabledChecksIncomingAndStoredPoliciesTogetherWithoutRefusing() {
        Policy stored = new Policy(); stored.setRefName("rules"); stored.setApplicationId("app"); stored.setRealmRefName("*");
        PolicyBaselineSeedGate gate = new PolicyBaselineSeedGate();
        List<PolicyFinding> seen = new ArrayList<>();
        gate.reporter = new PolicyBaselineReporter() {
            @Override public boolean enabled() { return true; }
            @Override public List<PolicyFinding> report(Supplier<? extends Collection<Policy>> p) {
                var findings = new com.e2eq.framework.model.security.PolicySetValidator().validate(p.get());
                seen.addAll(findings); return findings;
            }
        };
        gate.policies = new com.e2eq.framework.model.persistent.morphia.PolicyRepo() {
            @Override public List<Policy> getAllList(String realm) {
                assertEquals("policy-store", realm); return List.of(stored);
            }
            @Override public List<Policy> getAllListIgnoreRules(String realm) { return getAllList(realm); }
        };
        gate.policyStoreRealm = Optional.of("policy-store");
        gate.mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        SeedPackManifest manifest = new SeedPackManifest(); manifest.setSeedPack("test"); manifest.setVersion("1.0.0");
        SeedPackManifest.Dataset dataset = new SeedPackManifest.Dataset(); dataset.setCollection("policy");
        dataset.setFile("policies.json"); manifest.setDatasets(List.of(dataset));
        SeedPackDescriptor descriptor = new SeedPackDescriptor(new FileSeedSource("test", java.nio.file.Path.of(".")), manifest,
            java.nio.file.Path.of("manifest.yaml"));
        var baseline = Map.<String, Object>of("refName", "baseline", "applicationId", "app", "realmRefName", "*",
            "kind", "BASELINE", "baseline", Map.of("effect", "DENY"));
        gate.admit(descriptor, SeedContext.builder("operating-realm").build(), d -> List.of(baseline));
        assertTrue(seen.isEmpty());
        gate.admit(descriptor, SeedContext.builder("operating-realm").build(), d -> List.of());
        assertEquals(PolicyFinding.Code.BASELINE_MISSING, seen.get(0).code());
        gate.reporter = new PolicyBaselineReporter() {
            @Override public boolean enabled() { return true; }
            @Override public boolean strict() { return true; }
        };
        assertDoesNotThrow(() -> gate.admit(descriptor, SeedContext.builder("operating-realm").build(), d -> List.of(baseline)));
        assertTrue(assertThrows(SeedLoadingException.class,
            () -> gate.admit(descriptor, SeedContext.builder("operating-realm").build(), d -> List.of()))
            .getMessage().contains("BASELINE_MISSING"));
    }
}
