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
 * A delegated session that moves a trusted token to another realm resolves the caller's realm
 * assignment at the directory owner while the caller's SecurityIdentity is still being built.
 * That membership call must not wait on the identity either.
 */
@QuarkusTest
@TestProfile(RemoteDirectoryDelegatedSessionRequestTest.Profile.class)
public class RemoteDirectoryDelegatedSessionRequestTest {

    static final String HOME_REALM = "delegated-home-realm";
    static final String SESSION_REALM = "delegated-session-realm";
    static final String USER_ID = "delegated-user";
    static final StubDirectory DIRECTORY = StubDirectory.start();

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> config = new HashMap<>(DIRECTORY.remoteModeLazyAuth());
            config.put("quantum.auth.trust-token-claims", "true");
            config.put("quantum.security.session.realm", SESSION_REALM);
            return config;
        }
    }

    @Test
    void aRealmSwitchAnswersAndTheMembershipCallCarriesTheCallersToken() throws Exception {
        String token = TokenUtils.generateUserToken(USER_ID + "@" + HOME_REALM + ".test", USER_ID, Set.of("user"),
            HOME_REALM, null, null, null, TokenUtils.expiresAt(300), "https://example.com/issuer");
        DIRECTORY.calls.clear();

        given().config(RemoteDirectoryXRealmRequestTest.bounded())
            .header("Authorization", "Bearer " + token)
            .header("X-Realm", SESSION_REALM)
            .when().get("/user/userProfile/list")
            .then().extract().statusCode();

        var membership = DIRECTORY.calls.stream()
            .filter(call -> call.path().equals("/control/users/" + USER_ID + "/realms")).findFirst();
        Assertions.assertTrue(membership.isPresent(),
            "the session's realm assignment was resolved at the directory; calls: " + DIRECTORY.calls);
        Assertions.assertEquals("Bearer " + token, membership.get().authorization(),
            "the membership call carries the caller's own token");
    }
}
