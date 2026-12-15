package com.e2eq.framework.rest.resources.security;

import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The impersonation switch's paths say what they do: enable enables, disable disables. */
class SecurityResourceImpersonationPathTest {

    private static String path(String method) {
        Method found = Arrays.stream(SecurityResource.class.getDeclaredMethods())
                .filter(m -> m.getName().equals(method))
                .findFirst()
                .orElseThrow(() -> new AssertionError("SecurityResource has no method " + method));
        assertNotNull(found.getAnnotation(PUT.class), method + " is a PUT");
        return found.getAnnotation(Path.class).value();
    }

    @Test
    void enablingImpersonationIsTheEnablePath() {
        assertEquals("/enableImpersonation", path("enableImpersonation"));
    }

    @Test
    void disablingImpersonationIsTheDisablePath() {
        assertEquals("/disableImpersonation/withSubject/{subject}", path("disableImpersonation"));
    }

    @Test
    void noMethodEnablesImpersonationOnADisablePath() {
        for (Method m : SecurityResource.class.getDeclaredMethods()) {
            Path p = m.getAnnotation(Path.class);
            if (p != null && p.value().startsWith("/disableImpersonation")) {
                assertTrue(m.getName().startsWith("disable"), m.getName() + " is mapped to " + p.value());
            }
        }
    }

    @Test
    void arbitrarySubjectAuthoritySettersRequireSystem() {
        for (String name : java.util.List.of("enableRealmOverride", "disableRealmOverride",
                "enableApplicationOverride", "disableApplicationOverride", "enableImpersonation", "disableImpersonation")) {
            Method method = Arrays.stream(SecurityResource.class.getDeclaredMethods())
                    .filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
            org.junit.jupiter.api.Assertions.assertArrayEquals(new String[]{"system"},
                    method.getAnnotation(jakarta.annotation.security.RolesAllowed.class).value(), name);
        }
    }
}
