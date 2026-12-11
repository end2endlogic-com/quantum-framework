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

/** Opt-in authoring diagnostics and decision telemetry; strict callers enforce ERROR findings. */
@ApplicationScoped
public class PolicyBaselineReporter {
    public enum Enforcement { OFF, WARN, STRICT }

    @ConfigProperty(name = "quantum.security.baseline.enforcement", defaultValue = "off")
    Enforcement enforcement = Enforcement.OFF;
    private final Set<PolicyFinding> reported = ConcurrentHashMap.newKeySet();
    private final Set<List<String>> missing = ConcurrentHashMap.newKeySet();
    private final Set<List<String>> divergences = ConcurrentHashMap.newKeySet();

    public boolean strict() { return enforcement == Enforcement.STRICT; }

    public void decision(String app, String realm, String area, String domain, String action,
                         com.e2eq.framework.model.securityrules.RuleEffect baseline,
                         com.e2eq.framework.model.securityrules.RuleEffect callSite) {
        app = String.valueOf(app); realm = String.valueOf(realm);
        if (baseline == null) {
            if (missing.add(List.of(app, realm))) {
                Log.warnf("Policy baseline missing: app=%s realm=%s", app, realm);
                Metrics.counter("quantum.security.baseline.missing", "app", app).increment();
            }
        } else if (baseline != callSite && divergences.add(List.of(app, realm,
                String.valueOf(area), String.valueOf(domain), String.valueOf(action)))) {
            Log.warnf("Policy baseline divergence: app=%s realm=%s area=%s domain=%s action=%s default=%s baseline=%s",
                app, realm, area, domain, action, callSite, baseline);
            Metrics.counter("quantum.security.baseline.divergence", "app", app,
                "defaultEffect", callSite.name(), "baselineEffect", baseline.name()).increment();
        }
    }

    public boolean enabled() { return enforcement != Enforcement.OFF; }

    /** The supplier is deliberately lazy: OFF does not query, convert or validate anything. */
    public List<PolicyFinding> report(Supplier<? extends Collection<Policy>> policies) {
        if (!enabled()) return List.of();
        List<PolicyFinding> findings;
        try {
            findings = validate(policies.get());
        } catch (RuntimeException failure) {
            if (strict()) throw failure;
            // WARN never refuses an operation.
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

}
