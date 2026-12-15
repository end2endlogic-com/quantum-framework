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
    void anonymousSelectorsNeverChooseAMigrationDatastore() throws Exception {
        var anonymous = org.mockito.Mockito.mock(SecurityIdentity.class);
        org.mockito.Mockito.when(anonymous.isAnonymous()).thenReturn(true);
        var service = new TestMigrationService();
        var filter = buildFilter(anonymous, testEnvConfig(), null, service, null);
        filter.realmAdmission = org.mockito.Mockito.mock(
                com.e2eq.framework.security.principal.RequestRealmAdmission.class);
        var request = new StubRequestContext("/public", "GET");
        request.getHeaders().putSingle("X-Realm", "unregistered-realm");
        filter.filter(request);
        assertEquals(List.of("configured-default-realm", "system-com"), service.checkedRealms);
        org.mockito.Mockito.verifyNoInteractions(filter.realmAdmission);
    }

    @Test
    void identityCrudChecksItsStoreInsteadOfTheUnmigratedHomeRealm() throws Exception {
        for (Class<?> resource : List.of(CredentialResource.class, MembershipResource.class, ProfileResource.class,
                MembersResource.class, InvitesResource.class, PolicyResource.class, PermissionsResource.class, ApplicationResource.class, GroupResource.class)) {
            TestMigrationService service = new TestMigrationService();
            service.failedRealm = "tenant-home-realm";
            var filter = buildFilter(identity("admin"), testEnvConfig(),
                    new TestCredentialRepo("admin", "tenant-home-realm"), service, null);
            filter.identityStoreRequestRealm = new IdentityStoreRequestRealm();
            filter.identityStoreRequestRealm.identityStoreRealm = Optional.of("system-com");
            filter.resourceInfo = org.mockito.Mockito.mock(jakarta.ws.rs.container.ResourceInfo.class);
            org.mockito.Mockito.doReturn(resource).when(filter.resourceInfo).getResourceClass();
            if (resource == PermissionsResource.class) {
                org.mockito.Mockito.doReturn(PermissionsResource.class.getDeclaredMethod("check"))
                    .when(filter.resourceInfo).getResourceMethod();
            }
            for (String method : List.of("GET", "POST", "PUT", "DELETE")) {
                service.checkedRealms.clear();
                filter.filter(new StubRequestContext("/identity", method));
                assertEquals(List.of("system-com"), service.checkedRealms);
            }
            service.failedRealm = "system-com";
            assertRealmNotMigrated(assertThrows(jakarta.ws.rs.WebApplicationException.class,
                    () -> filter.filter(new StubRequestContext("/identity", "GET"))), "system-com");
            service.failedRealm = "tenant-home-realm";
            filter.identityStoreRequestRealm.identityStoreRealm = Optional.empty();
            assertRealmNotMigrated(assertThrows(jakarta.ws.rs.WebApplicationException.class,
                    () -> filter.filter(new StubRequestContext("/identity", "GET"))), "tenant-home-realm");
        }
    }

    @Test
    void identityStoreConfigurationDoesNotExemptApplicationData() {
        var service = new TestMigrationService();
        service.failedRealm = "tenant-home-realm";
        var filter = buildFilter(identity("admin"), testEnvConfig(),
                new TestCredentialRepo("admin", "tenant-home-realm"), service, null);
        filter.identityStoreRequestRealm = new IdentityStoreRequestRealm();
        filter.identityStoreRequestRealm.identityStoreRealm = Optional.of("system-com");
        filter.resourceInfo = org.mockito.Mockito.mock(jakarta.ws.rs.container.ResourceInfo.class);
        org.mockito.Mockito.doReturn(Object.class).when(filter.resourceInfo).getResourceClass();
        assertRealmNotMigrated(assertThrows(jakarta.ws.rs.WebApplicationException.class,
                () -> filter.filter(new StubRequestContext("/api/orders", "GET"))), "tenant-home-realm");
    }

    static class GroupResource extends com.e2eq.framework.rest.core.BaseResource<com.e2eq.framework.model.security.UserGroup,
            com.e2eq.framework.model.persistent.morphia.UserGroupRepo> {
        GroupResource() { super(null); }
    }
    static class ApplicationResource extends com.e2eq.framework.rest.core.BaseResource<com.e2eq.framework.model.security.Application,
            com.e2eq.framework.model.persistent.morphia.ApplicationRepo> {
        ApplicationResource() { super(null); }
    }
    static class CredentialResource extends com.e2eq.framework.rest.core.BaseResource<CredentialUserIdPassword, CredentialRepo> {
        CredentialResource() { super(null); }
    }
    static class MembershipResource extends com.e2eq.framework.rest.core.BaseResource<com.e2eq.framework.model.security.UserRealmRole,
            com.e2eq.framework.model.persistent.morphia.UserRealmRoleRepo> {
        MembershipResource() { super(null); }
    }
    static class ProfileResource extends com.e2eq.framework.rest.core.BaseResource<com.e2eq.framework.model.security.UserProfile,
            com.e2eq.framework.model.persistent.morphia.UserProfileRepo> {
        ProfileResource() { super(null); }
    }
    @com.e2eq.framework.annotations.FunctionalMapping(area = "SECURITY", domain = "USER_REALM_ROLE")
    static class MembersResource { }

    @com.e2eq.framework.annotations.FunctionalMapping(area = "SECURITY", domain = "ACCESS_INVITE")
    static class InvitesResource { }
    @com.e2eq.framework.annotations.FunctionalMapping(area = "system", domain = "permission")
    static class PermissionsResource {
        @com.e2eq.framework.annotations.FunctionalAction("check")
        public void check() { }
    }
    static class PolicyResource extends com.e2eq.framework.rest.core.BaseResource<com.e2eq.framework.model.security.Policy,
            com.e2eq.framework.model.persistent.morphia.PolicyRepo> {
        PolicyResource() { super(null); }
    }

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

    // ---- Decision O1: with quantum-realm-setup the request realm is left to RealmSetupRequestFilter

    @Test
    void withRealmSetupOnlyTheSystemRealmIsCheckedHereAndNothingIsSetUp() throws Exception {
        TestMigrationService migrationService = new TestMigrationService();
        MigrationCheckRequestFilter filter = buildFilter(identity("tenant-admin@example.com"), testEnvConfig(),
            new TestCredentialRepo("tenant-admin@example.com", "tenant-home-realm"), migrationService, null);
        java.util.List<String> setUp = new java.util.ArrayList<>();
        filter.realmSetup = setUp::add;

        StubRequestContext request = new StubRequestContext("/api/orders", "GET");
        request.getHeaders().putSingle("X-Realm", "new-customer-realm");
        filter.filter(request);

        assertEquals(List.of(), setUp, "setup waits for SecurityFilter to authorize the caller for the realm");
        assertEquals(List.of("system-com"), migrationService.checkedRealms);
    }

    @Test
    void withRealmSetupAnUnmigratedSystemRealmIsStillRefused() {
        TestMigrationService migrationService = new TestMigrationService();
        migrationService.failedRealm = "system-com";
        MigrationCheckRequestFilter filter = buildFilter(identity("tenant-admin@example.com"), testEnvConfig(),
            new TestCredentialRepo("tenant-admin@example.com", "tenant-home-realm"), migrationService, null);
        filter.realmSetup = realm -> { };

        var refused = assertThrows(jakarta.ws.rs.WebApplicationException.class,
            () -> filter.filter(new StubRequestContext("/api/orders", "GET")));

        assertEquals(409, refused.getResponse().getStatus());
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
