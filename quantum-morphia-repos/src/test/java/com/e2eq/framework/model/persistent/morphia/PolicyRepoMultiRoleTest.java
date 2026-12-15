package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.securityrules.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PolicyRepoMultiRoleTest {
    static Policy multiRole(String principal, String app, String realm) {
        Policy policy = new Policy();
        policy.setRefName("realm-access-" + app + "-" + realm);
        policy.setApplicationId(app);
        policy.setRealmRefName(realm);
        policy.setPrincipalId(principal);
        policy.setRules(List.of(rule("superuser", RuleEffect.ALLOW, 100),
            rule("AdMiN", RuleEffect.ALLOW, 200), rule("UsEr", RuleEffect.DENY, -1)));
        return policy;
    }

    private static Rule rule(String identity, RuleEffect effect, int priority) {
        return new Rule.Builder().withName(identity + "-view").withPriority(priority).withFinalRule(true)
            .withSecurityURI(new SecurityURI(new SecurityURIHeader(identity, "SECURITY", "USER_REALM_ROLE", "VIEW"),
                new SecurityURIBody())).withEffect(effect).build();
    }

    @Test void cachedAndUncachedRuleContextsEnforceTheSameMultiRolePolicy() throws Exception {
        Policy stored = multiRole("*", "app", "realm");
        PolicyRepo repo = new PolicyRepo() {
            @Override public List<Policy> getAllListIgnoreRules(String realm) { return List.of(stored); }
            @Override public List<Policy> getPoliciesForIdentities(String realm, Collection<String> ids) { return List.of(stored); }
        };
        assertCachedAndUncachedDecisions(repo);
    }

    static void assertCachedAndUncachedDecisions(PolicyRepo repo) throws Exception {
        for (boolean cached : List.of(false, true)) {
            var engine = new com.e2eq.framework.security.runtime.RuleContext();
            set(engine, "policyRepo", repo);
            set(engine, "realmCacheEnabled", cached);
            Rule legacyView = rule("user", RuleEffect.ALLOW, 1000);
            engine.addRule(legacyView.getSecurityURI().getHeader(), legacyView);
            for (String identity : List.of("user", "admin", "user")) {
                var principal = new PrincipalContext.Builder().withDefaultRealm("realm").withUserId("person")
                    .withRoles(new String[]{identity})
                    .withDataDomain(new com.e2eq.framework.model.persistent.base.DataDomain("org", "account", "tenant", 0, "person"))
                    .build();
                var resource = new ResourceContext.Builder().withArea("SECURITY").withFunctionalDomain("USER_REALM_ROLE")
                    .withAction("VIEW").build();
                resource.setApplicationId("app");
                assertEquals(identity.equals("user") ? RuleEffect.DENY : RuleEffect.ALLOW,
                    engine.checkRules(principal, resource, RuleEffect.DENY).getFinalEffect(),
                    "cached=" + cached + " identity=" + identity);
            }
        }
    }

    private static void set(Object target, String field, Object value) throws Exception {
        var declared = target.getClass().getDeclaredField(field);
        declared.setAccessible(true);
        declared.set(target, value);
    }

    @Test void identitySelectionAgreesWithFullLoadAndRetainsOnlyRequestedRules() {
        Policy stored = multiRole("*", "app", "realm");
        PolicyRepo repo = new PolicyRepo() {
            @Override public List<Policy> getAllListIgnoreRules(String realm) { return List.of(stored); }
            @Override public List<Policy> getPoliciesForIdentities(String realm, Collection<String> ids) {
                return List.of(stored);
            }
        };
        for (String identity : List.of("user", "admin")) {
            var selected = repo.getEffectiveRulesForIdentities("store", List.of(), List.of(identity.toUpperCase(Locale.ROOT)));
            assertEquals(Set.of(identity), selected.keySet());
            var scoped = repo.getEffectiveRulesForIdentities("store", List.of(), List.of(identity), "app", "realm", false);
            assertEquals(selected, scoped);
            assertEquals(repo.getEffectiveRules("store", List.of()).get(identity), selected.get(identity));
            assertEquals(repo.getEffectiveRules("store", List.of(), "app", "realm", false).get(identity), selected.get(identity));
            assertEquals(identity.equals("user") ? RuleEffect.DENY : RuleEffect.ALLOW, selected.get(identity).get(0).getEffect());
        }
        assertTrue(repo.getEffectiveRulesForIdentities("store", List.of(), List.of("user"), "other", "realm", false).isEmpty());
        assertTrue(repo.getEffectiveRules("store", List.of(), "app", "other", false).isEmpty());
    }
}
