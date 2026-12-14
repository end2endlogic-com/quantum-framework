package com.e2eq.framework.service.access;

import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.security.runtime.RuleContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;

/** Isolated candidate-policy fixture. Legacy priority-zero conflict has a separate regression test.
 * This fixture deliberately removes that conflict; it is NOT proof the production mix is safe. */
final class RealmAccessPolicyFixture implements AutoCloseable {
    private final RuleContext rules;
    private final List<Rule> original;
    RealmAccessPolicyFixture(RuleContext rules) {
        this.rules = rules;
        original = rules.getDefaultSystemPolicies().stream().flatMap(p -> p.getRules().stream()).toList();
        rules.clear();
        original.forEach(r -> {
            if ("admin".equals(r.getSecurityURI().getHeader().getIdentity())) {
                // Test-only simulation of the proposed legacy priority repair, never store it.
                Rule copy = new ObjectMapper().convertValue(r, Rule.class);
                copy.setPriority(1000);
                rules.addRule(copy.getSecurityURI().getHeader(), copy);
            } else rules.addRule(r.getSecurityURI().getHeader(), r);
        });
        try (var in = getClass().getResourceAsStream("/access-policy/policies.json")) {
            for (Policy policy : new ObjectMapper().readValue(in, Policy[].class)) {
                policy.getRules().forEach(r -> rules.addRule(r.getSecurityURI().getHeader(), r));
            }
        } catch (java.io.IOException e) { throw new IllegalStateException(e); }
        rules.invalidateAllCaches();
    }
    @Override public void close() {
        rules.clear();
        original.forEach(r -> rules.addRule(r.getSecurityURI().getHeader(), r));
        rules.invalidateAllCaches();
    }
}
