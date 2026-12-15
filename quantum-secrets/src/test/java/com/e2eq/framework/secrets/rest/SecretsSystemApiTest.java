package com.e2eq.framework.secrets.rest;

import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import io.quarkus.security.runtime.interceptor.check.RolesAllowedCheck;
import jakarta.annotation.security.RolesAllowed;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SecretsSystemApiTest {
    @Test void migrationAndKeyOperationsAreSystemOnly() {
        var roles = SecretsMigrationResource.class.getAnnotation(RolesAllowed.class);
        assertArrayEquals(new String[]{"system"}, roles.value());
        var check = RolesAllowedCheck.of(roles.value());
        for (var method : SecretsMigrationResource.class.getDeclaredMethods()) {
            if (!method.isAnnotationPresent(jakarta.ws.rs.POST.class)) continue;
            for (String role : new String[]{"system", "admin", "superuser"}) {
                var identity = QuarkusSecurityIdentity.builder().setPrincipal(() -> role).addRole(role).build();
                if (role.equals("system")) assertDoesNotThrow(() -> check.apply(identity, method, new Object[method.getParameterCount()]));
                else assertThrows(io.quarkus.security.ForbiddenException.class,
                        () -> check.apply(identity, method, new Object[method.getParameterCount()]));
            }
        }
    }
}
