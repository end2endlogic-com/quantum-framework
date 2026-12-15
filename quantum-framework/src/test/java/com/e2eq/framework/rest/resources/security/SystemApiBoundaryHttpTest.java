package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.persistent.BaseRepoTest;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import org.junit.jupiter.api.Test;
import static io.restassured.RestAssured.given;

/** Real routing and role enforcement; deliberately invalid input prevents platform mutations. */
@QuarkusTest
class SystemApiBoundaryHttpTest extends BaseRepoTest {
    @jakarta.inject.Inject com.e2eq.framework.model.persistent.morphia.CredentialRepo credentials;
    @jakarta.inject.Inject com.e2eq.framework.model.persistent.morphia.MorphiaDataStoreWrapper stores;

    @org.junit.jupiter.api.BeforeEach void seedIdentities() {
        try (var ignored = asSystem()) {
            for (String[] entry : new String[][]{{"platform-operator", "system"}, {"tenant-admin", "admin"}, {"realm-superuser", "superuser"}}) {
                var credential = new com.e2eq.framework.model.security.CredentialUserIdPassword();
                credential.setRefName(entry[0]);
                credential.setUserId(entry[0]);
                credential.setSubject(entry[0]);
                credential.setRoles(new String[]{"user", entry[1]});
                credential.setDataDomain(testUtils.getTestDataDomain());
                credential.setDomainContext(new com.e2eq.framework.model.security.DomainContext(testUtils.getTestDataDomain(), testUtils.getTestRealm()));
                credentials.save(testUtils.getSystemRealm(), credential);
            }
        }
    }

    @org.junit.jupiter.api.AfterEach void cleanupIdentities() {
        stores.getDataStore(testUtils.getSystemRealm())
            .find(com.e2eq.framework.model.security.CredentialUserIdPassword.class)
            .filter(dev.morphia.query.filters.Filters.in("userId", java.util.List.of("platform-operator", "tenant-admin", "realm-superuser")))
            .delete(new dev.morphia.DeleteOptions().multi(true));
    }

    private void denied() {
        given().get("/security/realm/accessible").then().statusCode(403);
        given().contentType("application/json").body("{\"userId\":\"tenant-admin\",\"realmRegEx\":\".*\"}")
                .put("/security/credential-access").then().statusCode(403);
        given().put("/user/credentials/accountType/not-an-id").then().statusCode(403);
        given().delete("/security/realm/id/not-an-id").then().statusCode(403);
        given().delete("/api/security/application/id/not-an-id").then().statusCode(403);
        given().contentType("application/json").body("{}")
                .post("/admin/tenants").then().statusCode(403);
    }

    @Test @TestSecurity(user = "platform-operator", roles = "system")
    void systemReachesValidationBeforeAnyMutation() {
        given().get("/security/realm/accessible").then().statusCode(400);
        given().put("/user/credentials/accountType/not-an-id").then().statusCode(400);
    }

    @Test @TestSecurity(user = "platform-operator", roles = "system")
    void systemChangesCredentialAccessOnlyThroughDedicatedEndpoint() {
        given().contentType("application/json").body("{\"userId\":\"tenant-admin\",\"realmRegEx\":\".*\"}")
                .put("/security/credential-access").then().statusCode(204);
        try (var ignored = asSystem()) {
            org.junit.jupiter.api.Assertions.assertEquals(".*", credentials.findByUserId("tenant-admin").orElseThrow().getRealmRegEx());
        }
        given().contentType("application/json").body("{\"userId\":\"tenant-admin\"}")
                .put("/security/credential-access").then().statusCode(204);
        try (var ignored = asSystem()) {
            org.junit.jupiter.api.Assertions.assertNull(credentials.findByUserId("tenant-admin").orElseThrow().getRealmRegEx());
        }
    }

    @Test @TestSecurity(user = "platform-operator", roles = "system")
    void generalGrantInputsRefuseEvenSystemCaller() {
        for (String path : java.util.List.of("/security/user-realm-roles", "/user/usergroup", "/user/credentials")) {
            given().contentType("application/json").body("{\"roles\":[\"system\"]}")
                    .post(path).then().statusCode(400).body("code", org.hamcrest.Matchers.equalTo("PROTECTED_ROLE_DEDICATED_ENDPOINT"));
        }
        given().contentType("application/json").body("{\"roles\":[\"SYSTEM\"]}")
                .put("/api/security/userAppRole").then().statusCode(400).body("code", org.hamcrest.Matchers.equalTo("PROTECTED_ROLE_DEDICATED_ENDPOINT"));
        given().contentType("application/json").body("{\"grantedRoles\":[\"system\"]}")
                .post("/access/invites").then().statusCode(400).body("code", org.hamcrest.Matchers.equalTo("PROTECTED_ROLE_DEDICATED_ENDPOINT"));
        given().contentType("application/json").body("{\"realmRegEx\":\".*\"}")
                .post("/user/credentials").then().statusCode(400).body("code", org.hamcrest.Matchers.equalTo("CREDENTIAL_ACCESS_DEDICATED_ENDPOINT"));
    }

    @Test @TestSecurity(user = "tenant-admin", roles = {"user", "admin"})
    void tenantAdminCannotCreateSystemGroupOrDirectAdminGrant() {
        given().contentType("application/json").body("{\"roles\":[\"system\"]}")
            .post("/user/usergroup").then().statusCode(400)
            .body("code", org.hamcrest.Matchers.equalTo("PROTECTED_ROLE_DEDICATED_ENDPOINT"));
        for (String path : java.util.List.of("/security/user-realm-roles", "/user/credentials")) {
            given().contentType("application/json").body("{\"roles\":[\"admin\"]}")
                .post(path).then().statusCode(400)
                .body("code", org.hamcrest.Matchers.equalTo("PROTECTED_ROLE_DEDICATED_ENDPOINT"))
                .body("message", org.hamcrest.Matchers.containsString("/security/admin-role"));
        }
    }

    @Test @TestSecurity(user = "tenant-admin", roles = {"user", "admin"})
    void tenantAdminCannotUsePlatformOperations() { denied(); }

    @Test @TestSecurity(user = "realm-superuser", roles = {"user", "superuser"})
    void realmSuperuserCannotUsePlatformOperations() { denied(); }
}
