package com.e2eq.framework.system.remote;

import com.e2eq.framework.system.local.SystemDirectoryProducer;
import com.e2eq.framework.system.membership.RealmMembershipService;
import org.junit.jupiter.api.Test;

import io.vertx.ext.web.RoutingContext;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The bearer every directory call carries, and where it is read from. */
class DirectoryBearerTest {

    @Test
    void theAugmentingCallersTokenWinsOverTheRecordedAndTheConfiguredToken() {
        var bearer = DirectoryBearer.resolve(DirectoryCallerToken::current,
            () -> Optional.of("recorded.jwt"), () -> Optional.of("configured"));

        assertEquals(Optional.of("augmenting.jwt"), DirectoryCallerToken.callingAs("augmenting.jwt", bearer::get));
        assertTrue(DirectoryCallerToken.current().isEmpty(), "the caller's token is named only for the work");
    }

    @Test
    void anEnclosingCallersTokenIsRestoredAfterNestedWork() {
        DirectoryCallerToken.callingAs("outer", () -> {
            DirectoryCallerToken.callingAs("inner", () -> null);
            assertEquals(Optional.of("outer"), DirectoryCallerToken.current());
            return null;
        });
        assertTrue(DirectoryCallerToken.current().isEmpty());
    }

    @Test
    void theTokenRecordedOnTheRequestWinsOverTheConfiguredToken() {
        AtomicInteger configuredReads = new AtomicInteger();
        var bearer = DirectoryBearer.resolve(Optional::empty, () -> Optional.of("caller.jwt"),
            () -> { configuredReads.incrementAndGet(); return Optional.of("configured"); });

        assertEquals(Optional.of("caller.jwt"), bearer.get());
        assertEquals(0, configuredReads.get());
    }

    @Test
    void withoutACallerTheConfiguredTokenIsUsed() {
        assertEquals(Optional.of("configured"),
            DirectoryBearer.resolve(Optional::empty, Optional::empty, () -> Optional.of("configured")).get());
        assertTrue(DirectoryBearer.resolve(Optional::empty, Optional::empty, Optional::empty).get().isEmpty());
    }

    @Test
    void afterAugmentationTheRecordedCallerTokenIsUsedNeverTheRawAuthorizationHeader() {
        // A cookie-authenticated caller whose request also carries someone else's Authorization header.
        assertEquals(Optional.of("cookie-caller.jwt"), DirectoryBearer.recordedOn(request(Map.of(
            DirectoryCallerToken.REQUEST_ATTRIBUTE, "cookie-caller.jwt"), "Bearer not-the-caller")));
        assertTrue(DirectoryBearer.recordedOn(request(Map.of(), "Bearer not-the-caller")).isEmpty(),
            "an Authorization header that did not authenticate the caller is never forwarded");
        assertTrue(DirectoryBearer.recordedOn(null).isEmpty());
    }

    /** Without the augmentor (an app on quantum-system alone), the established caller still wins. */
    @Test
    void anEstablishedIdentitysTokenIsUsedWithoutTheAugmentor() {
        var caller = io.quarkus.security.runtime.QuarkusSecurityIdentity.builder()
            .setPrincipal(jwt("established.caller.jwt")).build();
        var established = new io.quarkus.vertx.http.runtime.security.QuarkusHttpUser(caller);

        assertEquals(Optional.of("established.caller.jwt"),
            DirectoryBearer.recordedOn(request(Map.of(), "Bearer not-the-caller", established)));
        assertEquals(Optional.of("recorded.jwt"), DirectoryBearer.recordedOn(request(Map.of(
            DirectoryCallerToken.REQUEST_ATTRIBUTE, "recorded.jwt"), null, established)));
    }

    private static org.eclipse.microprofile.jwt.JsonWebToken jwt(String raw) {
        return (org.eclipse.microprofile.jwt.JsonWebToken) Proxy.newProxyInstance(
            org.eclipse.microprofile.jwt.JsonWebToken.class.getClassLoader(),
            new Class<?>[] {org.eclipse.microprofile.jwt.JsonWebToken.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getRawToken" -> raw;
                case "getName" -> "caller";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            });
    }

    private static RoutingContext request(Map<String, Object> data, String authorization) {
        return request(data, authorization, null);
    }

    private static RoutingContext request(Map<String, Object> data, String authorization, Object user) {
        var http = (io.vertx.core.http.HttpServerRequest) Proxy.newProxyInstance(
            io.vertx.core.http.HttpServerRequest.class.getClassLoader(),
            new Class<?>[] {io.vertx.core.http.HttpServerRequest.class},
            (p, m, a) -> "getHeader".equals(m.getName()) ? authorization : null);
        return (RoutingContext) Proxy.newProxyInstance(RoutingContext.class.getClassLoader(),
            new Class<?>[] {RoutingContext.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "get" -> data.get(String.valueOf(args[0]));
                case "request" -> http;
                case "user" -> user;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            });
    }

    /**
     * The directory is consulted while the caller's SecurityIdentity is still being built (an
     * X-Realm check, a delegated session's membership). A JsonWebToken or SecurityIdentity waits,
     * without a timeout, for that same identity, so no directory caller may read the bearer there.
     */
    @Test
    void noDirectoryCallerReadsTheBearerThroughTheSecurityIdentity() {
        for (Class<?> caller : new Class<?>[] {SystemDirectoryProducer.class, RealmMembershipService.class,
                DirectoryBearer.class}) {
            boolean identityBacked = Arrays.stream(caller.getDeclaredFields())
                .map(Field::getType)
                .anyMatch(type -> type.getName().equals("org.eclipse.microprofile.jwt.JsonWebToken")
                    || type.getName().equals("io.quarkus.security.identity.SecurityIdentity"));
            assertFalse(identityBacked, caller.getSimpleName() + " must take its bearer from DirectoryBearer, "
                + "not from JsonWebToken/SecurityIdentity: the directory is called while the identity is being built");
        }
    }
}
