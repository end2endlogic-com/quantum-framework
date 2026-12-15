package com.e2eq.framework.securityrules;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.util.SecurityUtils;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BuiltInIssuancePolicyTest {
    static RuleContext builtIns() {
        var security = mock(SecurityUtils.class);
        when(security.getSystemSecurityHeader()).thenReturn(new SecurityURIHeader.Builder()
                .withIdentity("root").withArea("*").withFunctionalDomain("*").withAction("*").build());
        when(security.getSystemSecurityBody()).thenReturn(body());
        var rules = new RuleContext(security, null);
        rules.getDefaultSystemPolicies();
        return rules;
    }
    static SecurityURIBody body() {
        return new SecurityURIBody.Builder().withRealm("*").withOrgRefName("*").withAccountNumber("*")
                .withTenantId("*").withOwnerId("*").withDataSegment("*").withResourceId("*").build();
    }
    static RuleEffect decide(RuleContext rules, String action, String... roles) {
        var principal = new PrincipalContext.Builder().withUserId("member").withDefaultRealm("runtime-realm")
                .withDataDomain(new DataDomain("org", "account", "tenant-a", 0, "member")).withRoles(roles).build();
        var resource = new ResourceContext.Builder().withRealm("runtime-realm").withArea("SECURITY")
                .withFunctionalDomain("CREDENTIAL_USERID_PASSWORD").withAction(action).build();
        return rules.checkRules(principal, resource).getFinalEffect();
    }
    @Test void runtimeRealmBeforeAnySeedsRefusesTenantDelegation() {
        var rules = builtIns();
        assertEquals(RuleEffect.DENY, decide(rules, "ISSUE_DELEGATING", "admin", "user"));
        assertEquals(RuleEffect.DENY, decide(rules, "ISSUE_DELEGATING", "user", "admin"));
        assertEquals(RuleEffect.ALLOW, decide(rules, "ISSUE_APPLICATION", "admin"));
        assertEquals(RuleEffect.ALLOW, decide(rules, "ISSUE_DELEGATING", "system", "admin"));
    }
    @Test void superuserRealmPolicyPrecedesAdminButExternalAlwaysRefuses() {
        var rules = builtIns();
        var header = new SecurityURIHeader.Builder().withIdentity("superuser").withArea("SECURITY")
                .withFunctionalDomain("CREDENTIAL_USERID_PASSWORD").withAction("*").build();
        rules.addRule(header, new Rule.Builder().withName("realm-superuser").withSecurityURI(new SecurityURI(header, body()))
                .withEffect(RuleEffect.ALLOW).withPriority(-3).withFinalRule(true).build());
        assertEquals(RuleEffect.ALLOW, decide(rules, "ISSUE_DELEGATING", "admin", "superuser"));
        for (String action : new String[]{"ISSUE_APPLICATION", "ISSUE_DELEGATING"}) {
            assertEquals(RuleEffect.DENY, decide(rules, action, "admin", "external"));
            assertEquals(RuleEffect.DENY, decide(rules, action, "external", "superuser", "admin"));
            assertEquals(RuleEffect.DENY, decide(rules, action, "system", "external"));
        }
    }
}
