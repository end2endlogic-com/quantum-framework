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
    private final List<RemotePrincipalRequest> asked = new ArrayList<>();
    private boolean unavailableWhenSelecting;
    private String subject = SUBJECT;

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

    @Test
    void theTenantOptionalAnswerSecurityFilterUsesForPlatformOperationsIsUnchanged() {
        augment(Map.of());

        assertEquals(2, asked.size(), asked.toString());
        RemotePrincipalRequest optional = asked.get(0);
        RemotePrincipalRequest selecting = asked.get(1);
        assertTrue(optional.tenantSelectionOptional());
        assertFalse(selecting.tenantSelectionOptional(), "the question SecurityFilter asks for a tenant resource");
        assertFalse(optional.cacheKey().equals(selecting.cacheKey()), "two answers, never one shared");
        // The platform-exempt answer keeps realm roles only: no binding role is paired with its base domain.
        String[] exempt = auth().resolve(optional).getRoles();
        assertFalse(List.of(exempt).contains("workspace-admin"), List.of(exempt).toString());
    }

    @Test
    void aNamedTenantIsAskedOnceAndCarriesThatTenantsRoles() {
        SecurityIdentity augmented = augment(Map.of("X-Tenant-Id", "acme-two"));

        assertEquals(1, asked.size(), asked.toString());
        assertTrue(augmented.hasRole("workspace-admin"), augmented.getRoles().toString());
    }

    @Test
    void anOutsiderGainsOnlyItsOwnBindingRoleFromTheSelectedTenant() {
        // alice is an outsider in tenant-b, the binding's default: her own binding role is added to
        // the gate, a group's binding role and the reserved external role are not.
        subject = "sub-alice";
        world.declare(PrincipalFixture.APP, "planner-user", "planner-admin");
        world.install(PrincipalFixture.APP, "pooled", "tenant-b");
        world.bind("alice@acme", PrincipalFixture.APP, "pooled", List.of("tenant-b"), "tenant-b", "planner-user");
        world.groupsOfUser.put("alice@acme", List.of("planners"));
        world.bindGroup("planners", PrincipalFixture.APP, "pooled", "tenant-b", "planner-admin");
        world.assignments.get("alice@acme|pooled").setExternalTenantIds(List.of("tenant-b"));

        SecurityIdentity augmented = augment(Map.of("X-Realm", "pooled"), PrincipalFixture.APP);

        assertTrue(augmented.hasRole("planner-user"), augmented.getRoles().toString());
        assertFalse(augmented.hasRole("planner-admin"), augmented.getRoles().toString());
    }

    @Test
    void aReservedRoleOfTheSelectedTenantNeverReachesTheGate() {
        // F1: a platform-exempt operation's principal carries the tenant-optional roles; the gate may
        // add an application's own roles, never admin, system, user, external or administration roles.
        var optional = new com.e2eq.framework.model.securityrules.PrincipalContext.Builder()
                .withUserId("u").withDefaultRealm("r").withRoles(new String[]{"pool-user"}).build();
        var selected = new com.e2eq.framework.model.securityrules.PrincipalContext.Builder()
                .withUserId("u").withDefaultRealm("r").withRoles(new String[]{
                        "pool-user", "admin", "Admin", "system", "external", "TenantAdmin", "platformAdmin",
                        "anonymous", "workspace-admin"}).build();

        String[] roles = RolesAugmentor.coarseRoles(optional, null, () -> selected);

        assertEquals(List.of("pool-user", "workspace-admin"), List.of(roles));
    }

    @Test
    void aSelectingAnswerForAnotherIdentityOrRealmAddsNothing() {
        var optional = new com.e2eq.framework.model.securityrules.PrincipalContext.Builder()
                .withUserId("u").withDefaultRealm("r").withRoles(new String[]{"pool-user"}).build();
        var otherRealm = new com.e2eq.framework.model.securityrules.PrincipalContext.Builder()
                .withUserId("u").withDefaultRealm("other").withRoles(new String[]{"workspace-admin"}).build();

        assertEquals(List.of("pool-user"), List.of(RolesAugmentor.coarseRoles(optional, null, () -> otherRealm)));
    }

    @Test
    void anUnansweredSelectingQuestionKeepsTheTenantOptionalRolesOnEveryPath() {
        // F2/F3: remote and identity-only agree: an unavailable or failed selecting question narrows the
        // gate to the tenant-optional roles; it never refuses the request itself.
        var optional = new com.e2eq.framework.model.securityrules.PrincipalContext.Builder()
                .withUserId("u").withDefaultRealm("r").withRoles(new String[]{"pool-user"}).build();
        for (RuntimeException failure : List.<RuntimeException>of(
                com.e2eq.framework.security.principal.RemotePrincipalResolutionException.unavailable("down"),
                com.e2eq.framework.security.principal.RemotePrincipalResolutionException.of(
                        com.e2eq.framework.security.principal.PrincipalResolutionError.TENANT_SELECTION_REQUIRED, "several"),
                new IllegalStateException("directory"))) {
            assertEquals(List.of("pool-user"), List.of(RolesAugmentor.coarseRoles(optional, null, () -> {
                throw failure;
            })), failure.toString());
        }
    }

    @Test
    void anExternalOnlyAnswerIsNeverWidened() {
        String[] external = {"external"};
        var optional = new com.e2eq.framework.model.securityrules.PrincipalContext.Builder()
                .withUserId("alice@acme").withDefaultRealm("pooled").withRoles(external).build();

        String[] roles = RolesAugmentor.coarseRoles(optional, null, () -> {
            throw new AssertionError("the tenant-selecting question is not asked");
        });

        assertEquals(List.of("external"), List.of(roles));
    }

    @Test
    void severalTenantsAndNoDefaultKeepTheRealmRolesAndDoNotRefuse() {
        subject = "sub-alice";
        world.declare(PrincipalFixture.APP, "planner-user", "planner-admin");
        world.install(PrincipalFixture.APP, "pooled", "tenant-a");
        world.install(PrincipalFixture.APP, "pooled", "tenant-b");
        world.groupsOfUser.put("alice@acme", List.of("planners"));
        world.bindGroup("planners", PrincipalFixture.APP, "pooled", "tenant-a", "planner-admin");
        world.bind("alice@acme", PrincipalFixture.APP, "pooled", List.of("tenant-b"), null, "planner-user");

        SecurityIdentity augmented = augment(Map.of("X-Realm", "pooled"), PrincipalFixture.APP);

        assertTrue(augmented.hasRole("user"), augmented.getRoles().toString());
        assertFalse(augmented.hasRole("planner-user") || augmented.hasRole("planner-admin"),
                augmented.getRoles().toString());
    }

    @Test
    void anUnavailableSelectingAnswerKeepsOnlyTheTenantOptionalRoles() {
        unavailableWhenSelecting = true;

        SecurityIdentity augmented = augment(Map.of());

        assertTrue(augmented.hasRole("user"), augmented.getRoles().toString());
        assertFalse(augmented.hasRole("workspace-admin"), augmented.getRoles().toString());
    }

    // --- harness ---------------------------------------------------------------------------

    /** Auth's resolve endpoint: identity mode, the token's subject, the request's selections. */
    private RemotePrincipalSource auth() {
        return (RemotePrincipalRequest request) -> {
            asked.add(request);
            if (unavailableWhenSelecting && !request.tenantSelectionOptional()) {
                throw com.e2eq.framework.security.principal.RemotePrincipalResolutionException.unavailable("down");
            }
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
        return augment(headers, APP);
    }

    private SecurityIdentity augment(Map<String, String> headers, String applicationId) {
        RolesAugmentor augmentor = new RolesAugmentor();
        RemotePrincipalSource source = auth();
        augmentor.remotePrincipalSettings = new RemotePrincipalSettings() {
            @Override public boolean remote() { return true; }
            @Override public String applicationId() { return applicationId; }
            @Override public RemotePrincipalSource source() { return source; }
        };
        augmentor.httpHeaders = (HttpHeaders) Proxy.newProxyInstance(
                HttpHeaders.class.getClassLoader(), new Class<?>[]{HttpHeaders.class},
                (proxy, method, args) -> "getHeaderString".equals(method.getName())
                        ? headers.get(String.valueOf(args[0])) : null);
        return augmentor.augment(identity(), null).await().indefinitely();
    }

    private SecurityIdentity identity() {
        JsonWebToken token = (JsonWebToken) Proxy.newProxyInstance(
                JsonWebToken.class.getClassLoader(), new Class<?>[]{JsonWebToken.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getClaim" -> Map.of("iss", "https://auth.example.test", "sub", subject)
                            .get(String.valueOf(args[0]));
                    case "getName" -> subject;
                    case "getRawToken" -> "raw-token";
                    case "getGroups" -> Set.of("token-admin");
                    default -> null;
                });
        return QuarkusSecurityIdentity.builder().setPrincipal(token).addRoles(Set.of("token-admin")).build();
    }
}
