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
        DedicatedSecurityInputs.roles(List.of("superuser", "user", "system-reader", "admin-reader"));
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
    static void refused(String code, org.junit.jupiter.api.function.Executable call) {
        var error = assertThrows(WebApplicationException.class, call);
        assertEquals(400, error.getResponse().getStatus());
        assertTrue(error.getResponse().getEntity().toString().contains(code));
    }
}
