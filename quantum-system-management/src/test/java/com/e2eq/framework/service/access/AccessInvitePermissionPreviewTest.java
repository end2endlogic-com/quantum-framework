package com.e2eq.framework.service.access;

import com.e2eq.framework.api.system.SystemDirectory;
import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.system.membership.RealmMembershipService;
import com.e2eq.framework.util.SecurityUtils;
import org.junit.jupiter.api.Test;
import java.util.Map;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class AccessInvitePermissionPreviewTest {
    @Test void bodyAndLegacySnapshotUseTheCreateScopeAndWriteGuard() {
        var service = new AccessInviteService();
        service.ruleContext = new RuleContext(); service.ruleContext.clear();
        var header = new SecurityURIHeader("admin", "SECURITY", "ACCESS_INVITE", "CREATE");
        service.ruleContext.addRule(header, new Rule.Builder().withName("tenant-invite")
            .withSecurityURI(new SecurityURI(header, new SecurityURIBody())).withEffect(RuleEffect.ALLOW)
            .withAndFilterString("dataDomain.tenantId:${pTenantId}").withFinalRule(true).build());
        var domain = new DataDomain("org", "account", "T1", 0, "admin");
        var principal = new PrincipalContext.Builder().withUserId("admin").withDefaultRealm("realm")
            .withApplicationId("app").withScope("AUTHENTICATED").withRoles(new String[]{"admin"}).withDataDomain(domain).build();
        var resource = new ResourceContext.Builder().withRealm("realm").withApplicationId("app")
            .withArea("SECURITY").withFunctionalDomain("ACCESS_INVITE").withAction("CREATE").build();
        service.systemPrincipalAuthority = mock(SystemPrincipalAuthority.class);
        service.securityUtils = mock(SecurityUtils.class);
        var env = mock(com.e2eq.framework.util.EnvConfigUtils.class);
        when(service.securityUtils.getEnvConfigUtils()).thenReturn(env);
        when(env.getAnonymousUserId()).thenReturn("anonymous");
        when(env.getSystemUserId()).thenReturn("system");
        when(service.securityUtils.getSystemPrincipalContext()).thenReturn(principal);
        when(service.securityUtils.getSystemSecurityResourceContext()).thenReturn(resource);
        service.policyApplications = mock(RealmPolicyApplicationResolver.class);
        when(service.policyApplications.resolve("realm")).thenReturn("app");
        service.systemDirectory = mock(SystemDirectory.class);
        var realm = Realm.builder().refName("realm").emailDomain("example.test").databaseName("realm").domainContext(DomainContext.builder()
            .defaultRealm("realm").tenantId("T1").orgRefName("org").accountId("account").build()).build();
        when(service.systemDirectory.findRealmByRefName("realm")).thenReturn(Optional.of(realm));
        service.realmMembershipService = mock(RealmMembershipService.class);
        service.acceptancePolicies = mock(InviteAcceptancePolicies.class);
        var policy = mock(InviteAcceptancePolicy.class);
        when(service.acceptancePolicies.forCreate(eq(realm), isNull())).thenReturn(policy);
        when(policy.inviteRecordDataDomain(any())).thenReturn(domain);
        service.dataDomainResolver = mock(com.e2eq.framework.model.persistent.morphia.interceptors.ddpolicy.DataDomainResolver.class);
        when(service.dataDomainResolver.resolveForQuery(any(), anyString(), anyString(), eq(AccessInvite.class)))
            .thenReturn(DataDomainResolution.resolved(domain));
        for (String shape : java.util.List.of("scope", "dataDomain")) {
            for (String tenant : java.util.List.of("T1", "T2")) {
                try (var context = SecurityCallScope.open(principal, resource)) {
                    var result = service.checkManagementPermission(principal, resource,
                        Map.of(shape, Map.of("tenantId", tenant), "email", "new@example.test"));
                    assertEquals(tenant.equals("T1") ? RuleEffect.ALLOW : RuleEffect.DENY, result.getFinalEffect());
                    assertSame(principal, SecurityContext.getPrincipalContext().orElseThrow());
                }
            }
        }
        // Even an acceptance policy selecting another storage partition must pass the real write guard.
        when(policy.inviteRecordDataDomain(any())).thenReturn(new DataDomain("org", "account", "T2", 0, "admin"));
        try (var context = SecurityCallScope.open(principal, resource)) {
            assertEquals(RuleEffect.DENY, service.checkManagementPermission(principal, resource,
                Map.of("scope", Map.of("tenantId", "T1"))).getFinalEffect());
        }
    }
}
