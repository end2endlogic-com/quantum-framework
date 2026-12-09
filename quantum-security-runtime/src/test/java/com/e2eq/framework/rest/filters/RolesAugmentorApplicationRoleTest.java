package com.e2eq.framework.rest.filters;

import com.e2eq.framework.security.principal.PrincipalContextRequest;
import com.e2eq.framework.security.principal.PrincipalFixture;
import com.e2eq.framework.security.principal.RemotePrincipalRequest;
import com.e2eq.framework.security.principal.RemotePrincipalSettings;
import com.e2eq.framework.security.principal.RemotePrincipalSource;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import jakarta.ws.rs.core.HttpHeaders;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An application's own role reaches the coarse {@code @RolesAllowed} gate. {@link RolesAugmentor}
 * asks Auth with tenant selection optional; the source here answers exactly as Auth's
 * {@code POST /v1/auth/principal-context/resolve} does, through the shared
 * {@code PrincipalContextResolver} over a fixture directory.
 *
 * <p>World: a dedicated realm {@code acme-D2} (tenant {@code acme-two}); ben is an active member
 * whose realm assignment holds no role, and whose binding for {@code doc-audit} grants
 * {@code workspace-admin} in that tenant.
 */
class RolesAugmentorApplicationRoleTest {

    private static final String APP = "doc-audit";
    private static final String BEN = "ben@acme";
    private static final String SUBJECT = "sub-ben";

    private final PrincipalFixture world = new PrincipalFixture();

    @BeforeEach
    void benIsAWorkspaceAdministratorThroughHisBinding() {
        world.declare(APP, "workspace-admin", "operator");
        world.install(APP, "acme-D2", "acme-two");
        world.credential(BEN, SUBJECT, "acme-D2", "acme-two");
        world.assign(BEN, "acme-D2", new ArrayList<>());
        world.bind(BEN, APP, "acme-D2", List.of("acme-two"), null, "workspace-admin");
    }

    @Test
    void theBindingRoleReachesTheSecurityIdentity() {
        SecurityIdentity augmented = augment(Map.of());

        assertTrue(augmented.hasRole("workspace-admin"), augmented.getRoles().toString());
        assertTrue(augmented.hasRole("user"));
        assertFalse(augmented.hasRole("token-admin"), "the token's groups never count");
    }

    @Test
    void theCoarseGateSeesTheSameRolesAsTheRequestsOwnResolve() {
        SecurityIdentity augmented = augment(Map.of());

        String[] required = world.resolver().resolve(PrincipalContextRequest.identity(SUBJECT, null)
                .applicationId(APP).build()).context().getRoles();
        Set<String> expected = new java.util.HashSet<>(List.of(required));
        expected.add("user");
        assertEquals(expected, augmented.getRoles());
    }

    @Test
    void aSuspendedBindingAdmitsNothing() {
        world.bindings.get(0).setStatus(com.e2eq.framework.model.security.UserAppRole.STATUS_SUSPENDED);

        SecurityIdentity augmented = augment(Map.of());

        assertTrue(augmented.getRoles().isEmpty(), augmented.getRoles().toString());
    }

    // --- harness ---------------------------------------------------------------------------

    /** Auth's resolve endpoint: identity mode, the token's subject, the request's selections. */
    private RemotePrincipalSource auth() {
        return (RemotePrincipalRequest request) -> {
            try {
                return world.resolver().resolve(PrincipalContextRequest.identity(request.subject(), null)
                        .applicationId(request.applicationId())
                        .realm(request.realm())
                        .tenantId(request.tenantId())
                        .tenantSelectionOptional(request.tenantSelectionOptional())
                        .build()).context();
            } catch (com.e2eq.framework.security.principal.PrincipalResolutionException refused) {
                throw new com.e2eq.framework.security.principal.RemotePrincipalResolutionException(
                        403, refused.error().name(), "refused", refused.getMessage());
            }
        };
    }

    private SecurityIdentity augment(Map<String, String> headers) {
        RolesAugmentor augmentor = new RolesAugmentor();
        RemotePrincipalSource source = auth();
        augmentor.remotePrincipalSettings = new RemotePrincipalSettings() {
            @Override public boolean remote() { return true; }
            @Override public String applicationId() { return APP; }
            @Override public RemotePrincipalSource source() { return source; }
        };
        augmentor.httpHeaders = (HttpHeaders) Proxy.newProxyInstance(
                HttpHeaders.class.getClassLoader(), new Class<?>[]{HttpHeaders.class},
                (proxy, method, args) -> "getHeaderString".equals(method.getName())
                        ? headers.get(String.valueOf(args[0])) : null);
        return augmentor.augment(identity(), null).await().indefinitely();
    }

    private static SecurityIdentity identity() {
        JsonWebToken token = (JsonWebToken) Proxy.newProxyInstance(
                JsonWebToken.class.getClassLoader(), new Class<?>[]{JsonWebToken.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getClaim" -> Map.of("iss", "https://auth.example.test", "sub", SUBJECT)
                            .get(String.valueOf(args[0]));
                    case "getName" -> SUBJECT;
                    case "getRawToken" -> "raw-token";
                    case "getGroups" -> Set.of("token-admin");
                    default -> null;
                });
        return QuarkusSecurityIdentity.builder().setPrincipal(token).addRoles(Set.of("token-admin")).build();
    }
}
