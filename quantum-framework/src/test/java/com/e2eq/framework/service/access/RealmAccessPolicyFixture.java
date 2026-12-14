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
    static void ownRealm(String realm) {
        var directory = io.quarkus.arc.Arc.container().instance(com.e2eq.framework.api.system.SystemDirectory.class).get();
        var catalog = directory.findRealmByRefName(realm).orElseThrow();
        if (catalog.getApplicationRef() == null) {
            catalog.setApplicationRef(com.e2eq.framework.model.persistent.base.EntityReference.builder()
                .entityRefName("access-test-app").entityDisplayName("Access test").build());
            directory.registerRealm(catalog);
        }
    }
    @Override public void close() {
        rules.clear();
        original.forEach(r -> rules.addRule(r.getSecurityURI().getHeader(), r));
        rules.invalidateAllCaches();
    }
}
