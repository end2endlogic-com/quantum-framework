package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.security.DomainContext;
import com.e2eq.framework.model.securityrules.PrincipalIdentityAttributes;
import com.e2eq.framework.util.EnvConfigUtils;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Locally resolved identities use stored grants, never signed role provenance. */
class IdentityRoleResolverRolesRealmTest {

    private static IdentityRoleResolver resolver() {
        IdentityRoleResolver resolver = new IdentityRoleResolver();
        resolver.envConfigUtils = mock(EnvConfigUtils.class);
        when(resolver.envConfigUtils.getSystemRealm()).thenReturn("system-com");
        CredentialUserIdPassword credential = new CredentialUserIdPassword();
        credential.setUserId("alice");
        credential.setRoles(new String[0]);
        credential.setDomainContext(new DomainContext(new DataDomain("org", "0", "t", 0, "alice"), "home-realm"));
        resolver.credentialRepo = mock(CredentialRepo.class);
        when(resolver.credentialRepo.findByUserId(eq("alice"), eq("system-com"), eq(true))).thenReturn(Optional.of(credential));
        resolver.userRealmRoleRepo = mock(UserRealmRoleRepo.class);
        when(resolver.userRealmRoleRepo.findActiveAssignmentForRealmWithIgnoreRules(anyString(), anyString(), anyString()))
                .thenReturn(Optional.empty());
        resolver.userProfileRepo = mock(UserProfileRepo.class);
        when(resolver.userProfileRepo.getBySubject(anyString(), anyString())).thenReturn(Optional.empty());
        resolver.userGroupRepo = mock(UserGroupRepo.class);
        resolver.directoryMode = Optional.empty();
        return resolver;
    }

    private static SecurityIdentity identity(String attribute, String realm) {
        return QuarkusSecurityIdentity.builder().setPrincipal(() -> "alice").addRole("token-role")
                .addAttribute(attribute, realm).build();
    }

    @Test
    void authRoleResolutionNeverReadsApplicationLocalProfilesOrGroups() {
        var resolver = resolver();
        resolver.identityStoreRealm = Optional.of("system-com");
        var credential = resolver.credentialRepo.findByUserId("alice", "system-com", true).orElseThrow();
        credential.setSubject("alice-subject");
        resolver.resolveRolesForIdentity("alice", "unmigrated-app", identity(PrincipalIdentityAttributes.ROLES_REALM, "unmigrated-app"));
        org.mockito.Mockito.verify(resolver.userProfileRepo, org.mockito.Mockito.never()).getBySubject(eq("unmigrated-app"), anyString());
        org.mockito.Mockito.verifyNoInteractions(resolver.userGroupRepo);
        org.mockito.Mockito.verify(resolver.userRealmRoleRepo).findActiveAssignmentForRealmWithIgnoreRules("alice", "unmigrated-app", "system-com");
    }

    @Test
    void storedIdentityNeverInheritsSignedRoles() {
        SecurityIdentity identity = identity(PrincipalIdentityAttributes.ROLES_REALM, "tenant-a");
        Set<String> inTenant = resolver().resolveRolesForIdentity("alice", "tenant-a", identity);
        Set<String> atHome = resolver().resolveRolesForIdentity("alice", "home-realm", identity);
        assertFalse(inTenant.contains("token-role"), inTenant.toString());
        assertFalse(atHome.contains("token-role"), atHome.toString());
    }

    @Test
    void unchangedSignInIdentityObservesMembershipRevocationAndRestoration() {
        var resolver = resolver();
        var credential = resolver.credentialRepo.findByUserId("alice", "system-com", true).orElseThrow();
        var identity = QuarkusSecurityIdentity.builder().setPrincipal(() -> "alice").addRole("admin").build();
        var membership = new com.e2eq.framework.model.security.UserRealmRole();
        membership.setRoles(java.util.List.of("admin", "user"));
        when(resolver.userRealmRoleRepo.findActiveAssignmentForRealmWithIgnoreRules("alice", "home-realm", "system-com"))
                .thenReturn(Optional.of(membership));
        assertTrue(java.util.List.of(resolver.resolveEffectiveRoles(identity, credential, "home-realm")).contains("admin"));
        membership.setRoles(java.util.List.of("user"));
        assertFalse(java.util.List.of(resolver.resolveEffectiveRoles(identity, credential, "home-realm")).contains("admin"));
        membership.setRoles(java.util.List.of("admin", "user"));
        assertTrue(java.util.List.of(resolver.resolveEffectiveRoles(identity, credential, "home-realm")).contains("admin"));
    }

    @Test
    void rolesOfUnknownProvenanceCountNowhereWhenACredentialExists() {
        // A "realm" attribute is not provenance, and the home realm is never assumed.
        SecurityIdentity identity = identity("realm", "tenant-a");
        assertFalse(resolver().resolveRolesForIdentity("alice", "tenant-a", identity).contains("token-role"));
        assertFalse(resolver().resolveRolesForIdentity("alice", "home-realm", identity).contains("token-role"));
    }
}
