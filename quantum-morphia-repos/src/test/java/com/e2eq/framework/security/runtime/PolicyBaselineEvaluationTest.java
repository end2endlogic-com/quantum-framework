package com.e2eq.framework.security.runtime;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.morphia.PolicyRepo;
import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.securityrules.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PolicyBaselineEvaluationTest {
    @Test void malformedBaselineRulesNeverEnterAnyCollectionPath() {
        Policy baseline = new Policy(); baseline.setKind(PolicyKind.BASELINE);
        baseline.setApplicationId("app"); baseline.setRealmRefName("*");
        baseline.setRules(List.of(new Rule.Builder().withName("must-not-run")
            .withSecurityURI(new SecurityURI(new SecurityURIHeader("user", "*", "*", "*"), new SecurityURIBody()))
            .withEffect(RuleEffect.ALLOW).build()));
        PolicyRepo repo = new PolicyRepo() {
            @Override public List<Policy> getAllListIgnoreRules(String realm) { return List.of(baseline); }
            @Override public List<Policy> getPoliciesForIdentities(String realm, Collection<String> ids) { return List.of(baseline); }
        };
        assertTrue(repo.getEffectiveRules("r", List.of(baseline)).isEmpty());
        assertTrue(repo.getEffectiveRules("r", List.of(baseline), "app", "r", true).isEmpty());
        assertTrue(repo.getEffectiveRulesForIdentities("r", List.of(baseline), List.of("user")).isEmpty());
        assertTrue(repo.getEffectiveRulesForIdentities("r", List.of(baseline), List.of("user"), "app", "r", true).isEmpty());
    }
    @Test void callSiteDefaultsAndRuleEffectsRemainUnchanged() {
        RuleContext context = new RuleContext(); context.clear();
        PrincipalContext principal = new PrincipalContext.Builder().withDefaultRealm("r")
            .withDataDomain(new DataDomain("org", "account", "tenant", 0, "user"))
            .withUserId("user").withRoles(new String[]{"user"}).build();
        ResourceContext resource = new ResourceContext.Builder().withArea("docs").withFunctionalDomain("doc")
            .withAction("VIEW").withOwnerId("user").build();
        for (RuleEffect effect : RuleEffect.values()) {
            var response = context.checkRules(principal, resource, effect);
            assertEquals(effect, response.getFinalEffect());
            assertEquals(SecurityCheckResponse.DecidedBy.DEFAULT, response.getDecidedBy());
        }
        Rule rule = new Rule.Builder().withName("view").withEffect(RuleEffect.ALLOW)
            .withSecurityURI(new SecurityURI(new SecurityURIHeader("user", "docs", "doc", "view"), new SecurityURIBody())).build();
        context.addRule(rule.getSecurityURI().getHeader(), rule);
        var response = context.checkRules(principal, resource, RuleEffect.DENY);
        assertEquals(RuleEffect.ALLOW, response.getFinalEffect());
        assertEquals(SecurityCheckResponse.DecidedBy.RULE, response.getDecidedBy());
    }
}
