package com.e2eq.framework.rest.filters;

import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.SecurityContext;
import com.e2eq.framework.rest.filters.MigrationCheckRequestFilterTest.StubRequestContext;
import com.e2eq.framework.rest.filters.MigrationCheckRequestFilterTest.TestEnvConfigUtils;
import com.e2eq.framework.rest.filters.MigrationCheckRequestFilterTest.TestMigrationService;
import com.e2eq.framework.rest.filters.MigrationCheckRequestFilterTest.TestSecurityIdentity;
import io.quarkus.security.identity.SecurityIdentity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Decision O1: a realm is set up on the first signed-in request into it, and only into the realm SecurityFilter
 * authorized the caller for (its PrincipalContext), never the one a request merely names.
 */
class RealmSetupRequestFilterTest {

    @AfterEach
    void clear() {
        SecurityContext.clear();
    }

    @Test
    void identityRequestNeverSetsUpTheCallersAppRealm() {
        List<String> calls = new ArrayList<>();
        TestMigrationService migrations = new TestMigrationService();
        var filter = filter(new TestSecurityIdentity("admin"), migrations, calls);
        authorized("unmigrated-app");
        filter.identityStoreRequestRealm = new IdentityStoreRequestRealm();
        filter.identityStoreRequestRealm.identityStoreRealm = java.util.Optional.of("system-com");
        filter.resourceInfo = org.mockito.Mockito.mock(jakarta.ws.rs.container.ResourceInfo.class);
        org.mockito.Mockito.doReturn(MigrationCheckRequestFilterTest.MembershipResource.class)
                .when(filter.resourceInfo).getResourceClass();
        filter.filter(new StubRequestContext("/security/user-realm-roles", "POST"));
        assertTrue(calls.isEmpty());
        assertTrue(migrations.checkedRealms.isEmpty());
        assertEquals("unmigrated-app", SecurityContext.getPrincipalContext().orElseThrow().getDefaultRealm());
    }

    @Test
    void runsAfterSecurityFilter() {
        assertTrue(RealmSetupRequestFilter.PRIORITY > SecurityFilter.SECURITY_FILTER_PRIORITY);
        jakarta.annotation.Priority priority = RealmSetupRequestFilter.class.getAnnotation(jakarta.annotation.Priority.class);
        assertEquals(RealmSetupRequestFilter.PRIORITY, priority.value());
    }

    @Test
    void theAuthorizedRealmIsSetUpThenChecked() throws Exception {
        List<String> calls = new ArrayList<>();
        TestMigrationService migrations = new TestMigrationService() {
            @Override public void checkInitialized(String realm) { calls.add("check:" + realm); super.checkInitialized(realm); }
        };
        RealmSetupRequestFilter filter = filter(new TestSecurityIdentity("tenant-admin@example.com"), migrations, calls);
        authorized("new-customer-realm");

        StubRequestContext request = new StubRequestContext("/api/orders", "GET");
        request.getHeaders().putSingle("X-Realm", "another-registered-realm");
        filter.filter(request);

        assertEquals(List.of("setup:new-customer-realm", "check:new-customer-realm"), calls,
                "the realm SecurityFilter authorized, not the header");
    }

    @Test
    void aRequestSecurityFilterAuthorizedNoRealmForSetsNothingUp() throws Exception {
        List<String> calls = new ArrayList<>();
        RealmSetupRequestFilter filter = filter(new TestSecurityIdentity("tenant-admin@example.com"), new TestMigrationService(), calls);

        StubRequestContext request = new StubRequestContext("/api/orders", "GET");
        request.getHeaders().putSingle("X-Realm", "another-registered-realm");
        filter.filter(request);

        assertEquals(List.of(), calls);
    }

    @Test
    void anAnonymousCallerNeverSetsARealmUpButTheRealmIsStillChecked() throws Exception {
        List<String> calls = new ArrayList<>();
        TestMigrationService migrations = new TestMigrationService();
        RealmSetupRequestFilter filter = filter(new TestSecurityIdentity("anonymous") {
            @Override public boolean isAnonymous() { return true; }
        }, migrations, calls);
        authorized("new-customer-realm");

        filter.filter(new StubRequestContext("/api/orders", "GET"));

        assertEquals(List.of(), calls);
        assertEquals(List.of("new-customer-realm"), migrations.checkedRealms);
    }

