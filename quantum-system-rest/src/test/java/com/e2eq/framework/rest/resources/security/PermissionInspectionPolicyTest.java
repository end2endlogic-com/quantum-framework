package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.SecurityURI;
import com.e2eq.framework.model.securityrules.SecurityURIBody;
import com.e2eq.framework.model.securityrules.SecurityURIHeader;
import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.service.access.AccessInviteService;
import jakarta.enterprise.inject.Vetoed;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Platform operators may inspect any identity in any realm when a policy allows their platform roles
 * {@code system/permission/inspect} with an unscoped rule. Platform roles come from Auth's records
 * (credential plus system-realm assignment), never the token. A scoped allow (a tenant admin's rule)
 * does not count here; the realm-admin check decides those callers.
 */
class PermissionInspectionPolicyTest {
    static final String PLATFORM = "system-com";

    @Vetoed
    static class Roles extends AccessInviteService {
        private final Set<String> roles;
        Roles(String... roles) { this.roles = Set.of(roles); }
        @Override public Set<String> platformRoles(PrincipalContext caller) { return roles; }
        @Override public String platformRealm() { return PLATFORM; }
        @Override public String policyApplicationId(String realm) { return "platform-app"; }
    }

    static Rule rule(String name, String identity, String area, String domain, String action, String filter, int priority) {
        SecurityURIHeader header = new SecurityURIHeader.Builder()
            .withIdentity(identity).withArea(area).withFunctionalDomain(domain).withAction(action).build();
        SecurityURIBody body = new SecurityURIBody.Builder()
            .withRealm("*").withOrgRefName("*").withAccountNumber("*").withTenantId("*")
            .withOwnerId("*").withDataSegment("*").build();
        Rule.Builder builder = new Rule.Builder().withName(name).withSecurityURI(new SecurityURI(header, body))
            .withEffect(RuleEffect.ALLOW).withPriority(priority).withFinalRule(true);
        if (filter != null) builder.withAndFilterString(filter);
        return builder.build();
    }

    /** The seeded platform rules plus the framework's tenant-admin rule, as a deployed Auth has them. */
    static RuleContext rules(boolean withInspectRule) {
        RuleContext rules = new RuleContext();
        for (Rule rule : new Rule[]{
                rule("tenant admin can administer the tenant records", "admin", "*", "*", "*", "dataDomain.tenantId:${pTenantId}", 0),
                rule("system-platform-allow", "system", "*", "*", "*", null, 100),
                rule("admin-platform-allow", "admin", "*", "*", "*", null, 100)}) {
            rules.addRule(rule.getSecurityURI().getHeader(), rule);
        }
        if (withInspectRule) {
            Rule inspect = rule("system-inspects-permissions", "system", "system", "permission", "inspect", null, -20);
            rules.addRule(inspect.getSecurityURI().getHeader(), inspect);
        }
        return rules;
    }

    static boolean allows(RuleContext rules, String... platformRoles) {
        PermissionResource resource = new PermissionResource();
        resource.accessInviteService = new Roles(platformRoles);
        resource.ruleContext = rules;
        PrincipalContext caller = new PrincipalContext.Builder().withUserId("operator").withDefaultRealm("home-D1")
            .withScope("AUTHENTICATED").withRoles(new String[]{"user"})
            .withDataDomain(new DataDomain("home", "0000000001", "home-D1", 0, "operator")).build();
        return resource.platformPolicyAllowsInspection(caller);
    }

    @Test
    void unownedPlatformRealmDoesNotPreventTenantInspection() {
        PermissionResource resource = new PermissionResource();
        resource.accessInviteService = new Roles("user") {
            @Override public String policyApplicationId(String realm) {
                throw new jakarta.ws.rs.ForbiddenException("REALM_POLICY_APPLICATION_REQUIRED");
            }
        };
        resource.ruleContext = rules(false);
        var caller = new PrincipalContext.Builder().withUserId("tenant-admin")
            .withDefaultRealm("realm-a").withRoles(new String[]{"admin"})
            .withDataDomain(new DataDomain("org", "account", "tenant-a", 0, "tenant-admin")).build();
        assertFalse(resource.platformPolicyAllowsInspection(caller));
    }

    @Test
    void aSystemRoleHolderMayInspect() {
        assertTrue(allows(rules(false), "system"));
        assertTrue(allows(rules(true), "system"));
    }

    @Test
    void systemAndAdminTogetherNeedTheInspectRuleDecidedBeforeTheTenantAdminRule() {
        assertFalse(allows(rules(false), "system", "admin"), "the tenant admin's scoped rule decides first");
        assertTrue(allows(rules(true), "system", "admin"));
    }

    @Test
    void anEarlierFilteredAllowScopesTheDecisionEvenWhenAnUnfilteredRuleWins() {
        RuleContext rules = new RuleContext();
        Rule scoped = rule("system-inspects-own-tenant", "system", "system", "permission", "inspect",
                "dataDomain.tenantId:${pTenantId}", -30);
        scoped.setFinalRule(false);
        Rule open = rule("system-inspects-permissions", "system", "system", "permission", "inspect", null, -20);
        rules.addRule(scoped.getSecurityURI().getHeader(), scoped);
        rules.addRule(open.getSecurityURI().getHeader(), open);
        assertFalse(allows(rules, "system"), "the scoped allow's filter is kept on the decision");
    }

    @Test
    void noOneElseGetsPlatformInspection() {
        RuleContext rules = rules(true);
        assertFalse(allows(rules, "admin"), "a tenant admin's allow is scoped");
        assertFalse(allows(rules, "user"));
        assertFalse(allows(rules), "no platform roles");
    }
}
