package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.morphia.changesets.AddSystemUserCredential;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.SecurityContext;
import com.e2eq.framework.util.SecurityUtils;
import org.junit.jupiter.api.Test;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    @Test
    void appliesMigrationApplicationIdWithoutMutatingSystemPrincipal() {
        var hook = new IdentityStoreStartupHook();
        hook.systemCredential = mock(AddSystemUserCredential.class);
        hook.securityUtils = mock(SecurityUtils.class);
        PrincipalContext system = new PrincipalContext.Builder()
                .withDataDomain(com.e2eq.framework.model.persistent.base.DataDomain.builder().tenantId("system").orgRefName("system").accountNum("000").ownerId("system").build())
                .withScope("SYSTEM").withUserId("system").withDefaultRealm("quantum-auth").withRoles(new String[]{"system"}).build();
        when(hook.securityUtils.getSystemPrincipalContext()).thenReturn(system);
        when(hook.securityUtils.getSystemSecurityResourceContext()).thenReturn(new ResourceContext.Builder()
                .withRealm("quantum-auth").withArea("SECURITY").withFunctionalDomain("CREDENTIAL_USERID_PASSWORD").withAction("UPDATE").build());
        hook.identityStoreRealm = Optional.of("quantum-auth");
        hook.migrationApplicationId = Optional.of("quantum-auth");

        AtomicReference<String> seenPrincipalApp = new AtomicReference<>();
        AtomicReference<String> seenResourceApp = new AtomicReference<>();
        doAnswer(inv -> {
            seenPrincipalApp.set(SecurityContext.getPrincipalContext().map(PrincipalContext::getApplicationId).orElse(null));
            seenResourceApp.set(SecurityContext.getResourceContext().map(ResourceContext::getApplicationId).orElse(null));
            return null;
        }).when(hook.systemCredential).repairSystemAccountType();

        hook.afterMigration(true);

        assertEquals("quantum-auth", seenPrincipalApp.get());
        assertEquals("quantum-auth", seenResourceApp.get());
        assertNull(system.getApplicationId());
    }
}