    @Test
    void theSystemRealmIsNeverSetUpOrCheckedHere() throws Exception {
        List<String> calls = new ArrayList<>();
        TestMigrationService migrations = new TestMigrationService();
        RealmSetupRequestFilter filter = filter(new TestSecurityIdentity("ops@example.com"), migrations, calls);
        authorized("system-com");

        filter.filter(new StubRequestContext("/api/orders", "GET"));

        assertEquals(List.of(), calls);
        assertEquals(List.of(), migrations.checkedRealms, "MigrationCheckRequestFilter checks the system realm");
    }

    @Test
    void withMigrationChecksOffTheRealmIsStillSetUpButNotChecked() throws Exception {
        List<String> calls = new ArrayList<>();
        TestMigrationService migrations = new TestMigrationService();
        RealmSetupRequestFilter filter = filter(new TestSecurityIdentity("tenant-admin@example.com"), migrations, calls);
        filter.migrationCheckEnabled = false;
        authorized("new-customer-realm");

        filter.filter(new StubRequestContext("/api/orders", "GET"));

        assertEquals(List.of("setup:new-customer-realm"), calls);
        assertEquals(List.of(), migrations.checkedRealms);
    }

    @Test
    void aFailedSetupAnswersTheTyped503AndIsNotChecked() {
        TestMigrationService migrations = new TestMigrationService();
        RealmSetupRequestFilter filter = filter(new TestSecurityIdentity("tenant-admin@example.com"), migrations, new ArrayList<>());
        filter.realmSetup = realm -> {
            throw new com.e2eq.framework.realmsetup.RealmSetupFailedException(realm, "seeds", "seed pack x failed: secret detail", null);
        };
        authorized("tenant-home-realm");

        var refused = assertThrows(jakarta.ws.rs.WebApplicationException.class,
                () -> filter.filter(new StubRequestContext("/api/orders", "GET")));

        assertEquals(503, refused.getResponse().getStatus());
        @SuppressWarnings("unchecked")
        Map<String, String> body = (Map<String, String>) refused.getResponse().getEntity();
        assertEquals("REALM_SETUP_FAILED", body.get("code"));
        assertEquals("tenant-home-realm", body.get("realm"));
        assertEquals("seeds", body.get("step"));
        assertFalse(body.toString().contains("secret detail"), "the cause is logged, not returned");
        assertEquals(List.of(), migrations.checkedRealms);
    }

    @Test
    void migrationAndLoginRequestsStayReachableAndTriggerNoSetup() throws Exception {
        List<String> calls = new ArrayList<>();
        TestMigrationService migrations = new TestMigrationService();
        RealmSetupRequestFilter filter = filter(new TestSecurityIdentity("tenant-admin@example.com"), migrations, calls);
        filter.realmSetup = realm -> {
            throw new com.e2eq.framework.realmsetup.RealmSetupFailedException(realm, "seeds", "broken", null);
        };
        authorized("broken-realm");

        filter.filter(new StubRequestContext("/system/migration/initialize/broken-realm", "POST"));
        filter.filter(new StubRequestContext("/security/login", "POST"));

        assertEquals(List.of(), migrations.checkedRealms);
    }

    @Test
    void anUnmigratedRealmAfterSetupIsTheTyped409() {
        TestMigrationService migrations = new TestMigrationService();
        migrations.failedRealm = "tenant-home-realm";
        RealmSetupRequestFilter filter = filter(new TestSecurityIdentity("tenant-admin@example.com"), migrations, new ArrayList<>());
        authorized("tenant-home-realm");

        var refused = assertThrows(jakarta.ws.rs.WebApplicationException.class,
                () -> filter.filter(new StubRequestContext("/api/orders", "GET")));

        assertEquals(409, refused.getResponse().getStatus());
    }

    private static void authorized(String realm) {
        com.e2eq.framework.model.persistent.base.DataDomain domain = new com.e2eq.framework.model.persistent.base.DataDomain();
        domain.setOrgRefName("org");
        domain.setAccountNum("acct");
        domain.setTenantId(realm);
        domain.setOwnerId("tenant-admin@example.com");
        SecurityContext.setPrincipalContext(new PrincipalContext.Builder()
                .withDefaultRealm(realm).withDataDomain(domain).withUserId("tenant-admin@example.com").withRoles(new String[]{"user"})
                .withScope("AUTHENTICATED").build());
    }

    private static RealmSetupRequestFilter filter(SecurityIdentity identity, TestMigrationService migrations, List<String> calls) {
        RealmSetupRequestFilter filter = new RealmSetupRequestFilter();
        filter.identity = identity;
        filter.envConfigUtils = new TestEnvConfigUtils("configured-default-realm", "system-com");
        filter.migrationService = migrations;
        filter.migrationCheckEnabled = true;
        filter.realmSetup = realm -> calls.add("setup:" + realm);
        return filter;
    }
}
