package com.e2eq.framework.rest.filters;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.security.runtime.RuleContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Characterizes the existing engine contract used by Authenticated pre-authorization, without HTTP or DB. */
class AuthenticatedPolicyRuleContextTest {
    private final RuleContext rules = new RuleContext();
    private final PrincipalContext principal = new PrincipalContext.Builder()
            .withDefaultRealm("tenant-a").withUserId("alice").withRoles(new String[]{"editor"})
            .withDataDomain(new DataDomain("org-a", "account-a", "t-a", 0, "alice")).build();
    private final ResourceContext resource = new ResourceContext.Builder().withRealm("tenant-a")
            .withArea("TEST").withFunctionalDomain("AUTHENTICATED_POLICY").withAction("view").build();

    @Test
    void noMatchUsesTheSuppliedDefaultAndDefaultDecisionScope() {
        for (RuleEffect effect : RuleEffect.values()) {
            var response = rules.checkRules(principal, resource, effect);
            assertEquals(effect, response.getFinalEffect());
            assertEquals(effect.name(), response.getDecision());
            assertEquals("DEFAULT", response.getDecisionScope());
            assertEquals("NA-" + effect.name(), response.getNaLabel());
        }
    }

    @Test
    void matchingDenyReplacesAllowDefaultAndFinalityStillStopsEvaluation() {
        seed("deny", RuleEffect.DENY, 10, true, null);
        seed("later-allow", RuleEffect.ALLOW, 20, true, null);
        var response = rules.checkRules(principal, resource, RuleEffect.ALLOW);
        assertEquals(RuleEffect.DENY, response.getFinalEffect());
        assertEquals("DENY", response.getDecision());
        assertEquals("EXACT", response.getDecisionScope());
        assertEquals("deny", response.getWinningRuleName());
    }

    @Test
    void matchingAllowRetainsExistingLastApplicableOrdering() {
        seed("non-final-deny", RuleEffect.DENY, 10, false, null);
        seed("allow", RuleEffect.ALLOW, 20, true, null);
        var response = rules.checkRules(principal, resource, RuleEffect.ALLOW);
        assertEquals(RuleEffect.ALLOW, response.getFinalEffect());
        assertEquals("ALLOW", response.getDecision());
        assertEquals("EXACT", response.getDecisionScope());
        assertEquals("allow", response.getWinningRuleName());
    }

    @Test
    void filteredAllowRetainsScopedHandlingWithEitherDefault() {
        seed("filtered", RuleEffect.ALLOW, 10, true, "dataDomain.tenantId:${pTenantId}");
        for (RuleEffect effect : RuleEffect.values()) {
            var response = rules.checkRules(principal, resource, effect);
            assertEquals(RuleEffect.ALLOW, response.getFinalEffect());
            assertEquals("ALLOW", response.getDecision());
            assertEquals("SCOPED", response.getDecisionScope());
            assertTrue(response.isScopedConstraintsPresent());
            assertFalse(response.getScopedConstraints().isEmpty());
        }
    }

    private void seed(String name, RuleEffect effect, int priority, boolean finalRule, String filter) {
        var header = new SecurityURIHeader.Builder().withIdentity("editor").withArea("TEST")
                .withFunctionalDomain("AUTHENTICATED_POLICY").withAction("view").build();
        var body = new SecurityURIBody.Builder().withRealm("*").withOrgRefName("*")
                .withAccountNumber("*").withTenantId("*").withDataSegment("*")
                .withOwnerId("*").withResourceId("*").build();
        rules.addRule(header, new Rule.Builder().withName(name).withSecurityURI(new SecurityURI(header, body))
                .withEffect(effect).withPriority(priority).withFinalRule(finalRule).withAndFilterString(filter).build());
    }
}
