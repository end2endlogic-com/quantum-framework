package com.e2eq.framework.system;

import com.e2eq.framework.model.auth.provider.jwtToken.TokenUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static io.restassured.RestAssured.given;

/**
 * Any application augmentor may consult the directory while the caller's identity is being built,
 * not only RolesAugmentor. With authentication on first use that call must neither wait on the
 * identity it is helping to build nor be made as the service: it carries the caller's token.
 */
@QuarkusTest
@TestProfile(RemoteDirectoryEarlyAugmentorRequestTest.Profile.class)
public class RemoteDirectoryEarlyAugmentorRequestTest {

    static final StubDirectory DIRECTORY = StubDirectory.start();

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> config = new java.util.HashMap<>(DIRECTORY.remoteModeLazyAuth());
            config.put(DirectoryConsultingAugmentor.ENABLED, "true");
            return config;
        }
    }

    @Test
    void anEarlierAugmentorsDirectoryCallAnswersPromptlyAsTheCaller() throws Exception {
        String token = TokenUtils.generateUserToken("early-user@example.test", Set.of("user"),
            TokenUtils.expiresAt(300), "https://example.com/issuer");
        DIRECTORY.calls.clear();

        long started = System.nanoTime();
        given().config(RemoteDirectoryXRealmRequestTest.bounded())
            .header("Authorization", "Bearer " + token)
            .when().get("/user/userProfile/list")
            .then().extract().statusCode();
        long millis = (System.nanoTime() - started) / 1_000_000;

        var lookup = DIRECTORY.calls.stream()
            .filter(call -> call.path().equals("/control/realms/" + DirectoryConsultingAugmentor.REALM)).findFirst();
        Assertions.assertTrue(lookup.isPresent(), "the earlier augmentor consulted the directory: " + DIRECTORY.calls);
        Assertions.assertEquals("Bearer " + token, lookup.get().authorization(),
            "the augmentor's directory call carries the caller's token, not the service's");
        Assertions.assertTrue(millis < 8_000, "answered without waiting on its own identity (" + millis + " ms)");
    }
}
