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
        service.userRealmRoleRepo = mock(UserRealmRoleRepo.class);
        service.securityUtils = mock(SecurityUtils.class);
        EnvConfigUtils env = mock(EnvConfigUtils.class);
        when(service.securityUtils.getEnvConfigUtils()).thenReturn(env);
        when(env.getSystemUserId()).thenReturn("system");
        PrincipalContext caller = new PrincipalContext.Builder().withUserId("member")
            .withScope("AUTHENTICATED").withDefaultRealm("realm-a").withRoles(new String[]{"user"})
            .withDataDomain(new DataDomain("org", "account", "tenant-a", 0, "member")).build();
        SecurityCheckResponse denied = mock(SecurityCheckResponse.class);
        when(denied.getFinalEffect()).thenReturn(RuleEffect.DENY);
        when(service.ruleContext.checkRules(eq(caller), any(ResourceContext.class))).thenReturn(denied);
        try (var scope = SecurityCallScope.open(caller, new ResourceContext.Builder().withRealm("realm-a").withArea("SECURITY").withFunctionalDomain("USER_REALM_ROLE").withAction("LIST").build())) {
            assertThrows(ForbiddenException.class, () -> service.listTenantMembers("realm-a", "tenant-a"));
        }
        verifyNoInteractions(service.userRealmRoleRepo);
    }
}
