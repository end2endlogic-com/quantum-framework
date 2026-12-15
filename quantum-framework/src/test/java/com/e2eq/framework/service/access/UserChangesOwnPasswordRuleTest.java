package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.morphia.interceptors.PermissionRuleInterceptor;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.util.SecurityUtils;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** The built-in self-service rule: a plain user changes their own password and nothing else. */
class UserChangesOwnPasswordRuleTest {
    private RuleContext rules() throws Exception {
        var rules = new RuleContext();
        var security = new SecurityUtils() {
            @Override public SecurityURIHeader getSystemSecurityHeader() { return new SecurityURIHeader("system-user", "SECURITY", "*", "*"); }
            @Override public SecurityURIBody getSystemSecurityBody() { return new SecurityURIBody(); }
            @Override public DataDomain getSystemDataDomain() { return new DataDomain("system", "system", "system", 0, "system-user"); }
        };
        var field = RuleContext.class.getDeclaredField("securityUtils"); field.setAccessible(true); field.set(rules, security);
        assertFalse(rules.getDefaultSystemPolicies().isEmpty()); // loads the built-in rules, no seed or vocabulary
        return rules;
    }
    private PrincipalContext user(String userId) {
        return new PrincipalContext.Builder().withUserId(userId).withDefaultRealm("tenant-realm").withApplicationId("*")
            .withScope("AUTHENTICATED").withRoles(new String[]{"user"})
            .withDataDomain(new DataDomain("org", "account", "tenant-a", 0, userId)).build();
    }
    private ResourceContext credentials(String action) {
        return new ResourceContext.Builder().withRealm("tenant-realm").withApplicationId("*")
            .withArea("security").withFunctionalDomain("credential_userid_password").withAction(action).build();
    }
    private CredentialUserIdPassword credentialOf(String userId) {
        var credential = new CredentialUserIdPassword();
        credential.setUserId(userId);
        // Created by an admin: the owner is the admin, not the user (as stored by Auth).
        credential.setDataDomain(new DataDomain("org", "account", "tenant-a", 0, "the-admin"));
        return credential;
    }

    @Test void aUserChangesTheirOwnPasswordButNotAnotherUsers() throws Exception {
        var rules = rules();
        var alice = user("alice");
        var resource = credentials(RuleContext.USER_CHANGE_PASSWORD_ACTION);
        var decision = rules.checkRules(alice, resource);
        assertEquals(RuleEffect.ALLOW, decision.getFinalEffect());
        assertDoesNotThrow(() -> rules.enforceWriteFilters(alice, resource, decision, credentialOf("alice")));
        assertThrows(SecurityCheckException.class, () -> rules.enforceWriteFilters(alice, resource, decision, credentialOf("bob")));
        assertTrue(PermissionRuleInterceptor.isWriteAction(RuleContext.USER_CHANGE_PASSWORD_ACTION));
    }

    @Test void theRuleGrantsNoOtherCredentialAction() throws Exception {
        var rules = rules();
        for (String action : new String[]{"create", "update", "delete", "save"}) {
            assertNotEquals(RuleEffect.ALLOW, rules.checkRules(user("alice"), credentials(action)).getFinalEffect(), action);
        }
    }
}
