package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.UserGroup;
import com.e2eq.framework.model.security.ApplicationAccessException;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.security.runtime.RuleContext;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Field;
import static org.junit.jupiter.api.Assertions.*;

class MorphiaRepoUIActionScopeTest {
    @Test void systemRowActionsRetainTheResourceApplicationForPoliciesAndGroups() throws Exception {
        var rules = rules();
        var principal = principal(null);
        var resource = resource("quantum-system");
        try (var scope = SecurityCallScope.open(principal, resource)) {
            var policies = new PolicyRepo(); policies.ruleContext = rules;
            var policy = new Policy(); policy.setRefName("APP_POLICY"); policy.setDataDomain(domain());
            assertDoesNotThrow(() -> policies.fillUIActions(policy));
            var groups = new UserGroupRepo(); groups.ruleContext = rules;
            var group = new UserGroup(); group.setRefName("app-group"); group.setDataDomain(domain());
            assertDoesNotThrow(() -> groups.fillUIActions(group));
            assertSame(principal, SecurityContext.getPrincipalContext().orElseThrow());
            assertSame(resource, SecurityContext.getResourceContext().orElseThrow());
            assertNull(principal.getApplicationId());
        }
    }

    @Test void aDifferentResourceApplicationStillFailsClosed() throws Exception {
        var repo = new PolicyRepo(); repo.ruleContext = rules();
        var policy = new Policy(); policy.setRefName("APP_POLICY"); policy.setDataDomain(domain());
        try (var scope = SecurityCallScope.open(principal("tenant-app"), resource("other-app"))) {
            var error = assertThrows(ApplicationAccessException.class, () -> repo.fillUIActions(policy));
            assertEquals(ApplicationAccessException.Code.APPLICATION_SCOPE_MISMATCH, error.code());
        }
    }

    @Test void principalApplicationStillWorksWithoutAResourceApplication() throws Exception {
        var repo = new PolicyRepo(); repo.ruleContext = rules();
        var policy = new Policy(); policy.setRefName("APP_POLICY"); policy.setDataDomain(domain());
        try (var scope = SecurityCallScope.open(principal("tenant-app"), resource(null))) {
            assertDoesNotThrow(() -> repo.fillUIActions(policy));
        }
    }

    private static RuleContext rules() throws Exception {
        var rules = new RuleContext();
        Field required = RuleContext.class.getDeclaredField("requireApplicationScope");
        required.setAccessible(true); required.setBoolean(rules, true);
        return rules;
    }
    private static DataDomain domain() { return new DataDomain("org", "account", "tenant", 0, "system"); }
    private static PrincipalContext principal(String app) {
        return new PrincipalContext.Builder().withUserId("system").withRoles(new String[]{"system"})
            .withScope("systemGenerated").withApplicationId(app).withDefaultRealm("auth").withDataDomain(domain()).build();
    }
    private static ResourceContext resource(String app) {
        return new ResourceContext.Builder().withApplicationId(app).withArea("SECURITY")
            .withFunctionalDomain("POLICY").withAction("LIST").build();
    }
}
