package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.rest.core.BaseResource;
import com.e2eq.framework.rest.resources.BootstrapPackAdminResource;
import com.e2eq.framework.rest.resources.MigrationResource;
import com.e2eq.framework.rest.resources.SeedAdminResource;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import io.quarkus.security.runtime.interceptor.check.RolesAllowedCheck;
import jakarta.annotation.security.RolesAllowed;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

/** Executes Quarkus's actual coarse role check without invoking destructive endpoint bodies. */
class SystemApiRoleCheckTest {
    @TestFactory Stream<DynamicTest> platformMethodsAcceptSystemAndRefuseRealmRoles() {
        return List.of(BaseResource.class, RealmResource.class, ApplicationResource.class,
                CredentialsResource.class, CredentialAccessResource.class, OrganizationResource.class, TenantProvisioningResource.class,
                TenantProvisioningWorkflowResource.class, BootstrapPackAdminResource.class,
                SeedAdminResource.class, MigrationResource.class).stream().flatMap(type ->
            Arrays.stream(type.getMethods()).filter(method -> {
                if (Arrays.stream(method.getAnnotations()).noneMatch(annotation ->
                        List.of("GET", "POST", "PUT", "DELETE", "PATCH").contains(annotation.annotationType().getSimpleName()))
                        && method.getAnnotation(RolesAllowed.class) == null) return false;
                RolesAllowed roles = method.getAnnotation(RolesAllowed.class);
                if (roles == null) roles = type.getAnnotation(RolesAllowed.class);
                return roles != null && Arrays.equals(new String[]{"system"}, roles.value());
            }).map(method -> DynamicTest.dynamicTest(type.getSimpleName()+"."+method.getName(), () -> {
                RolesAllowed roles = method.getAnnotation(RolesAllowed.class);
                if (roles == null) roles = type.getAnnotation(RolesAllowed.class);
                var check = RolesAllowedCheck.of(roles.value());
                var system = QuarkusSecurityIdentity.builder().setPrincipal(() -> "operator").addRole("system").build();
                assertDoesNotThrow(() -> check.apply(system, method, new Object[method.getParameterCount()]));
                for (String role : List.of("admin", "superuser")) {
                    var identity = QuarkusSecurityIdentity.builder().setPrincipal(() -> role).addRole(role).addRole("user").build();
                    assertThrows(io.quarkus.security.ForbiddenException.class,
                            () -> check.apply(identity, method, new Object[method.getParameterCount()]));
                }
            })));
    }
}
