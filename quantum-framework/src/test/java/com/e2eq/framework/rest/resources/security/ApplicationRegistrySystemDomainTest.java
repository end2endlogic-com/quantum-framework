package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.model.persistent.morphia.ApplicationRepo;
import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.persistent.morphia.MorphiaDataStoreWrapper;
import com.e2eq.framework.model.security.Application;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.security.DomainContext;
import com.e2eq.framework.persistent.BaseRepoTest;
import com.e2eq.framework.util.SecurityUtils;
import dev.morphia.DeleteOptions;
import dev.morphia.query.filters.Filters;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The application collection is one global registry in the system data domain. A caller whose own
 * data domain is a tenant's (a service or an administrator signed in to its own realm) must find an
 * application by refName exactly as the list finds it, pass the vocabulary endpoints' registration
 * check, and be unable to create a second row with a registered refName in its own domain.
 */
@QuarkusTest
class ApplicationRegistrySystemDomainTest extends BaseRepoTest {
    private static final String APP = "registry-domain-app";
    private static final String ADMIN = "registry-domain-admin@test.example";

    @Inject ApplicationRepo applications;
    @Inject CredentialRepo credentials;
    @Inject MorphiaDataStoreWrapper stores;
    @Inject SecurityUtils securityUtils;

    @BeforeEach
    void seed() {
        try (var ignored = asSystem()) {
            applications.ensureRegistered(APP, securityUtils.getSystemDataDomain());
            CredentialUserIdPassword credential = new CredentialUserIdPassword();
            credential.setUserId(ADMIN);
            credential.setSubject(ADMIN);
            credential.setRefName(ADMIN);
            credential.setRoles(new String[]{"admin"});
            credential.setDataDomain(testUtils.getTestDataDomain());
            credential.setDomainContext(new DomainContext(testUtils.getTestDataDomain(), testUtils.getTestRealm()));
            credentials.save(testUtils.getSystemRealm(), credential);
        }
        assertNotEquals(securityUtils.getSystemDataDomain(), testUtils.getTestDataDomain(),
                "the caller's own domain must differ from the registry's for this test to mean anything");
    }

    @AfterEach
    void cleanup() {
        var system = stores.getDataStore(testUtils.getSystemRealm());
        system.find(CredentialUserIdPassword.class).filter(Filters.eq("userId", ADMIN)).delete(new DeleteOptions().multi(true));
        stores.getDataStore(applications.getSecurityContextRealmId()).find(Application.class)
                .filter(Filters.eq("refName", APP)).delete(new DeleteOptions().multi(true));
    }

    @Test
    @TestSecurity(user = ADMIN, roles = "admin")
    void readByRefNameFindsWhatTheListFinds() {
        Response list = given().queryParam("filter", "refName:\"" + APP + "\"").get("/api/security/application/list");
        assertEquals(200, list.statusCode(), list.asString());
        assertEquals(List.of(APP), list.jsonPath().getList("rows.refName"), list.asString());

        Response byRefName = given().queryParam("refName", APP).get("/api/security/application/refName");
        assertEquals(200, byRefName.statusCode(), byRefName.asString());
        assertEquals(APP, byRefName.jsonPath().getString("refName"));

        Response byPath = given().get("/api/security/application/refName/" + APP);
        assertEquals(200, byPath.statusCode(), byPath.asString());
    }

    @Test
    @TestSecurity(user = ADMIN, roles = "admin")
    void vocabularyEndpointsSeeTheRegisteredApplication() {
        Response areas = given().queryParam("applicationId", APP).get("/system/permissions/fd/areas");
        assertNotEquals("APPLICATION_UNKNOWN", areas.jsonPath().getString("code"), areas.asString());
        assertEquals(200, areas.statusCode(), areas.asString());

        Response fd = given().queryParam("applicationId", APP).get("/system/permissions/fd");
        assertEquals(200, fd.statusCode(), fd.asString());

        Response missing = given().queryParam("applicationId", "registry-domain-missing").get("/system/permissions/fd/areas");
        assertEquals(404, missing.statusCode(), missing.asString());
        assertEquals("APPLICATION_UNKNOWN", missing.jsonPath().getString("code"));
    }

    @Test
    @TestSecurity(user = ADMIN, roles = "admin")
    void aRegisteredRefNameCannotBeCreatedAgainInTheCallersDomain() {
        Response twin = given().contentType("application/json")
                .body(Map.of("refName", APP, "displayName", APP))
                .post("/api/security/application");
        assertEquals(409, twin.statusCode(), twin.asString());
        assertEquals("APPLICATION_ALREADY_REGISTERED", twin.jsonPath().getString("code"), twin.asString());

        List<Application> rows = stores.getDataStore(applications.getSecurityContextRealmId())
                .find(Application.class).filter(Filters.eq("refName", APP)).iterator().toList();
        assertEquals(1, rows.size(), "one registry row per refName");
        assertEquals(securityUtils.getSystemDataDomain(), rows.get(0).getDataDomain());
    }

    @Test
    @TestSecurity(user = ADMIN, roles = "admin")
    void aNewApplicationIsPlacedInTheSystemDomain() {
        String created = APP + "-new";
        try {
            Response response = given().contentType("application/json")
                    .body(Map.of("refName", created, "displayName", created))
                    .post("/api/security/application");
            assertEquals(200, response.statusCode(), response.asString());
            Application row = stores.getDataStore(applications.getSecurityContextRealmId())
                    .find(Application.class).filter(Filters.eq("refName", created)).first();
            assertNotNull(row);
            assertEquals(securityUtils.getSystemDataDomain(), row.getDataDomain());
        } finally {
            stores.getDataStore(applications.getSecurityContextRealmId()).find(Application.class)
                    .filter(Filters.eq("refName", created)).delete(new DeleteOptions().multi(true));
        }
    }
}
