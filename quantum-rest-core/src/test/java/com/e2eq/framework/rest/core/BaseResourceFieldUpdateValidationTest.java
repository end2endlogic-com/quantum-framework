package com.e2eq.framework.rest.core;

import com.e2eq.framework.model.persistent.morphia.UserRealmRoleRepo;
import com.e2eq.framework.model.security.UserRealmRole;
import com.e2eq.framework.rest.models.RestError;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BaseResourceFieldUpdateValidationTest {
    @Test
    void membershipFieldValidationReturns400WithItsDiagnostic() throws Exception {
        var repo = mock(UserRealmRoleRepo.class);
        when(repo.getPersistentClass()).thenReturn(UserRealmRole.class);
        Pair<String, Object> pair = Pair.of("defaultApplication", "app"); // an unprotected field: tenant scope is refused earlier (DedicatedSecurityInputs)
        String diagnostic = "MEMBERSHIP_TENANT_FULL_UPDATE_REQUIRED: read and save the full membership to change its tenant grant";
        when(repo.update("row", pair)).thenThrow(new IllegalArgumentException(diagnostic));
        var resource = new BaseResource<UserRealmRole, UserRealmRoleRepo>(repo) {};
        try (var response = resource.update(null, "row", pair)) {
            assertEquals(400, response.getStatus());
            assertEquals(diagnostic, ((RestError) response.getEntity()).getStatusMessage());
        }
    }
    @Test
    void typedAccessRefusalsKeepTheirStatusMapper() throws Exception {
        var repo = mock(UserRealmRoleRepo.class);
        when(repo.getPersistentClass()).thenReturn(UserRealmRole.class);
        Pair<String, Object> pair = Pair.of("defaultApplication", "app"); // an unprotected field: tenant scope is refused earlier (DedicatedSecurityInputs)
        var refusal = new com.e2eq.framework.model.security.ApplicationAccessException(
                com.e2eq.framework.model.security.ApplicationAccessException.Code.ROLE_NOT_GRANTABLE, "denied");
        when(repo.update("row", pair)).thenThrow(refusal);
        var resource = new BaseResource<UserRealmRole, UserRealmRoleRepo>(repo) {};
        assertSame(refusal, assertThrows(com.e2eq.framework.model.security.ApplicationAccessException.class,
                () -> resource.update(null, "row", pair)));
    }
}
