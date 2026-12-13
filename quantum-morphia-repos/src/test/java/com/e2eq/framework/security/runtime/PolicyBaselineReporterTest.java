package com.e2eq.framework.security.runtime;

import com.e2eq.framework.model.security.*;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PolicyBaselineReporterTest {
    @Test void defaultOffDoesNotReadValidateOrRegisterMetrics() {
        PolicyBaselineReporter reporter = new PolicyBaselineReporter() {
            @Override protected List<PolicyFinding> validate(Collection<Policy> policies) {
                throw new AssertionError("OFF must not validate");
            }
        };
        assertFalse(reporter.enabled());
        assertTrue(reporter.report(() -> { throw new AssertionError("OFF must not read"); }).isEmpty());
    }
    @Test void startupOffDoesNotInvokeReporter() {
        RuleContext context = new RuleContext() {
            @Override public void reloadFromRepo(String realm) { /* isolate hydration */ }
        };
        context.baselineReporter = new PolicyBaselineReporter() {
            @Override public List<PolicyFinding> report(java.util.function.Supplier<? extends Collection<Policy>> p) {
                throw new AssertionError("startup must not report when OFF");
            }
        };
        context.ensureDefaultRules();
    }
    @Test void warnAndStrictReportWithoutRefusalAndCountOnce() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try {
            Metrics.addRegistry(registry);
            try {
                for (var mode : List.of(PolicyBaselineReporter.Enforcement.WARN, PolicyBaselineReporter.Enforcement.STRICT)) {
                    PolicyBaselineReporter reporter = new PolicyBaselineReporter(); reporter.enforcement = mode;
                    Policy p = new Policy(); p.setRefName(mode.name()); p.setApplicationId("app"); p.setRealmRefName("realm");
                    assertEquals(1, reporter.report(() -> List.of(p)).size());
                    assertEquals(1, reporter.report(() -> List.of(p)).size());
                    if (reporter.strict()) {
                        assertThrows(IllegalStateException.class, () -> reporter.report(() -> { throw new IllegalStateException("store unavailable"); }));
                    } else {
                        assertTrue(reporter.report(() -> { throw new IllegalStateException("store unavailable"); }).isEmpty());
                    }
                }
                assertEquals(2, registry.get("quantum.security.baseline.findings").tag("code", "BASELINE_MISSING").counter().count());
            } finally { Metrics.removeRegistry(registry); }
        } finally { registry.close(); }
    }
}
