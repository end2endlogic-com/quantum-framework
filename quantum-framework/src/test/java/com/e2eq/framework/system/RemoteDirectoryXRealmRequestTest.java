package com.e2eq.framework.system;

import com.e2eq.framework.model.auth.provider.jwtToken.TokenUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.config.HttpClientConfig;
import io.restassured.config.RestAssuredConfig;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static io.restassured.RestAssured.given;

/**
 * A signed-in request that names a realm (X-Realm) to a service reading its directory remotely
 * must answer. RolesAugmentor checks the X-Realm against the remote catalog while the caller's
 * SecurityIdentity is still being built; the directory call must not wait on that identity
 * (reading the bearer through JsonWebToken did, and the request hung forever).
 */
@QuarkusTest
@TestProfile(RemoteDirectoryXRealmRequestTest.Profile.class)
public class RemoteDirectoryXRealmRequestTest {

    static final String REALM = "xrealm-directory-check";
    static final StubDirectory DIRECTORY = StubDirectory.start();

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return DIRECTORY.remoteModeLazyAuth();
        }
    }

    static RestAssuredConfig bounded() {
        return RestAssuredConfig.config().httpClient(HttpClientConfig.httpClientConfig()
            .setParam("http.socket.timeout", 20_000)
            .setParam("http.connection.timeout", 5_000));
    }

    @Test
    void anXRealmRequestAnswersAndTheDirectoryCallCarriesTheCallersToken() throws Exception {
        String token = TokenUtils.generateUserToken("xrealm-user@" + REALM + ".test", Set.of("user"),
            TokenUtils.expiresAt(300), "https://example.com/issuer");
        DIRECTORY.calls.clear();

        // Any answer will do; before the fix the request never answered.
        given().config(bounded())
            .header("Authorization", "Bearer " + token)
            .header("X-Realm", REALM)
            .when().get("/user/userProfile/list")
            .then().extract().statusCode();

        var realmLookup = DIRECTORY.calls.stream()
            .filter(call -> call.path().equals("/control/realms/" + REALM)).findFirst();
        Assertions.assertTrue(realmLookup.isPresent(), "the X-Realm was checked against the directory");
        Assertions.assertEquals("Bearer " + token, realmLookup.get().authorization(),
            "the directory call carries the caller's own token");
    }
}
