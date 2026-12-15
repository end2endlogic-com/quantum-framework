package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.morphia.changesets.AddSystemUserCredential;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.util.SecurityUtils;
import org.junit.jupiter.api.Test;
import java.util.Optional;
import static org.mockito.Mockito.*;

class IdentityStoreStartupHookTest {
    @Test
    void repairsOnlyTheLocalIdentityOwnerOnEveryStartup() {
        var hook = new IdentityStoreStartupHook();
        hook.systemCredential = mock(AddSystemUserCredential.class);
        hook.securityUtils = mock(SecurityUtils.class);
        when(hook.securityUtils.getSystemPrincipalContext()).thenReturn(new PrincipalContext.Builder()
                .withDataDomain(com.e2eq.framework.model.persistent.base.DataDomain.builder().tenantId("system").orgRefName("system").accountNum("000").ownerId("system").build())
                .withScope("SYSTEM").withUserId("system").withDefaultRealm("identity-store").withRoles(new String[]{"system"}).build());
        when(hook.securityUtils.getSystemSecurityResourceContext()).thenReturn(new ResourceContext.Builder()
                .withRealm("identity-store").withArea("SECURITY").withFunctionalDomain("CREDENTIAL_USERID_PASSWORD").withAction("UPDATE").build());
        hook.afterMigration(true);
        hook.identityStoreRealm = Optional.of("identity-store");
        hook.afterMigration(false);
        verifyNoInteractions(hook.systemCredential);
        hook.afterMigration(true);
        hook.afterMigration(true);
        verify(hook.systemCredential, times(2)).repairSystemAccountType();
    }
}
