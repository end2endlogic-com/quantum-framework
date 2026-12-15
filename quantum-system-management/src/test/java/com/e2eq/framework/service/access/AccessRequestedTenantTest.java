package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.morphia.*;
import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.util.EnvConfigUtils;
import com.e2eq.framework.util.SecurityUtils;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** A shared row matching both A and B must not turn a B selector into authority. */
class AccessRequestedTenantTest {
    @Test void foreignTenantSelectorsCannotReadSharedRowsOrChangeTheCaller() {
        for (boolean stored : List.of(false, true)) {
            var service = new AccessInviteService();
            service.systemPrincipalAuthority = mock(SystemPrincipalAuthority.class);
            service.policyApplications = mock(RealmPolicyApplicationResolver.class);
            when(service.policyApplications.resolve("realm-a")).thenReturn("*");
            service.securityUtils = mock(SecurityUtils.class);
            var env = mock(EnvConfigUtils.class);
            when(service.securityUtils.getEnvConfigUtils()).thenReturn(env);
            when(env.getSystemUserId()).thenReturn("system");
            when(env.getSystemRealm()).thenReturn("catalog");
            service.ruleContext = new RuleContext();
            service.ruleContext.clear();
            addRule(service.ruleContext, "*", "*", "*", "dataDomain.tenantId:${pTenantId}", 0);
            if (stored) {
                addRule(service.ruleContext, "SECURITY", "USER_APP_ROLE", "LIST", "realmRefName:${defaultRealm} && tenantIds:${pTenantId}", -2);
                addRule(service.ruleContext, "SECURITY", "USER_REALM_ROLE", "*", "realmRefName:${defaultRealm} && authorizedTenantIds:${pTenantId}", -2);
                addRule(service.ruleContext, "system", "permission", "inspect", "realmRefName:${defaultRealm} && authorizedTenantIds:${pTenantId}", -2);
            }
            service.userRealmRoleRepo = mock(UserRealmRoleRepo.class);
            service.credentialRepo = mock(CredentialRepo.class);
            var shared = new UserRealmRole(); shared.setUserId("shared"); shared.setRealmRefName("realm-a");
            shared.setAuthorizedTenantIds(List.of("tenant-a", "tenant-b"));
            when(service.userRealmRoleRepo.getList(anyString(), anyInt(), anyInt(), anyList(), isNull())).thenReturn(List.of(shared));
            var bindings = new ApplicationAccessService();
            bindings.accessInviteService = service;
            bindings.accessDirectory = mock(ApplicationAccessDirectory.class);
            bindings.applicationRepo = mock(ApplicationRepo.class);
            bindings.userAppRoleRepo = mock(UserAppRoleRepo.class);
            bindings.envConfigUtils = env;
            bindings.securityUtils = service.securityUtils;
            var application = new Application(); application.setRefName("app");
            when(bindings.applicationRepo.findByRefNameWithIgnoreRules(anyString())).thenReturn(Optional.of(application));
            when(service.securityUtils.getSystemPrincipalContext()).thenReturn(new PrincipalContext.Builder().withUserId("system").withDefaultRealm("catalog").build());
            when(service.securityUtils.getSystemSecurityResourceContext()).thenReturn(new ResourceContext.Builder().withRealm("catalog").build());
            var row = new UserAppRole(); row.setRealmRefName("realm-a"); row.setTenantIds(List.of("tenant-a", "tenant-b"));
            when(bindings.userAppRoleRepo.getList(anyString(), anyInt(), anyInt(), anyList(), isNull())).thenReturn(List.of(row));
            var caller = new PrincipalContext.Builder().withUserId("admin-a").withDefaultRealm("realm-a")
                .withRoles(new String[]{"admin"}).withScope("AUTHENTICATED").withApplicationId("caller-app")
                .withDataDomain(new DataDomain("org", "account", "tenant-a", 0, "admin-a")).build();
            try (var scope = SecurityCallScope.open(caller, new ResourceContext.Builder().withRealm("realm-a").build())) {
                assertTrue(bindings.listBindings("realm-a", "app", "tenant-b").isEmpty());
                assertTrue(service.listTenantMembers("realm-a", "tenant-b").isEmpty());
                assertFalse(service.policyAllowsPermissionInspection("realm-a", "shared", "tenant-b"));
                verifyNoInteractions(bindings.userAppRoleRepo, service.userRealmRoleRepo);
                assertSame(caller, SecurityContext.getPrincipalContext().orElseThrow());
                assertEquals("tenant-a", caller.getDataDomain().getTenantId());
                var resource = new ResourceContext.Builder().withRealm("realm-a").withApplicationId("*")
                    .withArea("SECURITY").withFunctionalDomain("USER_REALM_ROLE").withAction("VIEW").build();
                assertEquals(RuleEffect.DENY, service.checkManagementPermission(RealmPolicyApplicationResolver.forPolicy(caller, "*"), resource,
                    java.util.Map.of("authorizedTenantIds", List.of("tenant-b"))).getFinalEffect());
                var allowed = service.checkManagementPermission(RealmPolicyApplicationResolver.forPolicy(caller, "*"), resource,
                    java.util.Map.of("authorizedTenantIds", List.of("tenant-a")));
                assertEquals(RuleEffect.ALLOW, allowed.getFinalEffect(), () -> "stored=" + stored + " " + allowed.getReason());
                assertSame(caller, SecurityContext.getPrincipalContext().orElseThrow());
                assertEquals(1, bindings.listBindings("realm-a", "app", "tenant-a").size());
                assertEquals(List.of("tenant-a"), row.getTenantIds());
            }
        }
    }
    private static void addRule(RuleContext rules, String area, String domain, String action, String filter, int priority) {
        var header = new SecurityURIHeader("admin", area, domain, action);
        var rule = new Rule.Builder().withName(domain).withSecurityURI(new SecurityURI(header, new SecurityURIBody()))
            .withEffect(RuleEffect.ALLOW).withAndFilterString(filter).withPriority(priority).withFinalRule(true).build();
        rules.addRule(header, rule);
    }
}
