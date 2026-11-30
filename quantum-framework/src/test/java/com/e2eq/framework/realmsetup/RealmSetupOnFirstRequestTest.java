package com.e2eq.framework.realmsetup;

import com.e2eq.framework.model.persistent.migration.base.MigrationService;
import com.e2eq.framework.model.persistent.morphia.MorphiaDataStoreWrapper;
import com.e2eq.framework.model.persistent.morphia.RealmRepo;
import com.e2eq.framework.model.security.Realm;
import com.e2eq.framework.model.securityrules.SecurityCallScope;
import com.e2eq.framework.persistent.BaseRepoTest;
import com.e2eq.framework.util.EnvConfigUtils;
import com.mongodb.client.MongoClient;
import dev.morphia.DeleteOptions;
import dev.morphia.query.filters.Filters;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * T-3.2 (auth-system-decoupling plan, decision O1) end to end: with {@code quantum-realm-setup} on the
 * classpath, the first signed-in request into a registered realm this service has never migrated sets
 * the realm up (migrations, seeds, the application's own step, a receipt) instead of answering
 * {@code REALM_NOT_MIGRATED}. A failed setup answers the typed 503 and records nothing; the next request
 * retries it.
 */
@QuarkusTest
@TestProfile(RealmSetupOnFirstRequestTest.WithRealmSetup.class)
class RealmSetupOnFirstRequestTest extends BaseRepoTest {

    /** Turns quantum-realm-setup back on (the module's tests exclude it by default). */
    public static class WithRealmSetup implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.arc.exclude-types", "com.e2eq.framework.realmsetup.NothingExcluded");
        }
    }

    @Inject MongoClient mongoClient;
    @Inject RealmRepo realmRepo;
    @Inject MorphiaDataStoreWrapper stores;
    @Inject EnvConfigUtils envConfigUtils;
    @Inject MigrationService migrationService;
    @Inject RecordingRealmSetupStep step;

    private final List<String> realms = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (String realm : realms) {
            stores.getDataStore(envConfigUtils.getSystemRealm()).find(Realm.class)
                    .filter(Filters.eq("refName", realm)).delete(new DeleteOptions().multi(true));
            mongoClient.getDatabase(realm).drop();
        }
        realms.clear();
        step.failNext(false);
    }

    @Test
    @TestSecurity(user = "system@system.com", roles = {"admin", "system"})
    void theFirstRequestIntoANewRealmSetsItUpOnceAndRecordsAReceipt() {
        String realm = registeredRealm("zz-setup");
        assertNull(receipt(realm), "nothing recorded before the first request");

        Response first = request(realm);
        Response second = request(realm);

        assertEquals(200, first.statusCode(), first.asString());
        assertEquals(200, second.statusCode(), second.asString());
        assertDoesNotThrow(() -> migrationService.checkInitialized(realm), "the realm is migrated");
        assertEquals(1, step.setUpCount(realm), "the application's step ran once");
        Document receipt = receipt(realm);
        assertNotNull(receipt);
        assertEquals(List.of("migrations", "seeds", "it-records"), receipt.getList("steps", String.class));
        assertEquals(1, stores.getDataStore(realm).find(com.e2eq.framework.test.ParentModel.class)
                .filter(Filters.eq("refName", "realm-setup-" + realm)).count(),
                "the step's governed write landed in the realm being set up");
    }

    @Test
    @TestSecurity(user = "system@system.com", roles = {"admin", "system"})
    void aFailedSetupAnswersTheTyped503RecordsNothingAndTheNextRequestRetries() {
        String realm = registeredRealm("zz-fail");
        step.failNext(true);

        Response failed = request(realm);

        assertEquals(503, failed.statusCode(), failed.asString());
        assertEquals("REALM_SETUP_FAILED", failed.jsonPath().getString("code"));
        assertEquals("it-records", failed.jsonPath().getString("step"));
        assertEquals(realm, failed.jsonPath().getString("realm"));
        assertNull(receipt(realm));

        Response retried = request(realm);

        assertEquals(200, retried.statusCode(), retried.asString());
        assertNotNull(receipt(realm));
    }

    @Test
    @TestSecurity(user = "system@system.com", roles = {"admin", "system"})
    void anUnregisteredRealmIsStillRefusedAndNeverSetUp() {
        String realm = "zz-unreg-" + UUID.randomUUID().toString().substring(0, 6);
        realms.add(realm);

        Response r = request(realm);

        assertEquals(403, r.statusCode(), r.asString());
        assertEquals(0, step.setUpCount(realm));
    }

    @Test
    @TestSecurity(user = "stranger@example.test", roles = {"user"})
    void aSignedInCallerWithoutAccessToTheRealmNeverSetsItUp() {
        String realm = registeredRealm("zz-foreign");

        Response r = request(realm);

        assertTrue(r.statusCode() == 401 || r.statusCode() == 403, r.statusCode() + " " + r.asString());
        assertEquals(0, step.setUpCount(realm), "naming a registered realm is not access to it");
        assertNull(receipt(realm));
    }

    @Test
    void anAnonymousRequestNeverSetsARealmUp() {
        String realm = registeredRealm("zz-anon");

        given().header("X-Realm", realm).contentType("application/json")
                .body(Map.of("userId", "nobody@example.test", "password", "x")).post("/security/login");

        assertEquals(0, step.setUpCount(realm));
        assertNull(receipt(realm));
    }

    // ------------------------------------------------------------------ helpers

    private Response request(String realm) {
        return given().header("X-Realm", realm).when().get("/security/realm/list");
    }

    private Document receipt(String realm) {
        return mongoClient.getDatabase(realm).getCollection(MongoRealmSetupReceipts.COLLECTION).find().first();
    }

    private String registeredRealm(String prefix) {
        String refName = prefix + "-" + UUID.randomUUID().toString().substring(0, 6);
        realms.add(refName);
        Realm realm = new Realm();
        realm.setRefName(refName);
        realm.setDisplayName(refName);
        realm.setDatabaseName(refName);
        realm.setEmailDomain(refName + ".example.test");
        realm.setDomainContext(new com.e2eq.framework.model.security.DomainContext(testUtils.getTestDataDomain(), refName));
        try (SecurityCallScope.Scope ignored = SecurityCallScope.openIgnoringRules()) {
            realmRepo.save(envConfigUtils.getSystemRealm(), realm);
        }
        return refName;
    }
}
