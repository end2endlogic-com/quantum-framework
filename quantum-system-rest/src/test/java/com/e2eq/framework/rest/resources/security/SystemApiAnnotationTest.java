package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.rest.core.BaseResource;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Method;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;

/** Coarse platform boundary; row-policy behavior is covered by the access/lifecycle suites. */
class SystemApiAnnotationTest {
    private static void systemOnly(Method method) {
        RolesAllowed roles = method.getAnnotation(RolesAllowed.class);
        if (roles == null) roles = method.getDeclaringClass().getAnnotation(RolesAllowed.class);
        assertNotNull(roles, method.toString());
        assertArrayEquals(new String[]{"system"}, roles.value(), method.toString());
        assertTrue(Arrays.asList(roles.value()).contains("system"));
        assertFalse(Arrays.asList(roles.value()).contains("admin"));
        assertFalse(Arrays.asList(roles.value()).contains("superuser"));
    }

    @Test void platformProvisioningAndCredentialClassificationRequireSystem() throws Exception {
        for (Method method : TenantProvisioningResource.class.getDeclaredMethods()) {
            if (method.isAnnotationPresent(jakarta.ws.rs.GET.class)
                    || method.isAnnotationPresent(jakarta.ws.rs.POST.class)
                    || method.isAnnotationPresent(jakarta.ws.rs.DELETE.class)) systemOnly(method);
        }
        for (Method method : TenantProvisioningWorkflowResource.class.getDeclaredMethods()) {
            if (method.getName().equals("getCurrent") || method.getName().equals("saveCurrent")) systemOnly(method);
        }
        systemOnly(RealmResource.class.getMethod("accessible", String.class, String.class));
        systemOnly(CredentialsResource.class.getMethod("setAccountType", String.class,
                com.e2eq.framework.model.security.AccountType.class));
        systemOnly(BaseResource.class.getMethod("ensureIndexes", String.class, String.class));
    }

    @Test void everyCatalogDeleteAliasRequiresSystem() throws Exception {
        for (Class<?> type : new Class<?>[]{RealmResource.class, ApplicationResource.class}) {
            for (String method : new String[]{"delete", "deleteByPathId", "deleteByRefName", "deleteByPathRefName"}) {
                systemOnly(type.getMethod(method, HttpHeaders.class, String.class));
            }
        }
    }

    @Test void realmAdministrationRetainsPolicyAuthority() {
        for (Class<?> type : new Class<?>[]{BaseResource.class, RealmResource.class, ApplicationResource.class,
                RealmTenantMembershipResource.class, UserRealmRoleResource.class, UserGroupResource.class,
                PolicyResource.class, CredentialsResource.class}) {
            assertNull(type.getDeclaredAnnotation(RolesAllowed.class), type.getName());
        }
        for (Method method : UserRealmRoleResource.class.getDeclaredMethods()) {
            assertNull(method.getAnnotation(RolesAllowed.class), "Selected-realm membership: " + method);
        }
    }
}
