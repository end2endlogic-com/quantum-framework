package com.e2eq.framework.system;

import com.e2eq.framework.model.auth.provider.jwtToken.TokenUtils;
import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.config.HttpClientConfig;
import io.restassured.config.RestAssuredConfig;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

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
    static final List<String> DIRECTORY_AUTHORIZATIONS = new CopyOnWriteArrayList<>();
    static final HttpServer DIRECTORY = startDirectory();

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            String url = "http://localhost:" + DIRECTORY.getAddress().getPort();
            return Map.of(
                "quantum.mode", "remote",
                "quantum.directory.mode", "remote",
                "quantum.directory.base-url", url,
                "quantum.directory.token", "configured-directory-token",
                "quantum.system-service.base-url", url,
                // As quantum-ontology-service runs: authentication on first use, inside the
                // request, which is where an identity-backed JsonWebToken waits on itself.
                "quarkus.http.auth.proactive", "false"
            );
        }
    }

    /** Answers the realm lookup; records the Authorization each directory call carried. */
    private static HttpServer startDirectory() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/control/realms/", exchange -> {
                DIRECTORY_AUTHORIZATIONS.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
                String ref = exchange.getRequestURI().getPath().substring("/control/realms/".length());
                byte[] body = ("{\"refName\":\"" + ref + "\",\"displayName\":\"" + ref + "\",\"databaseName\":\"" + ref
                    + "\",\"emailDomain\":\"" + ref + ".test\",\"defaultAdminUserId\":\"admin@" + ref + ".test\","
                    + "\"deploymentType\":\"DEDICATED\",\"tenancyMode\":\"SINGLE_TENANT\",\"active\":true}")
                    .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.createContext("/", exchange -> {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void anXRealmRequestAnswersAndTheDirectoryCallCarriesTheCallersToken() throws Exception {
        String token = TokenUtils.generateUserToken("xrealm-user@" + REALM + ".test", Set.of("user"),
            TokenUtils.expiresAt(300), "https://example.com/issuer");
        DIRECTORY_AUTHORIZATIONS.clear();

        // Any answer will do; before the fix the request never answered.
        given()
            .config(RestAssuredConfig.config().httpClient(HttpClientConfig.httpClientConfig()
                .setParam("http.socket.timeout", 20_000)
                .setParam("http.connection.timeout", 5_000)))
            .header("Authorization", "Bearer " + token)
            .header("X-Realm", REALM)
            .when().get("/user/userProfile/list")
            .then().extract().statusCode();

        Assertions.assertFalse(DIRECTORY_AUTHORIZATIONS.isEmpty(), "the X-Realm was checked against the directory");
        Assertions.assertEquals("Bearer " + token, DIRECTORY_AUTHORIZATIONS.get(0),
            "the directory call carries the caller's own token");
    }
}
