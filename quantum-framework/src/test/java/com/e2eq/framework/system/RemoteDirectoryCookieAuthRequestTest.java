package com.e2eq.framework.system;

import com.e2eq.framework.model.auth.provider.jwtToken.TokenUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static io.restassured.RestAssured.given;

/**
 * A caller authenticated by a cookie keeps its own identity on every directory call in the
 * request, during and after identity building. An Authorization header that did not
 * authenticate the caller is never forwarded, and the service's configured directory token never
 * stands in for a signed-in caller.
 */
@QuarkusTest
@TestProfile(RemoteDirectoryCookieAuthRequestTest.Profile.class)
public class RemoteDirectoryCookieAuthRequestTest {

    static final String REALM = "cookie-directory-check";
    static final String COOKIE = "quantum-access";
    static final StubDirectory DIRECTORY = StubDirectory.start();

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> config = new HashMap<>(DIRECTORY.remoteModeLazyAuth());
            config.put("mp.jwt.token.header", "Cookie");
            config.put("mp.jwt.token.cookie", COOKIE);
            return config;
        }
    }

    @Test
    void everyDirectoryCallCarriesTheCookieCallersToken() throws Exception {
        String token = TokenUtils.generateUserToken("cookie-user@" + REALM + ".test", Set.of("user"),
            TokenUtils.expiresAt(300), "https://example.com/issuer");
        DIRECTORY.calls.clear();

        given().config(RemoteDirectoryXRealmRequestTest.bounded())
            .cookie(COOKIE, token)
            .header("Authorization", "Bearer not-the-caller")
            .header("X-Realm", REALM)
            .when().get("/user/userProfile/list")
            .then().extract().statusCode();

        Assertions.assertTrue(DIRECTORY.calls.stream().anyMatch(call -> call.path().equals("/control/realms/" + REALM)),
            "the X-Realm was checked against the directory: " + DIRECTORY.calls);
        for (StubDirectory.Call call : DIRECTORY.calls) {
            Assertions.assertEquals("Bearer " + token, call.authorization(),
                "directory call " + call.path() + " carries the cookie caller's token (" + DIRECTORY.calls.size() + " calls)");
        }
    }

}
