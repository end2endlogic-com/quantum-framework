package com.e2eq.framework.service.access;

import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.security.runtime.RuleContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;

/** Candidate policies loaded alongside the actual built-in rules, without priority repair. */
final class RealmAccessPolicyFixture implements AutoCloseable {
    private final RuleContext rules;
    private final List<Rule> original;
    RealmAccessPolicyFixture(RuleContext rules) {
        this.rules = rules;
        original = rules.getDefaultSystemPolicies().stream().flatMap(p -> p.getRules().stream()).toList();
        rules.clear();
        original.forEach(r -> rules.addRule(r.getSecurityURI().getHeader(), r));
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
