package com.e2eq.framework.rest.core;

import com.e2eq.framework.model.security.*;
import jakarta.ws.rs.WebApplicationException;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class DedicatedSecurityInputsTest {
    @Test void allGrantModelsRejectSystemRegardlessOfCaller() {
        var membership = new UserRealmRole(); membership.setRoles(List.of("SyStEm"));
        var binding = new UserAppRole(); binding.setRoles(List.of("system"));
        var group = new UserGroup(); group.setRoles(List.of("SYSTEM"));
        var credential = new CredentialUserIdPassword(); credential.setRoles(new String[]{"system"});
        var invite = new AccessInvite(); invite.setGrantedRoles(List.of("system"));
        for (Object model : List.of(membership, binding, group, credential, invite)) {
            refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.validate(model));
        }
    }
    @Test void directAdminGrantsRejectButGroupAdminRemainsAllowed() {
        var membership = new UserRealmRole(); membership.setRoles(List.of("AdMiN"));
        var binding = new UserAppRole(); binding.setRoles(List.of("admin"));
        var credential = new CredentialUserIdPassword(); credential.setRoles(new String[]{"ADMIN"});
        var invite = new AccessInvite(); invite.setGrantedRoles(List.of("admin"));
        for (Object model : List.of(membership, binding, credential, invite)) {
            var error = assertThrows(DedicatedSecurityInputs.Rejected.class, () -> DedicatedSecurityInputs.validate(model));
            assertEquals(400, error.getResponse().getStatus());
            assertTrue(error.getMessage().contains("/security/admin-role"));
            refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.pairs(
                model.getClass(), Pair.of(model instanceof AccessInvite ? "grantedRoles.0" : "roles[0]", "admin")));
        }
        var group = new UserGroup(); group.setRoles(List.of("admin"));
        assertDoesNotThrow(() -> DedicatedSecurityInputs.validate(group));
        assertDoesNotThrow(() -> DedicatedSecurityInputs.pairs(UserGroup.class, Pair.of("roles", "[\"admin\"]")));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.pairs(
            UserGroup.class, Pair.of("roles[0]", "system")));
    }
    @Test void httpExceptionMapperRetainsTheTypedCodeAndEndpointMessage() {
        var error = assertThrows(DedicatedSecurityInputs.Rejected.class, () -> DedicatedSecurityInputs.roles("system"));
        var response = new com.e2eq.framework.rest.exceptions.BadRequestExceptionMapper().toResponse(error);
        assertEquals(400, response.getStatus());
        assertTrue(response.getEntity().toString().contains("PROTECTED_ROLE_DEDICATED_ENDPOINT"));
        assertTrue(response.getEntity().toString().contains("PUT /security/system-role"));
    }
    @Test void bothCredentialSuperuserSpellingsAreValidated() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        for (String field : List.of("superuser", "superUser")) {
            var credential = mapper.readValue("{\"" + field + "\":true}", CredentialUserIdPassword.class);
            refused("CREDENTIAL_ACCESS_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.validate(credential));
        }
    }
    @Test void ordinaryRolesAndEmptyAccessValuesRemainPolicyInputs() {
        DedicatedSecurityInputs.roles(List.of("user", "system-reader", "admin-reader"));
        var credential = new CredentialUserIdPassword();
        credential.setSuperUser(false); credential.setRealmRegEx("");
        credential.setAuthorizedRealms(List.of());
        assertDoesNotThrow(() -> DedicatedSecurityInputs.validate(credential));
    }
    @Test void everyAccessFieldAndNestedPairIsRejected() {
        for (String field : List.of("realmRegEx", "authorizedRealms", "superUser", "superuser",
                "impersonateFilterScript", "impersonateFilterScriptParams", "authorizedImpersonateIds", "area2RealmOverrides")) {
            refused("CREDENTIAL_ACCESS_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.pairs(
                    CredentialUserIdPassword.class, Pair.of(field, "true")));
            refused("CREDENTIAL_ACCESS_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.pairs(
                    CredentialUserIdPassword.class, Pair.of(field + ".0", "x")));
        }
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.pairs(
                UserRealmRole.class, Pair.of("roles.0", "SYSTEM")));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.pairs(
                UserGroup.class, Pair.of("roles", "[\"admin\",\"system\"]")));
    }
    @Test void credentialObjectsAreCheckedWithoutChangingInternalModels() {
        var credential = new CredentialUserIdPassword();
        credential.setRealmRegEx(".*");
        refused("CREDENTIAL_ACCESS_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.validate(credential));
        assertEquals(".*", credential.getRealmRegEx());
        credential.setRealmRegEx(null); credential.setSuperUser(true);
        refused("CREDENTIAL_ACCESS_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.validate(credential));
        // The check is deliberately absent from model setters and repository/bootstrap saves.
        credential.setRoles(new String[]{"system"});
        assertArrayEquals(new String[]{"system"}, credential.getRoles());
    }
    @Test void fullRecordsKeepProtectedRolesButCannotAddOrRemoveThem() {
        for (String role : List.of("admin", "system", "superuser")) {
            var stored = new UserRealmRole(); stored.setRoles(List.of("user", role));
            var proposed = new UserRealmRole(); proposed.setRoles(List.of("user", role));
            assertDoesNotThrow(() -> DedicatedSecurityInputs.validate(proposed, stored));
            proposed.setRoles(List.of("user", role, "viewer"));
            assertDoesNotThrow(() -> DedicatedSecurityInputs.validate(proposed, stored));
            refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.validate(proposed));
            proposed.setRoles(List.of("user"));
            refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.validate(proposed, stored));
            proposed.setRoles(null);
            refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.validate(proposed, stored));
        }
    }
    @Test void groupAdminChangesAreAllowedAndStoredSystemMustBePreserved() {
        var stored = new UserGroup(); stored.setRoles(List.of("system"));
        var proposed = new UserGroup(); proposed.setRoles(List.of("system", "admin"));
        assertDoesNotThrow(() -> DedicatedSecurityInputs.validate(proposed, stored));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.validate(proposed));
        proposed.setRoles(List.of("admin"));
        assertDoesNotThrow(() -> DedicatedSecurityInputs.validate(proposed));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.validate(proposed, stored));
    }
    @Test void pairsCompareFullAndIndexedRolesWithoutMutatingStoredRow() {
        var stored = new UserRealmRole(); stored.setRoles(List.of("user", "admin"));
        assertDoesNotThrow(() -> DedicatedSecurityInputs.pairs(UserRealmRole.class, stored,
                Pair.of("roles", "[\"user\",\"admin\",\"viewer\"]")));
        assertDoesNotThrow(() -> DedicatedSecurityInputs.pairs(UserRealmRole.class, stored, Pair.of("roles.0", "viewer")));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.pairs(UserRealmRole.class, stored,
                Pair.of("roles[1]", "viewer")));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.pairs(UserRealmRole.class, stored,
                Pair.of("roles", List.of("user"))));
        assertEquals(List.of("user", "admin"), stored.getRoles());
    }
    @Test void storedLookupUsesIdBeforeRefNameAndPreservesRealm() {
        var stored = new UserRealmRole(); stored.setRoles(List.of("admin"));
        stored.setUserId("u1"); stored.setRealmRefName("realm"); stored.setId(new org.bson.types.ObjectId());
        var repo = org.mockito.Mockito.mock(com.e2eq.framework.model.persistent.morphia.UserRealmRoleRepo.class);
        var proposed = new UserRealmRole(); proposed.setRefName("member"); proposed.setRoles(List.of("admin", "viewer"));
        proposed.setUserId("u1"); proposed.setRealmRefName("realm");
        org.mockito.Mockito.when(repo.findByRefName("member", "realm")).thenReturn(java.util.Optional.of(stored));
        assertDoesNotThrow(() -> DedicatedSecurityInputs.validate(repo, "realm", proposed));
        org.mockito.Mockito.verify(repo).findByRefName("member", "realm");
        assertEquals(stored.getId(), proposed.getId(), "the write updates the matched row instead of inserting");
        org.mockito.Mockito.clearInvocations(repo);
        proposed.setId(new org.bson.types.ObjectId());
        org.mockito.Mockito.when(repo.findById(proposed.getId(), "realm")).thenReturn(java.util.Optional.of(stored));
        assertDoesNotThrow(() -> DedicatedSecurityInputs.validate(repo, "realm", proposed));
        org.mockito.Mockito.verify(repo).findById(proposed.getId(), "realm");
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.never()).findByRefName("member", "realm");
    }
    @Test void copiedRefNameForAnotherUserCannotMintASecondAdminGrant() {
        var stored = new UserRealmRole(); stored.setRoles(List.of("admin"));
        stored.setUserId("admin-user"); stored.setRealmRefName("realm"); stored.setId(new org.bson.types.ObjectId());
        var repo = org.mockito.Mockito.mock(com.e2eq.framework.model.persistent.morphia.UserRealmRoleRepo.class);
        org.mockito.Mockito.when(repo.findByRefName("member", "realm")).thenReturn(java.util.Optional.of(stored));
        var proposed = new UserRealmRole(); proposed.setRefName("member"); proposed.setRoles(List.of("admin"));
        proposed.setUserId("other-user"); proposed.setRealmRefName("realm");
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.validate(repo, "realm", proposed));
        assertNull(proposed.getId());
    }
    @Test void anIdLessInviteIsAlwaysNew() {
        var repo = org.mockito.Mockito.mock(com.e2eq.framework.model.persistent.morphia.BaseMorphiaRepo.class);
        var invite = new AccessInvite(); invite.setRefName("invite"); invite.setGrantedRoles(List.of("admin"));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.validate(repo, "realm", invite));
        org.mockito.Mockito.verifyNoInteractions(repo);
    }
    @Test void tenantScopeChangesAreComparedToStoredCanonicalTenant() {
        var stored = new UserRealmRole();
        stored.setDataDomain(new com.e2eq.framework.model.persistent.base.DataDomain("org", "account", "A", 0, "u"));
        stored.setAuthorizedTenantIds(List.of("A"));
        var caller = new com.e2eq.framework.model.securityrules.PrincipalContext.Builder().withUserId("u").withDefaultRealm("realm").withScope("AUTHENTICATED")
                .withRoles(new String[]{"admin"}).withDataDomain(stored.getDataDomain()).build();
        try (var scope = com.e2eq.framework.model.securityrules.SecurityCallScope.open(caller, new com.e2eq.framework.model.securityrules.ResourceContext.Builder().withArea("SECURITY").withFunctionalDomain("USER_REALM_ROLE").withAction("UPDATE").build())) {
            DedicatedSecurityInputs.tenantScope(stored, List.of("A"), null);
            refused("TENANT_SCOPE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.tenantScope(stored, List.of("A", "B"), null));
            refused("TENANT_SCOPE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.tenantScope(stored, List.of("*"), null));
            refused("TENANT_SCOPE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.tenantScope(stored, List.of("A"), ".*"));
            refused("TENANT_SCOPE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.pairs(UserRealmRole.class, stored,
                    Pair.of("authorizedTenantIds[1]", "B")));
            stored.setAuthorizedTenantIds(List.of("A", "B")); stored.setAuthorizedTenantRegEx("*");
            DedicatedSecurityInputs.tenantScope(stored, List.of("B", "A"), "*");
            stored.setDataDomain(new com.e2eq.framework.model.persistent.base.DataDomain("org", "account", "B", 0, "u"));
            DedicatedSecurityInputs.tenantScope(stored, List.of("A", "B"), "*");
            refused("TENANT_SCOPE_DEDICATED_ENDPOINT", () -> DedicatedSecurityInputs.tenantScope(stored, List.of("A"), null));
        }
    }

    static void refused(String code, org.junit.jupiter.api.function.Executable call) {
        var error = assertThrows(WebApplicationException.class, call);
        assertEquals(400, error.getResponse().getStatus());
        assertTrue(error.getResponse().getEntity().toString().contains(code));
    }
}
