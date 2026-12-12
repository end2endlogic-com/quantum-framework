package com.e2eq.framework.security.runtime;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.base.UnversionedBaseModel;
import com.e2eq.framework.model.persistent.morphia.PolicyRepo;
import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.securityrules.*;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class StrictBaselineTest {
    final List<Policy> policies = new ArrayList<>();
    final RuleContext engine = new RuleContext();
    final PrincipalContext principal = new PrincipalContext.Builder().withDefaultRealm("r")
        .withDataDomain(new DataDomain("org", "account", "tenant", 0, "user"))
        .withUserId("user").withRoles(new String[]{"user"}).build();
    final ResourceContext resource = new ResourceContext.Builder().withArea("docs")
        .withFunctionalDomain("doc").withAction("VIEW").withOwnerId("user").build();

    StrictBaselineTest() {
        engine.baselineReporter = new PolicyBaselineReporter();
        engine.baselineReporter.enforcement = PolicyBaselineReporter.Enforcement.STRICT;
        engine.baselineApplicationId = Optional.of("app");
        engine.defaultRealm = "r";
        engine.policyRepo = new PolicyRepo() {
            @Override public List<Policy> getAllListIgnoreRules(String realm) { return List.copyOf(policies); }
            @Override public List<Policy> getPoliciesForIdentities(String realm, Collection<String> ids) { return List.of(); }
        };
    }
    Policy baseline(String ref, String realm, RuleEffect effect, String scope) {
        Policy p = new Policy(); p.setRefName(ref); p.setApplicationId("app"); p.setRealmRefName(realm);
        p.setKind(PolicyKind.BASELINE); PolicyBaseline b = new PolicyBaseline(); b.setEffect(effect); b.setScope(scope);
        p.setBaseline(b); policies.add(p); return p;
    }
    @Test void denyReplacesEveryCallSiteDefaultAndMatchingRuleStillWins() {
        baseline("deny", "*", RuleEffect.DENY, null);
        for (RuleEffect effect : RuleEffect.values()) {
            var result = engine.checkRules(principal, resource, effect);
            assertEquals(RuleEffect.DENY, result.getFinalEffect());
            assertEquals(SecurityCheckResponse.DecidedBy.BASELINE, result.getDecidedBy());
            assertEquals("deny", result.getBaselineRef());
        }
        Rule r = new Rule.Builder().withName("allow").withEffect(RuleEffect.ALLOW)
            .withSecurityURI(new SecurityURI(new SecurityURIHeader("user", "docs", "doc", "view"), new SecurityURIBody())).build();
        engine.addRule(r.getSecurityURI().getHeader(), r);
        assertEquals(SecurityCheckResponse.DecidedBy.RULE, engine.checkRules(principal, resource).getDecidedBy());
        assertEquals(RuleEffect.ALLOW, engine.checkRules(principal, resource).getFinalEffect());
    }
    @Test void noBaselineNeverAllowsEvenWithOrdinaryAllowRule() {
        Rule r = new Rule.Builder().withName("allow").withEffect(RuleEffect.ALLOW)
            .withSecurityURI(new SecurityURI(new SecurityURIHeader("user", "docs", "doc", "view"), new SecurityURIBody())).build();
        engine.addRule(r.getSecurityURI().getHeader(), r);
        var result = engine.checkRules(principal, resource, RuleEffect.ALLOW);
        assertEquals(RuleEffect.DENY, result.getFinalEffect());
        assertEquals("NO_BASELINE", result.getReason());
        assertEquals(SecurityCheckResponse.DecidedBy.BASELINE, result.getDecidedBy());
    }
    @Test void requestApplicationWinsAndRealmSpecificOverridesWildcardAndInvalidationWorks() {
        baseline("fallback", "*", RuleEffect.DENY, null);
        baseline("specific", "r", RuleEffect.ALLOW, "dataDomain.tenantId:${pTenantId}");
        assertEquals("specific", engine.checkRules(principal, resource).getBaselineRef());
        policies.remove(1);
        assertEquals("specific", engine.checkRules(principal, resource).getBaselineRef());
        engine.clearCacheForRealm("r");
        assertEquals("fallback", engine.checkRules(principal, resource).getBaselineRef());
        principal.setApplicationId("other");
        assertEquals("NO_BASELINE", engine.checkRules(principal, resource).getReason());
        principal.setApplicationId(null);
        policies.clear(); engine.invalidateAllCaches();
        assertEquals("NO_BASELINE", engine.checkRules(principal, resource).getReason());
    }
    @Test void allowScopeUsesExistingFilterInterpolationAndUnresolvedFailsClosed() {
        Policy p = baseline("allow", "*", RuleEffect.ALLOW, "dataDomain.tenantId:${pTenantId}");
        var result = engine.checkRules(principal, resource);
        assertEquals("SCOPED", result.getDecisionScope());
        assertEquals(p.getBaseline().getScope(), result.getFilterConstraints().get(0).getAndFilterString());
        var filters = engine.getFilters(List.of(), principal, resource, UnversionedBaseModel.class);
        assertEquals(1, filters.size());
        assertEquals("tenant", filters.get(0).getValue());
        p.getBaseline().setScope("dataDomain.ownerId:${missingVariable}"); engine.clearCacheForRealm("r");
        filters = engine.getFilters(List.of(), principal, resource, UnversionedBaseModel.class);
        assertEquals(RuleFilterVariables.matchNothing().toString(), filters.get(0).toString());
    }
    @Test void warnKeepsDefaultsAndCountsDivergenceAndMissingOnce() {
        engine.baselineReporter.enforcement = PolicyBaselineReporter.Enforcement.WARN;
        var registry = new SimpleMeterRegistry();
        try {
            Metrics.addRegistry(registry);
            try {
                baseline("deny", "*", RuleEffect.DENY, null);
                for (int i = 0; i < 2; i++) assertEquals(RuleEffect.ALLOW, engine.checkRules(principal, resource, RuleEffect.ALLOW).getFinalEffect());
                assertEquals(1, registry.get("quantum.security.baseline.divergence").tag("app", "app").counter().count());
                policies.clear(); engine.clearCacheForRealm("r");
                for (int i = 0; i < 2; i++) assertEquals(RuleEffect.ALLOW, engine.checkRules(principal, resource, RuleEffect.ALLOW).getFinalEffect());
                assertEquals(1, registry.get("quantum.security.baseline.missing").tag("app", "app").counter().count());
            } finally { Metrics.removeRegistry(registry); }
        } finally { registry.close(); }
    }
    @Test void delegatedProviderReceivesBaselineDefaultAndMissingNeverDelegates() {
        var provider = org.mockito.Mockito.mock(com.e2eq.framework.model.auth.AuthorizationProvider.class);
        engine.authProviderFactory = org.mockito.Mockito.mock(com.e2eq.framework.model.auth.AuthProviderFactory.class);
        org.mockito.Mockito.when(engine.authProviderFactory.getAuthProvider()).thenReturn(provider);
        assertEquals("NO_BASELINE", engine.checkRules(principal, resource, RuleEffect.ALLOW).getReason());
        org.mockito.Mockito.verifyNoInteractions(provider);
        baseline("deny", "*", RuleEffect.DENY, null); engine.clearCacheForRealm("r");
        var response = new SecurityCheckResponse(principal, resource); response.setFinalEffect(RuleEffect.ALLOW);
        response.setDecidedBy(SecurityCheckResponse.DecidedBy.RULE);
        org.mockito.Mockito.when(provider.checkRules(principal, resource, null, null, RuleEffect.DENY, EvalMode.LEGACY)).thenReturn(response);
        assertEquals(RuleEffect.ALLOW, engine.checkRules(principal, resource, RuleEffect.ALLOW).getFinalEffect());
        org.mockito.Mockito.verify(provider).checkRules(principal, resource, null, null, RuleEffect.DENY, EvalMode.LEGACY);
    }
    @Test void unknownProviderProvenanceIsNeverReplacedByAllowBaseline() {
        var provider = org.mockito.Mockito.mock(com.e2eq.framework.model.auth.AuthorizationProvider.class);
        engine.authProviderFactory = org.mockito.Mockito.mock(com.e2eq.framework.model.auth.AuthProviderFactory.class);
        org.mockito.Mockito.when(engine.authProviderFactory.getAuthProvider()).thenReturn(provider);
        baseline("allow", "*", RuleEffect.ALLOW, "dataDomain.tenantId:${pTenantId}");
        var response = new SecurityCheckResponse(principal, resource); response.setFinalEffect(RuleEffect.DENY);
        org.mockito.Mockito.when(provider.checkRules(principal, resource, null, null, RuleEffect.ALLOW, EvalMode.LEGACY)).thenReturn(response);
        assertEquals(RuleEffect.DENY, engine.checkRules(principal, resource).getFinalEffect());
    }
    @Test void builtInSystemIdentityStillDecidesWithoutBaseline() {
        var systemEngine = new RuleContext() {
            @Override protected void addSystemRules() {
                Rule r = new Rule.Builder().withName("built-in-system").withPriority(0).withFinalRule(true)
                    .withEffect(RuleEffect.ALLOW).withSecurityURI(new SecurityURI(
                        new SecurityURIHeader("system", "*", "*", "*"), new SecurityURIBody())).build();
                addRule(r.getSecurityURI().getHeader(), r);
            }
        };
        systemEngine.baselineReporter = engine.baselineReporter;
        systemEngine.policyRepo = engine.policyRepo;
        systemEngine.baselineApplicationId = Optional.of("app");
        systemEngine.reloadFromRepo("r");
        principal.setRoles(new String[]{"system"});
        assertEquals(RuleEffect.ALLOW, systemEngine.checkRules(principal, resource).getFinalEffect());
        assertEquals(SecurityCheckResponse.DecidedBy.RULE, systemEngine.checkRules(principal, resource).getDecidedBy());
    }
    @Test void centralPolicyStoreInvalidationDropsEveryAffectedRequestRealm() {
        engine.policyStoreRealm = Optional.of("store");
        baseline("deny", "*", RuleEffect.DENY, null);
        assertEquals("deny", engine.checkRules(principal, resource).getBaselineRef());
        policies.clear(); engine.clearCacheForRealm("store");
        assertEquals("NO_BASELINE", engine.checkRules(principal, resource).getReason());
    }
    @Test void strictStartupRequiresConfiguredApplicationOwnBaselineAndRejectsAllErrors() {
        engine.baselineApplicationId = Optional.empty();
        assertTrue(assertThrows(IllegalStateException.class, engine::validateBaselineStartup).getMessage().contains("quantum.security.session.application-id"));
        engine.baselineApplicationId = Optional.of("app");
        assertTrue(assertThrows(IllegalStateException.class, engine::validateBaselineStartup).getMessage().contains("NO_BASELINE"));
        baseline("deny", "*", RuleEffect.DENY, null);
        assertDoesNotThrow(engine::validateBaselineStartup);
        baseline("duplicate", "*", RuleEffect.ALLOW, null);
        String message = assertThrows(IllegalStateException.class, engine::validateBaselineStartup).getMessage();
        assertTrue(message.contains("BASELINE_DUPLICATE")); assertTrue(message.contains("BASELINE_SHAPE"));
    }
}
