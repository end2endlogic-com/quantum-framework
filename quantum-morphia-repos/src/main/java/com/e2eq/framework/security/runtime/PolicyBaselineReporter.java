package com.e2eq.framework.security.runtime;

import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.PolicyFinding;
import com.e2eq.framework.model.security.PolicySetValidator;
import io.micrometer.core.instrument.Metrics;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Reporting only: no result from this bean is an authorization or seed admission decision. */
@ApplicationScoped
public class PolicyBaselineReporter {
    public enum Enforcement { OFF, WARN, STRICT }

    @ConfigProperty(name = "quantum.security.baseline.enforcement", defaultValue = "off")
    Enforcement enforcement = Enforcement.OFF;
    private final Set<PolicyFinding> reported = ConcurrentHashMap.newKeySet();
    private boolean strictReported;

    public boolean enabled() { return enforcement != Enforcement.OFF; }

    /** The supplier is deliberately lazy: OFF does not query, convert or validate anything. */
    public List<PolicyFinding> report(Supplier<? extends Collection<Policy>> policies) {
        if (!enabled()) return List.of();
        reportStrictNotice();
        List<PolicyFinding> findings;
        try {
            findings = validate(policies.get());
        } catch (RuntimeException failure) {
            // F1 is explicitly reporting-only, including unavailable stores or malformed datasets.
            Log.warn("Policy baseline reporting failed; no operation was refused", failure);
            return List.of();
        }
        for (PolicyFinding finding : findings) {
            if (reported.add(finding)) {
                Log.warnf("Policy baseline %s [%s] policy=%s rule=%s relatedRule=%s: %s Fix: %s",
                    finding.code(), finding.level(), finding.policyRefName(), finding.ruleName(),
                    finding.relatedRuleName(), finding.message(), finding.fix());
                Metrics.counter("quantum.security.baseline.findings", "code", finding.code().name()).increment();
            }
        }
        return findings;
    }

    protected List<PolicyFinding> validate(Collection<Policy> policies) {
        return new PolicySetValidator().validate(policies);
    }

    private synchronized void reportStrictNotice() {
        if (enforcement == Enforcement.STRICT && !strictReported) {
            strictReported = true;
            Log.warn("quantum.security.baseline.enforcement=strict reports only in F1; strict refusals arrive in a later slice.");
        }
    }
}
