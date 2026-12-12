package com.e2eq.framework.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import java.nio.file.*;
import java.io.*;
import io.quarkus.test.junit.main.QuarkusMainTest;
import io.quarkus.test.junit.main.QuarkusMainLauncher;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusMainTest
class PolicyCLITest {
    @TempDir Path temp;
    @Test void exitCodeAndAllFindings() throws Exception {
        Files.writeString(temp.resolve("manifest.yaml"), "seedPack: test\nversion: 1.0.0\ndatasets:\n  - collection: policy\n    file: policies.json\n    naturalKey: [refName]\n");
        Path data = temp.resolve("policies.json");
        Files.writeString(data, "[{\"refName\":\"rules\",\"applicationId\":\"app\",\"realmRefName\":\"*\"}]");
        StringWriter output = new StringWriter();
        CommandLine cli = new CommandLine(new PolicyCLI()).setOut(new PrintWriter(output));
        assertEquals(1, cli.execute("lint", temp.toString()));
        assertTrue(output.toString().contains("BASELINE_MISSING"));
        Files.writeString(data, "[]"); assertEquals(0, cli.execute("lint", temp.toString()));
        assertNotEquals(0, cli.execute("lint", temp.resolve("absent").toString()));
    }
    @Test void packagedCommandReachesLintWithoutTokenCredentials(QuarkusMainLauncher launcher) throws Exception {
        Files.writeString(temp.resolve("manifest.yaml"), "seedPack: test\nversion: 1.0.0\ndatasets:\n  - collection: policy\n    file: policies.json\n    naturalKey: [refName]\n");
        Files.writeString(temp.resolve("policies.json"), "[]");
        packaged(launcher, 0, "policy", "lint", temp.toString());
        Files.writeString(temp.resolve("policies.json"), "[{\"refName\":\"rules\",\"applicationId\":\"app\",\"realmRefName\":\"*\"}]");
        assertTrue(packaged(launcher, 1, "policy", "lint", temp.toString()).contains("BASELINE_MISSING"));
        packaged(launcher, 2, "policy", "lint", temp.resolve("absent").toString());
    }

    @Test void packagedTokenCommandStillRequiresCredentials(QuarkusMainLauncher launcher) throws Exception {
        assertTrue(packaged(launcher, 2, "-p=unused").contains("--user"));
        assertTrue(packaged(launcher, 2, "-u", "admin").contains("--password"));
    }

    @Test void packagedTokenCommandPreservesLegacyInvocation(QuarkusMainLauncher launcher) throws Exception {
        AtomicReference<String> loginBody = new AtomicReference<>();
        AtomicReference<String> tokenBody = new AtomicReference<>();
        AtomicReference<String> realm = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/security/login", exchange -> {
            loginBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"access_token\":\"synthetic-login\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var out = exchange.getResponseBody()) { out.write(response); }
        });
        server.createContext("/security/service-token", exchange -> {
            tokenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            realm.set(exchange.getRequestHeaders().getFirst("X-Realm"));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] response = "{\"token\":\"synthetic-token\",\"userId\":\"svc-test\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var out = exchange.getResponseBody()) { out.write(response); }
        });
        server.start();
        try {
            assertTrue(packaged(launcher, 0, "-u", "admin", "-p=synthetic-password", "--kind", "delegating",
                    "--realm", "test-realm", "-d", "test worker", "--url",
                    "http://127.0.0.1:" + server.getAddress().getPort()).contains("synthetic-token"));
            ObjectMapper json = new ObjectMapper();
            assertEquals(json.readTree("{\"userId\":\"admin\",\"password\":\"synthetic-password\"}"), json.readTree(loginBody.get()));
            assertEquals(json.readTree("{\"kind\":\"delegating\",\"description\":\"test worker\"}"), json.readTree(tokenBody.get()));
            assertEquals("test-realm", realm.get());
            assertEquals("Bearer synthetic-login", authorization.get());
        } finally {
            server.stop(0);
        }
    }

    // Quarkus selects the same @QuarkusMain entry point used by quarkus-run.jar.
    // This also works during the test phase of a clean build, before the JAR exists.
    private String packaged(QuarkusMainLauncher launcher, int expectedExit, String... args) {
        var result = launcher.launch(args);
        String output = result.getOutput() + result.getErrorOutput();
        assertEquals(expectedExit, result.exitCode(), output);
        return output;
    }
}
