package com.e2eq.framework.system;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A directory owner for tests: answers realm lookups and a user's realm assignments, and records
 * the path and Authorization of every call.
 */
final class StubDirectory {

    record Call(String path, String authorization) {
    }

    final HttpServer server;
    final List<Call> calls = new CopyOnWriteArrayList<>();

    private StubDirectory(HttpServer server) {
        this.server = server;
    }

    static StubDirectory start() {
        try {
            StubDirectory stub = new StubDirectory(HttpServer.create(new InetSocketAddress("localhost", 0), 0));
            stub.server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                stub.calls.add(new Call(path, String.valueOf(exchange.getRequestHeaders().getFirst("Authorization"))));
                String body;
                if (path.startsWith("/control/users/") && path.endsWith("/realms")) {
                    body = "[]";
                } else if (path.startsWith("/control/realms/") && path.indexOf('/', "/control/realms/".length()) < 0) {
                    String ref = path.substring("/control/realms/".length());
                    body = "{\"refName\":\"" + ref + "\",\"displayName\":\"" + ref + "\",\"databaseName\":\"" + ref
                        + "\",\"emailDomain\":\"" + ref + ".test\",\"defaultAdminUserId\":\"admin@" + ref + ".test\","
                        + "\"deploymentType\":\"DEDICATED\",\"tenancyMode\":\"SINGLE_TENANT\",\"active\":true}";
                } else {
                    exchange.sendResponseHeaders(404, -1);
                    exchange.close();
                    return;
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            stub.server.start();
            return stub;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    /** Remote mode reading the directory here, authenticating on first use inside the request. */
    Map<String, String> remoteModeLazyAuth() {
        return Map.of(
            "quantum.mode", "remote",
            "quantum.directory.mode", "remote",
            "quantum.directory.base-url", url(),
            "quantum.directory.token", "configured-directory-token",
            "quantum.system-service.base-url", url(),
            // As quantum-ontology-service runs: authentication on first use, inside the request,
            // which is where an identity-backed JsonWebToken waits on itself.
            "quarkus.http.auth.proactive", "false"
        );
    }
}
