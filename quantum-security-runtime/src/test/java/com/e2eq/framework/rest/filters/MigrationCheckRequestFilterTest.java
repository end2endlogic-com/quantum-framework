package com.e2eq.framework.rest.filters;

import com.e2eq.framework.model.persistent.migration.base.MigrationService;
import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.security.DomainContext;
import com.e2eq.framework.util.EnvConfigUtils;
import com.e2eq.framework.system.config.SystemRealmOwnership;
import com.e2eq.framework.system.config.QuantumModeConfig;
import com.e2eq.framework.exceptions.DatabaseMigrationException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.junit.jupiter.api.Test;
import io.smallrye.mutiny.Uni;

import java.io.InputStream;
import java.net.URI;
import java.security.Principal;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MigrationCheckRequestFilterTest {

    @Test
    void usesAuthenticatedUsersDefaultRealmWhenXRealmMissing() throws Exception {
        TestMigrationService migrationService = new TestMigrationService();
        MigrationCheckRequestFilter filter = buildFilter(
            identity("tenant-admin@example.com"),
            testEnvConfig(),
            new TestCredentialRepo("tenant-admin@example.com", "tenant-home-realm"),
            migrationService,
            null
        );

        filter.filter(new StubRequestContext("/api/orders", "GET"));

        assertEquals(List.of("tenant-home-realm", "system-com"), migrationService.checkedRealms);
    }

    @Test
    void usesXRealmWhenProvided() throws Exception {
        TestMigrationService migrationService = new TestMigrationService();
        MigrationCheckRequestFilter filter = buildFilter(
            identity("tenant-admin@example.com"),
            testEnvConfig(),
            new TestCredentialRepo("tenant-admin@example.com", "tenant-home-realm"),
            migrationService,
            null
        );

        StubRequestContext request = new StubRequestContext("/api/orders", "GET");
        request.getHeaders().putSingle("X-Realm", "override-realm");
        filter.filter(request);

        assertEquals(List.of("override-realm", "system-com"), migrationService.checkedRealms);
    }

    @Test
    void fallsBackToConfiguredDefaultRealmWhenUserRealmCannotBeResolved() throws Exception {
        TestMigrationService migrationService = new TestMigrationService();
        MigrationCheckRequestFilter filter = buildFilter(
            identity("unknown-user@example.com"),
            testEnvConfig(),
            new TestCredentialRepo(null, null),
            migrationService,
            null
        );

        filter.filter(new StubRequestContext("/api/orders", "GET"));

        assertEquals(List.of("configured-default-realm", "system-com"), migrationService.checkedRealms);
    }

    @Test
    void delegatedMigrationSelectionUsesVerifiedTokenWithoutLocalCredentials() throws Exception {
        var token = org.mockito.Mockito.mock(JsonWebToken.class);
        var identity = io.quarkus.security.runtime.QuarkusSecurityIdentity.builder().setPrincipal(token)
                .addAttribute(com.e2eq.framework.model.securityrules.PrincipalIdentityAttributes.ROLES_REALM, "signed-realm")
                .build();
        var credentials = org.mockito.Mockito.mock(CredentialRepo.class);
        var migrations = new TestMigrationService();
        var filter = buildFilter(identity, testEnvConfig(), credentials, migrations, token);
        filter.trustTokenClaims = true;
        var request = new StubRequestContext("/api/orders", "GET");
        assertEquals("signed-realm", filter.resolveMigrationRealm(request));
        filter.sessionRealm = Optional.of("session-realm");
        filter.filter(request);
        assertEquals(List.of("session-realm", "system-com"), migrations.checkedRealms);
        org.mockito.Mockito.when(token.getClaim(
                com.e2eq.framework.model.securityrules.DelegatedIdentityHeaders.TOKEN_TYPE_CLAIM))
                .thenReturn(com.e2eq.framework.model.securityrules.DelegatedIdentityHeaders.SERVICE_TOKEN_TYPE);
        assertEquals("system-com", filter.resolveMigrationRealm(request));
        request.getHeaders().putSingle("X-Realm", "explicit-realm");
        assertEquals("explicit-realm", filter.resolveMigrationRealm(request));
        org.mockito.Mockito.verifyNoInteractions(credentials);
    }

    @Test
    void delegatedMigrationSelectionRejectsMissingRealmWithoutLocalFallback() {
        var token = org.mockito.Mockito.mock(JsonWebToken.class);
        var identity = io.quarkus.security.runtime.QuarkusSecurityIdentity.builder().setPrincipal(token).build();
        var credentials = org.mockito.Mockito.mock(CredentialRepo.class);
        var filter = buildFilter(identity, testEnvConfig(), credentials, new TestMigrationService(), token);
        filter.trustTokenClaims = true;
        org.junit.jupiter.api.Assertions.assertThrows(jakarta.ws.rs.ForbiddenException.class,
                () -> filter.resolveMigrationRealm(new StubRequestContext("/api/orders", "GET")));
        org.mockito.Mockito.verifyNoInteractions(credentials);
    }

    @Test
    void remoteModeDoesNotRequireApplicationVersionOnControlPlane() throws Exception {
        TestMigrationService service = new TestMigrationService();
        service.failedRealm = "system-com";
        MigrationCheckRequestFilter filter = remoteFilter(service);
        filter.filter(new StubRequestContext("/api/orders", "GET"));
        assertEquals(List.of("tenant-home-realm"), service.checkedRealms);
    }

    @Test
    void remoteModeStillRejectsAnOutdatedApplicationDatabase() {
        TestMigrationService service = new TestMigrationService();
        service.failedRealm = "tenant-home-realm";
        MigrationCheckRequestFilter filter = remoteFilter(service);
        var refused = assertThrows(jakarta.ws.rs.WebApplicationException.class,
            () -> filter.filter(new StubRequestContext("/api/orders", "GET")));
        assertRealmNotMigrated(refused, "tenant-home-realm");
        assertEquals(List.of("tenant-home-realm"), service.checkedRealms);
    }

    @Test
    void embeddedModeStillRejectsAnOutdatedSystemDatabase() {
        TestMigrationService service = new TestMigrationService();
        service.failedRealm = "system-com";
        MigrationCheckRequestFilter filter = buildFilter(identity("user"), testEnvConfig(),
            new TestCredentialRepo("user", "tenant-home-realm"), service, null);
        var refused = assertThrows(jakarta.ws.rs.WebApplicationException.class,
            () -> filter.filter(new StubRequestContext("/api/orders", "GET")));
        assertRealmNotMigrated(refused, "system-com");
        assertEquals(List.of("tenant-home-realm", "system-com"), service.checkedRealms);
    }

    @Test
    void loginAndMigrationPathsAreNotRefusedForTheRequestRealm() throws Exception {
        TestMigrationService service = new TestMigrationService();
        service.failedRealm = "tenant-home-realm";
        MigrationCheckRequestFilter filter = remoteFilter(service);
        filter.filter(new StubRequestContext("/system/migration/initialize/tenant-home-realm", "POST"));
        assertEquals(List.of("tenant-home-realm"), service.checkedRealms);
    }

    @SuppressWarnings("unchecked")
    private static void assertRealmNotMigrated(jakarta.ws.rs.WebApplicationException refused, String realm) {
        Response response = refused.getResponse();
        assertEquals(409, response.getStatus());
        assertEquals("no-store", response.getHeaderString("Cache-Control"));
        Map<String, String> body = (Map<String, String>) response.getEntity();
        assertEquals(MigrationCheckRequestFilter.REALM_NOT_MIGRATED, body.get("code"));
        assertEquals(realm, body.get("realm"));
        // What the migration check found is logged, never returned.
        org.junit.jupiter.api.Assertions.assertNull(body.get("migration"));
        org.junit.jupiter.api.Assertions.assertFalse(body.values().stream()
                .anyMatch(v -> v != null && v.contains("fixture schema requires migration")));
        org.junit.jupiter.api.Assertions.assertTrue(body.get("message").contains(realm));
        org.junit.jupiter.api.Assertions.assertInstanceOf(DatabaseMigrationException.class, refused.getCause());
    }

    // ---- Decision O1: the application sets a realm up on the first signed-in request into it

    @Test
    void aDeploymentWithRealmSetupSetsTheRequestRealmUpBeforeItsMigrationCheck() throws Exception {
        java.util.List<String> calls = new java.util.ArrayList<>();
        TestMigrationService migrationService = new TestMigrationService() {
            @Override public void checkInitialized(String realm) { calls.add("check:" + realm); super.checkInitialized(realm); }
        };
        MigrationCheckRequestFilter filter = buildFilter(identity("tenant-admin@example.com"), testEnvConfig(),
            new TestCredentialRepo("tenant-admin@example.com", "tenant-home-realm"), migrationService, null);
        filter.realmSetup = realm -> calls.add("setup:" + realm);

        StubRequestContext request = new StubRequestContext("/api/orders", "GET");
        request.getHeaders().putSingle("X-Realm", "new-customer-realm");
        filter.filter(request);

        assertEquals(List.of("setup:new-customer-realm", "check:new-customer-realm", "check:system-com"), calls,
            "set up once for the request realm, then checked; the system realm is never set up");
    }

    @Test
    void withMigrationChecksOffARealmIsStillSetUpButNotChecked() throws Exception {
        TestMigrationService migrationService = new TestMigrationService();
        MigrationCheckRequestFilter filter = buildFilter(identity("tenant-admin@example.com"), testEnvConfig(),
            new TestCredentialRepo("tenant-admin@example.com", "tenant-home-realm"), migrationService, null);
        filter.migrationCheckEnabled = false;
        java.util.List<String> setUp = new java.util.ArrayList<>();
        filter.realmSetup = setUp::add;

        StubRequestContext request = new StubRequestContext("/api/orders", "GET");
        request.getHeaders().putSingle("X-Realm", "new-customer-realm");
        filter.filter(request);

        assertEquals(List.of("new-customer-realm"), setUp, "the switch turns off the schema check, not realm setup");
        assertEquals(List.of(), migrationService.checkedRealms);
    }

    @Test
    void withMigrationChecksOffAndNoRealmSetupNothingRuns() throws Exception {
        TestMigrationService migrationService = new TestMigrationService();
        MigrationCheckRequestFilter filter = buildFilter(identity("tenant-admin@example.com"), testEnvConfig(),
            new TestCredentialRepo("tenant-admin@example.com", "tenant-home-realm"), migrationService, null);
        filter.migrationCheckEnabled = false;

        filter.filter(new StubRequestContext("/api/orders", "GET"));

        assertEquals(List.of(), migrationService.checkedRealms);
    }

    @Test
    void aFailedRealmSetupAnswersTheTyped503AndIsNotMistakenForAMigrationRefusal() {
        TestMigrationService migrationService = new TestMigrationService();
        MigrationCheckRequestFilter filter = buildFilter(identity("tenant-admin@example.com"), testEnvConfig(),
            new TestCredentialRepo("tenant-admin@example.com", "tenant-home-realm"), migrationService, null);
        filter.realmSetup = realm -> {
            throw new com.e2eq.framework.realmsetup.RealmSetupFailedException(realm, "seeds", "seed pack x failed: secret detail", null);
        };

        var refused = assertThrows(jakarta.ws.rs.WebApplicationException.class,
            () -> filter.filter(new StubRequestContext("/api/orders", "GET")));

        assertEquals(503, refused.getResponse().getStatus());
        @SuppressWarnings("unchecked")
        Map<String, String> body = (Map<String, String>) refused.getResponse().getEntity();
        assertEquals("REALM_SETUP_FAILED", body.get("code"));
        assertEquals("tenant-home-realm", body.get("realm"));
        assertEquals("seeds", body.get("step"));
        org.junit.jupiter.api.Assertions.assertFalse(body.toString().contains("secret detail"), "the cause is logged, not returned");
        assertEquals(List.of(), migrationService.checkedRealms, "no migration check after a failed setup");
    }

    @Test
    void anAnonymousRequestNeverSetsARealmUp() throws Exception {
        TestMigrationService migrationService = new TestMigrationService();
        MigrationCheckRequestFilter filter = buildFilter(new TestSecurityIdentity("anonymous") {
                @Override public boolean isAnonymous() { return true; }
            }, testEnvConfig(), new TestCredentialRepo("x", "tenant-home-realm"), migrationService, null);
        java.util.List<String> setUp = new java.util.ArrayList<>();
        filter.realmSetup = setUp::add;

        StubRequestContext request = new StubRequestContext("/api/orders", "GET");
        request.getHeaders().putSingle("X-Realm", "new-customer-realm");
        filter.filter(request);

        assertEquals(List.of(), setUp);
    }

    @Test
    void theSystemRealmIsNeverSetUpOnARequest() throws Exception {
        TestMigrationService migrationService = new TestMigrationService();
        MigrationCheckRequestFilter filter = buildFilter(identity("ops@example.com"), testEnvConfig(),
            new TestCredentialRepo("ops@example.com", "system-com"), migrationService, null);
        java.util.List<String> setUp = new java.util.ArrayList<>();
        filter.realmSetup = setUp::add;

        filter.filter(new StubRequestContext("/api/orders", "GET"));

        assertEquals(List.of(), setUp);
    }

    private static MigrationCheckRequestFilter remoteFilter(TestMigrationService service) {
        var filter = buildFilter(identity("user"), testEnvConfig(),
            new TestCredentialRepo("user", "tenant-home-realm"), service, null);
        filter.systemRealmOwnership = SystemRealmOwnership.of(
            QuantumModeConfig.of("remote", Optional.of("https://control.example")), filter.envConfigUtils);
        return filter;
    }

    private static MigrationCheckRequestFilter buildFilter(
        SecurityIdentity identity,
        EnvConfigUtils envConfigUtils,
        CredentialRepo credentialRepo,
        MigrationService migrationService,
        JsonWebToken jwt
    ) {
        MigrationCheckRequestFilter filter = new MigrationCheckRequestFilter();
        filter.identity = identity;
        filter.envConfigUtils = envConfigUtils;
        filter.systemRealmOwnership = SystemRealmOwnership.of(QuantumModeConfig.of("embedded", Optional.empty()), envConfigUtils);
        filter.credentialRepo = credentialRepo;
        filter.migrationService = migrationService;
        filter.jwt = jwt;
        filter.migrationCheckEnabled = true;
        return filter;
    }

    private static SecurityIdentity identity(String principalName) {
        return new TestSecurityIdentity(principalName);
    }

    private static EnvConfigUtils testEnvConfig() {
        return new TestEnvConfigUtils("configured-default-realm", "system-com");
    }

    static class TestEnvConfigUtils extends EnvConfigUtils {
        TestEnvConfigUtils(String defaultRealm, String systemRealm) {
            this.defaultRealm = defaultRealm;
            this.systemRealm = systemRealm;
        }
    }

    static class TestMigrationService extends MigrationService {
        final java.util.List<String> checkedRealms = new java.util.ArrayList<>();
        String failedRealm;

        @Override
        public void checkInitialized(String realm) {
            checkedRealms.add(realm);
            if (realm.equals(failedRealm)) throw new DatabaseMigrationException("fixture schema requires migration");
        }
    }

    static class TestSecurityIdentity implements SecurityIdentity {
        private final Principal principal;

        TestSecurityIdentity(String principalName) {
            this.principal = () -> principalName;
        }

        @Override public Principal getPrincipal() { return principal; }
        @Override public boolean isAnonymous() { return false; }
        @Override public Set<String> getRoles() { return Set.of("admin"); }
        @Override public boolean hasRole(String role) { return getRoles().contains(role); }
        @Override public <T extends io.quarkus.security.credential.Credential> T getCredential(Class<T> credentialType) { return null; }
        @Override public Set<io.quarkus.security.credential.Credential> getCredentials() { return Set.of(); }
        @Override public Set<java.security.Permission> getPermissions() { return Set.of(); }
        @Override public Uni<Boolean> checkPermission(java.security.Permission permission) { return Uni.createFrom().item(true); }
        @Override public Map<String, Object> getAttributes() { return Map.of(); }
        @Override public <T> T getAttribute(String name) { return null; }
    }

    static class TestCredentialRepo extends CredentialRepo {
        private final String matchingIdentity;
        private final String defaultRealm;

        TestCredentialRepo(String matchingIdentity, String defaultRealm) {
            this.matchingIdentity = matchingIdentity;
            this.defaultRealm = defaultRealm;
        }

        @Override
        public Optional<CredentialUserIdPassword> findByUserId(String userId, String realmId, boolean ignoreRules) {
            return lookup(userId);
        }

        @Override
        public Optional<CredentialUserIdPassword> findBySubject(String subject, String realmId, boolean ignoreRules) {
            return lookup(subject);
        }

        private Optional<CredentialUserIdPassword> lookup(String identityValue) {
            if (matchingIdentity == null || defaultRealm == null || !matchingIdentity.equals(identityValue)) {
                return Optional.empty();
            }

            CredentialUserIdPassword credential = new CredentialUserIdPassword();
            credential.setUserId(matchingIdentity);
            credential.setSubject(matchingIdentity);
            credential.setDomainContext(DomainContext.builder()
                .tenantId(defaultRealm)
                .defaultRealm(defaultRealm)
                .orgRefName("TEST-ORG")
                .accountId("TEST-ACCOUNT")
                .dataSegment(0)
                .build());
            credential.setLastUpdate(new Date());
            return Optional.of(credential);
        }
    }

    static class StubRequestContext implements ContainerRequestContext {
        private final String method;
        private final UriInfo uriInfo;
        private final MultivaluedMap<String, String> headers = new MultivaluedHashMap<>();

        StubRequestContext(String path, String method) {
            this.method = method;
            this.uriInfo = new StubUriInfo(path);
        }

        @Override public Object getProperty(String name) { return null; }
        @Override public Collection<String> getPropertyNames() { return List.of(); }
        @Override public void setProperty(String name, Object object) {}
        @Override public void removeProperty(String name) {}
        @Override public UriInfo getUriInfo() { return uriInfo; }
        @Override public void setRequestUri(URI requestUri) {}
        @Override public void setRequestUri(URI baseUri, URI requestUri) {}
        @Override public Request getRequest() { return null; }
        @Override public String getMethod() { return method; }
        @Override public void setMethod(String method) {}
        @Override public MultivaluedMap<String, String> getHeaders() { return headers; }
        @Override public String getHeaderString(String name) { return headers.getFirst(name); }
        @Override public Date getDate() { return null; }
        @Override public Locale getLanguage() { return null; }
        @Override public int getLength() { return 0; }
        @Override public MediaType getMediaType() { return null; }
        @Override public List<MediaType> getAcceptableMediaTypes() { return List.of(); }
        @Override public List<Locale> getAcceptableLanguages() { return List.of(); }
        @Override public Map<String, Cookie> getCookies() { return Map.of(); }
        @Override public boolean hasEntity() { return false; }
        @Override public InputStream getEntityStream() { return InputStream.nullInputStream(); }
        @Override public void setEntityStream(InputStream input) {}
        @Override public jakarta.ws.rs.core.SecurityContext getSecurityContext() { return null; }
        @Override public void setSecurityContext(jakarta.ws.rs.core.SecurityContext context) {}
        @Override public void abortWith(Response response) {}
    }

    static class StubUriInfo implements UriInfo {
        private final String rawPath;

        StubUriInfo(String rawPath) {
            this.rawPath = rawPath;
        }

        @Override public String getPath() { return rawPath; }
        @Override public String getPath(boolean decode) { return rawPath; }
        @Override public List<PathSegment> getPathSegments() { return List.of(); }
        @Override public List<PathSegment> getPathSegments(boolean decode) { return List.of(); }
        @Override public URI getRequestUri() { return URI.create(rawPath); }
        @Override public UriBuilder getRequestUriBuilder() { return UriBuilder.fromPath(rawPath); }
        @Override public URI getAbsolutePath() { return URI.create(rawPath); }
        @Override public UriBuilder getAbsolutePathBuilder() { return UriBuilder.fromPath(rawPath); }
        @Override public URI getBaseUri() { return URI.create("/"); }
        @Override public UriBuilder getBaseUriBuilder() { return UriBuilder.fromPath("/"); }
        @Override public MultivaluedMap<String, String> getPathParameters() { return new MultivaluedHashMap<>(); }
        @Override public MultivaluedMap<String, String> getPathParameters(boolean decode) { return new MultivaluedHashMap<>(); }
        @Override public MultivaluedMap<String, String> getQueryParameters() { return new MultivaluedHashMap<>(); }
        @Override public MultivaluedMap<String, String> getQueryParameters(boolean decode) { return new MultivaluedHashMap<>(); }
        @Override public List<String> getMatchedURIs() { return List.of(); }
        @Override public List<String> getMatchedURIs(boolean decode) { return List.of(); }
        @Override public List<Object> getMatchedResources() { return List.of(); }
        @Override public URI resolve(URI uri) { return uri; }
        @Override public URI relativize(URI uri) { return uri; }
    }
}
