package com.e2eq.framework.system.remote;

import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import io.vertx.ext.web.RoutingContext;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The caller is recorded on the request before any augmentor can consult the directory. */
class DirectoryCallerAugmentorTest {

    private final Map<String, Object> data = new HashMap<>();

    @Test
    void runsBeforeEveryOtherAugmentor() {
        assertEquals(Integer.MAX_VALUE, new DirectoryCallerAugmentor().priority());
    }

    @Test
    void anotherAugmentorAtMaximumPriorityIsNamed() {
        io.quarkus.security.identity.SecurityIdentityAugmentor tied = new io.quarkus.security.identity.SecurityIdentityAugmentor() {
            @Override public int priority() { return Integer.MAX_VALUE; }
            @Override public io.smallrye.mutiny.Uni<SecurityIdentity> augment(SecurityIdentity identity,
                    io.quarkus.security.identity.AuthenticationRequestContext context) {
                return io.smallrye.mutiny.Uni.createFrom().item(identity);
            }
        };
        io.quarkus.security.identity.SecurityIdentityAugmentor lower = new io.quarkus.security.identity.SecurityIdentityAugmentor() {
            @Override public io.smallrye.mutiny.Uni<SecurityIdentity> augment(SecurityIdentity identity,
                    io.quarkus.security.identity.AuthenticationRequestContext context) {
                return io.smallrye.mutiny.Uni.createFrom().item(identity);
            }
        };
        assertEquals(java.util.List.of(tied.getClass().getName()),
            DirectoryCallerAugmentor.conflicting(java.util.List.of(new DirectoryCallerAugmentor(), tied, lower)));
    }

    @Test
    void aSignedInCallersValidatedTokenIsRecorded() {
        DirectoryCallerAugmentor.record(QuarkusSecurityIdentity.builder().setPrincipal(jwt(" caller.jwt ")).build(),
            request());
        assertEquals("caller.jwt", data.get(DirectoryCallerToken.REQUEST_ATTRIBUTE));
    }

    /** A caller without a bearer is recorded too, so later directory calls never wait for its identity. */
    @Test
    void aCallerWithoutABearerIsRecordedAsSuchAndUsesTheConfiguredToken() {
        SecurityIdentity anonymous = QuarkusSecurityIdentity.builder().setAnonymous(true).build();
        DirectoryCallerAugmentor.record(anonymous, request());
        assertEquals(DirectoryCallerToken.NO_CALLER_BEARER, data.get(DirectoryCallerToken.REQUEST_ATTRIBUTE));

        // A pending identity that never completes is not waited for: the caller is already known.
        data.put(io.quarkus.vertx.http.runtime.security.QuarkusHttpUser.DEFERRED_IDENTITY_KEY,
            io.smallrye.mutiny.Uni.createFrom().nothing());
        assertEquals(Optional.of("configured"),
            DirectoryBearer.callerOn(request(), Duration.ofSeconds(30), () -> Optional.of("configured")));
    }

    @Test
    void outsideHttpNothingIsRecorded() {
        DirectoryCallerAugmentor.record(QuarkusSecurityIdentity.builder().setPrincipal(jwt("caller.jwt")).build(), null);
        assertTrue(data.isEmpty());
    }

    private static JsonWebToken jwt(String raw) {
        return (JsonWebToken) Proxy.newProxyInstance(JsonWebToken.class.getClassLoader(),
            new Class<?>[] {JsonWebToken.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getRawToken" -> raw;
                case "getName" -> "caller";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            });
    }

    private RoutingContext request() {
        return (RoutingContext) Proxy.newProxyInstance(RoutingContext.class.getClassLoader(),
            new Class<?>[] {RoutingContext.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "get" -> data.get(String.valueOf(args[0]));
                case "put" -> {
                    data.put(String.valueOf(args[0]), args[1]);
                    yield proxy;
                }
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            });
    }
}
