package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.util.SecurityUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** Real built-ins and the access pack together; no Mongo or synthesized replacement defaults. */
class RealmAccessPolicyPrecedenceTest {
    private RuleContext rules(boolean stored) throws Exception {
        var rules = new RuleContext();
        var security = new SecurityUtils() {
            @Override public SecurityURIHeader getSystemSecurityHeader() { return new SecurityURIHeader("system-user", "SECURITY", "*", "*"); }
            @Override public SecurityURIBody getSystemSecurityBody() { return new SecurityURIBody(); }
            @Override public DataDomain getSystemDataDomain() { return new DataDomain("system", "system", "system", 0, "system-user"); }
        };
        var field = RuleContext.class.getDeclaredField("securityUtils"); field.setAccessible(true); field.set(rules, security);
        assertTrue(rules.getDefaultSystemPolicies().stream().anyMatch(p -> "system-default-admin".equals(p.getRefName())));
        if (stored) try (var input = getClass().getResourceAsStream("/access-policy/policies.json")) {
            for (var policy : new ObjectMapper().readValue(input, Policy[].class))
                for (var rule : policy.getRules()) rules.addRule(rule.getSecurityURI().getHeader(), rule);
        }
        return rules;
    }
    private PrincipalContext caller(String realm, String... roles) {
        return new PrincipalContext.Builder().withUserId("caller").withDefaultRealm(realm).withApplicationId("*")
            .withScope("AUTHENTICATED").withRoles(roles).withDataDomain(new DataDomain("org", "account", "tenant-a", 0, "caller")).build();
    }
    private ResourceContext resource(String realm, String domain, String action) {
        return new ResourceContext.Builder().withRealm(realm).withApplicationId("*")
            .withArea(domain.equals("permission") ? "system" : "SECURITY").withFunctionalDomain(domain).withAction(action).build();
    }
    @Test void systemAndSharedRealmsRetainBuiltInTenantAdminWithoutSeedsOrVocabulary() throws Exception {
        var rules = rules(false);
        for (String realm : List.of("system-com", "shared")) {
            var principal = caller(realm, "admin"); var resource = resource(realm, "USER_APP_ROLE", "UPDATE");
            var decision = rules.checkRules(principal, resource);
            assertEquals(RuleEffect.ALLOW, decision.getFinalEffect());
            assertEquals(0, decision.getWinningRulePriority());
            var row = new UserAppRole(); row.setDataDomain(principal.getDataDomain());
            assertDoesNotThrow(() -> rules.enforceWriteFilters(principal, resource, decision, row));
            row.setDataDomain(new DataDomain("org", "account", "tenant-b", 0, "other"));
            assertThrows(SecurityCheckException.class, () -> rules.enforceWriteFilters(principal, resource, decision, row));
            assertEquals(RuleEffect.ALLOW, rules.checkRules(caller(realm, "system"), resource).getFinalEffect());
        }
    }
    @Test void storedMembershipAndInspectionPoliciesPreemptBuiltInCatalogPartitionFilter() throws Exception {
        var rules = rules(true); var principal = caller("realm-a", "admin", "user");
        for (String domain : List.of("USER_REALM_ROLE", "permission")) {
            var resource = resource("realm-a", domain, domain.equals("permission") ? "inspect" : "LIST");
            var decision = rules.checkRules(principal, resource);
            assertEquals(-2, decision.getWinningRulePriority());
            var row = new UserRealmRole(); row.setRealmRefName("realm-a"); row.setAuthorizedTenantIds(List.of("tenant-a"));
            row.setDataDomain(new DataDomain("catalog", "catalog", "system.com", 0, "other"));
            assertDoesNotThrow(() -> rules.enforceWriteFilters(principal, resource, decision, row));
            row.setAuthorizedTenantIds(List.of("tenant-b"));
            assertThrows(SecurityCheckException.class, () -> rules.enforceWriteFilters(principal, resource, decision, row));
            row.setAuthorizedTenantIds(List.of("tenant-a"));
            assertDoesNotThrow(() -> rules.enforceWriteFilters(principal, resource, rules.checkRules(principal, resource), row));
            row.setRealmRefName("realm-b");
            assertThrows(SecurityCheckException.class, () -> rules.enforceWriteFilters(principal, resource, decision, row));
        }
    }
    @Test void bindingListAndGrantChecksUseTargetTenantRatherThanCallersDataDomain() throws Exception {
        var rules = rules(true); var principal = caller("realm-a", "admin");
        for (String action : List.of("LIST", "UPDATE")) {
            var resource = resource("realm-a", "USER_APP_ROLE", action);
            var decision = rules.checkRules(principal, resource);
            var row = new UserAppRole(); row.setRealmRefName("realm-a"); row.setDataDomain(principal.getDataDomain());
            row.setTenantIds(List.of("tenant-b"));
            assertThrows(SecurityCheckException.class, () -> rules.enforceWriteFilters(principal, resource, decision, row));
            row.setTenantIds(List.of("tenant-a"));
            assertDoesNotThrow(() -> rules.enforceWriteFilters(principal, resource, rules.checkRules(principal, resource), row));
        }
    }
    @Test void mixedSuperuserWinsAndUserCannotListMembersOrManageInvites() throws Exception {
        var rules = rules(true);
        for (String domain : List.of("USER_REALM_ROLE", "ACCESS_INVITE", "USER_APP_ROLE", "APPLICATION_INSTALL")) {
            var resource = resource("realm-a", domain, "LIST");
            assertEquals(-3, rules.checkRules(caller("realm-a", "user", "admin", "superuser"), resource).getWinningRulePriority());
            assertEquals(RuleEffect.DENY, rules.checkRules(caller("realm-a", "user"), resource).getFinalEffect());
        }
    }
}
