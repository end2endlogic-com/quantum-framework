package com.e2eq.framework.model.persistent.morphia.changesets;

import com.e2eq.framework.model.auth.AuthProviderFactory;
import com.e2eq.framework.model.auth.UserManagement;
import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.security.*;
import com.e2eq.framework.util.EncryptionUtils;
import dev.morphia.transactions.MorphiaSession;
import io.smallrye.mutiny.subscription.MultiEmitter;
import org.junit.jupiter.api.Test;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AddSystemUserCredentialTest {
    @Test
    void createsSystemAndRepairsOldUserOnce() throws Exception {
        for (boolean existing : new boolean[]{false, true}) {
            AddSystemUserCredential seed = new AddSystemUserCredential();
            seed.systemUserId = "system@test"; seed.systemRealm = "identity-store";
            seed.systemTenantId = "system.test"; seed.systemOrgRefName = "system.test";
            seed.systemAccountNumber = "000"; seed.defaultSystemPassword = "fixture-password-123";
            seed.authProviderFactory = mock(AuthProviderFactory.class);
            seed.credentialRepo = mock(CredentialRepo.class);
            UserManagement manager = mock(UserManagement.class);
            when(seed.authProviderFactory.supportsUserManagement()).thenReturn(true);
            when(seed.authProviderFactory.getUserManager()).thenReturn(manager);
            when(manager.userIdExists(seed.systemUserId)).thenReturn(existing);
            CredentialUserIdPassword credential = new CredentialUserIdPassword();
            credential.setUserId(seed.systemUserId); credential.setAccountType(AccountType.USER);
            credential.setPasswordHash(EncryptionUtils.hashPassword(seed.defaultSystemPassword));
            credential.setRealmRegEx("*");
            when(seed.credentialRepo.findByUserId(seed.systemUserId, seed.systemRealm, true))
                    .thenReturn(Optional.of(credential));
            MorphiaSession session = mock(MorphiaSession.class, RETURNS_DEEP_STUBS);
            when(session.getDatabase().getName()).thenReturn(seed.systemRealm);
            seed.execute(session, null, mock(MultiEmitter.class));
            assertEquals(AccountType.SYSTEM, credential.getAccountType());
            assertEquals("*", credential.getRealmRegEx());
            if (!existing) verify(manager).createUser(eq(seed.systemUserId), eq(seed.defaultSystemPassword), eq(false),
                    eq(java.util.Set.of("system", "admin", "user")), any(DomainContext.class));
            verify(seed.credentialRepo).save(seed.systemRealm, credential);
            when(manager.userIdExists(seed.systemUserId)).thenReturn(true);
            clearInvocations(seed.credentialRepo);
            seed.execute(session, null, mock(MultiEmitter.class));
            verify(seed.credentialRepo, never()).save(anyString(), any(CredentialUserIdPassword.class));
        }
    }
}
