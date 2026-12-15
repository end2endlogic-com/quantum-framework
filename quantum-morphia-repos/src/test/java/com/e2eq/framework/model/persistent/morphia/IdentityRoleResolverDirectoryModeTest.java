package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.security.UserRealmRole;
import com.e2eq.framework.util.EnvConfigUtils;
import io.quarkus.security.identity.SecurityIdentity;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With a remote directory the local UserRealmRole copy is not read for roles. */
class IdentityRoleResolverDirectoryModeTest {

    private static boolean authoritative(Optional<String> mode) {
        IdentityRoleResolver resolver = new IdentityRoleResolver();
        resolver.directoryMode = mode;
        return resolver.localRealmAssignmentsAuthoritative();
    }

    @Test
    void localAssignmentsCountWhenTheDirectoryIsLocalOrUnset() {
        assertTrue(authoritative(Optional.empty()));
        assertTrue(authoritative(Optional.of("local")));
    }

    @Test
    void localAssignmentsAreIgnoredWhenTheDirectoryIsRemote() {
        assertFalse(authoritative(Optional.of("remote")));
        assertFalse(authoritative(Optional.of(" Remote ")));
    }

    @Test
    void splitModeKeepsTokenRolesInTheirSignedRealm() {
        IdentityRoleResolver resolver = resolver("remote");
        assertEquals(Set.of("user", "admin", "reader"), Set.of(resolver.resolveEffectiveRoles(
                tokenIdentity(), credential(), "realm-r", "realm-r", "test-app")));
        verifyNoInteractions(resolver.userRealmRoleRepo);
    }

    @Test
    void splitModeDoesNotCarryTokenRolesToAnotherRealm() {
        IdentityRoleResolver resolver = resolver("remote");
        assertEquals(Set.of("reader"), Set.of(resolver.resolveEffectiveRoles(
                tokenIdentity(), credential(), "realm-r", "realm-r2", "test-app")));
        verifyNoInteractions(resolver.userRealmRoleRepo);
    }

    @Test
    void localModeUsesStoredGrantsInsteadOfTokenAdmin() {
        IdentityRoleResolver resolver = resolver("local");
        UserRealmRole assignment = new UserRealmRole();
        assignment.setRoles(List.of("editor"));
        when(resolver.userRealmRoleRepo.findActiveAssignmentForRealmWithIgnoreRules(
                "alice", "realm-r", "system-realm")).thenReturn(Optional.of(assignment));
        assertEquals(Set.of("reader", "editor"), Set.of(resolver.resolveEffectiveRoles(
                tokenIdentity(), credential(), "realm-r", "realm-r", "test-app")));
        verify(resolver.userRealmRoleRepo).findActiveAssignmentForRealmWithIgnoreRules(
                "alice", "realm-r", "system-realm");
    }

    @Test
    void withoutALocalCredentialTokenRolesStillStand() {
        for (String mode : List.of("local", "remote")) {
            IdentityRoleResolver resolver = resolver(mode);
            assertEquals(Set.of("user", "admin"), Set.of(resolver.resolveEffectiveRoles(
                    tokenIdentity(), null, "realm-r", "realm-r", "test-app")));
            verifyNoInteractions(resolver.userRealmRoleRepo, resolver.userProfileRepo);
        }
    }

    private static SecurityIdentity tokenIdentity() {
        SecurityIdentity identity = mock(SecurityIdentity.class);
        when(identity.getRoles()).thenReturn(Set.of("user", "admin"));
        return identity;
    }

    private static CredentialUserIdPassword credential() {
        CredentialUserIdPassword credential = new CredentialUserIdPassword();
        credential.setUserId("alice");
        credential.setSubject("alice-subject");
        credential.setRoles(new String[]{"reader"});
        return credential;
    }

    private static IdentityRoleResolver resolver(String mode) {
        IdentityRoleResolver resolver = new IdentityRoleResolver();
        resolver.directoryMode = Optional.of(mode);
        resolver.envConfigUtils = mock(EnvConfigUtils.class);
        when(resolver.envConfigUtils.getSystemRealm()).thenReturn("system-realm");
        resolver.userRealmRoleRepo = mock(UserRealmRoleRepo.class);
        resolver.userProfileRepo = mock(UserProfileRepo.class);
        return resolver;
    }

}
