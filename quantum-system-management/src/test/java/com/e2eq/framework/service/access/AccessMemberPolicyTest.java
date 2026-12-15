package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.morphia.UserRealmRoleRepo;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.util.SecurityUtils;
import com.e2eq.framework.util.EnvConfigUtils;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class AccessMemberPolicyTest {
    @Test void denialStopsBeforeMembershipRead() {
        AccessInviteService service = new AccessInviteService();
        service.systemPrincipalAuthority = mock(SystemPrincipalAuthority.class);
        service.ruleContext = mock(RuleContext.class);
        service.policyApplications = mock(RealmPolicyApplicationResolver.class);
        when(service.policyApplications.resolve("realm-a")).thenReturn("realm-app");
        service.userRealmRoleRepo = mock(UserRealmRoleRepo.class);
        service.securityUtils = mock(SecurityUtils.class);
        EnvConfigUtils env = mock(EnvConfigUtils.class);
        when(service.securityUtils.getEnvConfigUtils()).thenReturn(env);
        when(env.getSystemUserId()).thenReturn("system");
        PrincipalContext caller = new PrincipalContext.Builder().withUserId("member")
            .withApplicationId("caller-app").withScope("AUTHENTICATED").withDefaultRealm("realm-a").withRoles(new String[]{"user"})
            .withDataDomain(new DataDomain("org", "account", "tenant-a", 0, "member")).build();
        SecurityCheckResponse denied = mock(SecurityCheckResponse.class);
        when(denied.getFinalEffect()).thenReturn(RuleEffect.DENY);
        when(service.ruleContext.checkRules(any(PrincipalContext.class), any(ResourceContext.class))).thenReturn(denied);
        try (var scope = SecurityCallScope.open(caller, new ResourceContext.Builder().withRealm("realm-a").withArea("SECURITY").withFunctionalDomain("USER_REALM_ROLE").withAction("LIST").build())) {
            assertThrows(ForbiddenException.class, () -> service.listTenantMembers("realm-a", "tenant-a"));
        }
        verifyNoInteractions(service.userRealmRoleRepo);
        verify(service.ruleContext).checkRules(argThat(p -> "realm-app".equals(p.getApplicationId())), argThat(r -> "realm-app".equals(r.getApplicationId())));
    }
    @Test void allAccessActionsEvaluateAndReadInTheRealmApplicationThenRestoreCaller() {
        var service = new AccessInviteService();
        service.securityUtils = mock(SecurityUtils.class);
        var env = mock(EnvConfigUtils.class);
        when(service.securityUtils.getEnvConfigUtils()).thenReturn(env);
        when(env.getSystemUserId()).thenReturn("system");
        service.systemPrincipalAuthority = mock(SystemPrincipalAuthority.class);
        service.policyApplications = mock(RealmPolicyApplicationResolver.class);
        when(service.policyApplications.resolve("realm-a")).thenReturn("app-a");
        service.ruleContext = new RuleContext(); service.ruleContext.clear();
        var caller = new PrincipalContext.Builder().withApplicationId("auth-app").withDefaultRealm("realm-a")
            .withUserId("admin-a").withSubjectId("subject-a").withRoles(new String[]{"admin"})
            .withScope("AUTHENTICATED").withCustomProperty("claim", "kept")
            .withDataDomain(new DataDomain("org", "account", "tenant-a", 0, "admin-a")).build();
        try (var outer = SecurityCallScope.open(caller, new ResourceContext.Builder().withRealm("realm-a").build())) {
            for (String domain : java.util.List.of("USER_REALM_ROLE", "ACCESS_INVITE", "USER_APP_ROLE", "permission")) {
                String area = domain.equals("permission") ? "system" : "SECURITY";
                var header = new SecurityURIHeader("admin", area, domain, "LIST");
                var rule = new com.e2eq.framework.model.security.Rule.Builder().withName(domain)
                    .withSecurityURI(new SecurityURI(header, new SecurityURIBody())).withEffect(RuleEffect.ALLOW).build();
                service.ruleContext.addRule(header, rule);
                var resource = service.requirePolicy("realm-a", area, domain, "LIST");
                assertEquals("app-a", resource.getApplicationId());
                try (var inner = service.openPolicyScope(resource)) {
                    var projected = SecurityContext.getPrincipalContext().orElseThrow();
                    assertEquals("app-a", projected.getApplicationId());
                    assertEquals(caller.getUserId(), projected.getUserId());
                    assertEquals(caller.getSubjectId(), projected.getSubjectId());
                    assertArrayEquals(caller.getRoles(), projected.getRoles());
                    assertEquals(caller.getDataDomain(), projected.getDataDomain());
                    assertEquals(caller.getCustomProperties(), projected.getCustomProperties());
                }
                assertSame(caller, SecurityContext.getPrincipalContext().orElseThrow());
            }
            assertThrows(ForbiddenException.class, () -> service.requirePolicy("realm-b", "SECURITY", "USER_REALM_ROLE", "LIST"));
        }
    }
    @Test void fallbackBindingProbeUsesTargetTenantAndDoesNotMutateCaller() {
        var service = new AccessInviteService();
        service.systemPrincipalAuthority = mock(SystemPrincipalAuthority.class);
        service.policyApplications = mock(RealmPolicyApplicationResolver.class);
        when(service.policyApplications.resolve("shared")).thenReturn("*");
        service.ruleContext = mock(RuleContext.class);
        service.securityUtils = mock(SecurityUtils.class);
        var env = mock(EnvConfigUtils.class);
        when(service.securityUtils.getEnvConfigUtils()).thenReturn(env);
        when(env.getSystemUserId()).thenReturn("system");
        var decision = new SecurityCheckResponse(); decision.setFinalEffect(RuleEffect.ALLOW);
        when(service.ruleContext.checkRules(any(), any())).thenReturn(decision);
        var caller = new PrincipalContext.Builder().withUserId("admin").withDefaultRealm("shared")
            .withScope("AUTHENTICATED").withRoles(new String[]{"admin"})
            .withDataDomain(new DataDomain("org", "account", "tenant-a", 0, "admin")).build();
        try (var scope = SecurityCallScope.open(caller, new ResourceContext.Builder().withRealm("shared").build())) {
            service.bindingAuthority("shared", java.util.List.of("tenant-b"));
        }
        verify(service.ruleContext).enforceWriteFilters(any(), any(), eq(decision), argThat(row ->
            "tenant-b".equals(row.getDataDomain().getTenantId())));
        assertEquals("tenant-a", caller.getDataDomain().getTenantId());
    }

}
