package com.e2eq.framework.securityrules;

import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.util.EnvConfigUtils;
import com.e2eq.framework.util.SecurityUtils;
import com.e2eq.framework.model.securityrules.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuleContextNoImplicitAdminTest {
    @Test void startupAndReloadNeverRecreateTheRetiredAdminGrant() {
        var security = mock(SecurityUtils.class);
        var header = new SecurityURIHeader.Builder().withIdentity("system@test")
            .withArea("*").withFunctionalDomain("*").withAction("*").build();
        var body = new SecurityURIBody.Builder().withRealm("*").withOrgRefName("*")
            .withAccountNumber("*").withTenantId("*").withOwnerId("*").withDataSegment("*").build();
        when(security.getSystemSecurityHeader()).thenReturn(header);
        when(security.getSystemSecurityBody()).thenReturn(body);
        var rules = new RuleContext(security, mock(EnvConfigUtils.class));
        assertTrue(rules.getDefaultSystemPolicies().stream().noneMatch(p -> "system-default-admin".equals(p.getRefName())));
        rules.reloadFromRepo("realm-a");
        assertTrue(rules.rulesForIdentity("admin").orElse(java.util.List.of()).isEmpty());
        var caller = new PrincipalContext.Builder().withUserId("admin-a").withDefaultRealm("realm-a")
            .withRoles(new String[]{"admin"}).withScope("AUTHENTICATED")
            .withDataDomain(new com.e2eq.framework.model.persistent.base.DataDomain("org", "account", "tenant-a", 0, "admin-a")).build();
        for (String realm : java.util.List.of("realm-a", "realm-b")) {
            var resource = new ResourceContext.Builder().withRealm(realm).withArea("SECURITY")
                .withFunctionalDomain("USER_REALM_ROLE").withAction("LIST").build();
            assertEquals(RuleEffect.DENY, rules.checkRules(caller, resource).getFinalEffect(),
                "An admin label is not a policy grant, in either realm");
        }
    }
}
