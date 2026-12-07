package com.e2eq.framework.system.remote;

import com.e2eq.framework.system.local.SystemDirectoryProducer;
import com.e2eq.framework.system.membership.RealmMembershipService;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import io.quarkus.vertx.http.runtime.security.QuarkusHttpUser;
import io.smallrye.mutiny.Uni;
import io.vertx.ext.web.RoutingContext;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The bearer every directory call carries, and where it is read from. */
class DirectoryBearerTest {

    private static final Supplier<Optional<String>> CONFIGURED = () -> Optional.of("configured");
    private static final Duration WAIT = Duration.ofMillis(200);

    // ------------------------------------------------------------------ while the identity is built

    @Test
    void whileAugmentingTheCallersTokenIsUsedAndNothingWaits() {
        assertEquals(Optional.of("augmenting.jwt"),
            DirectoryCallerToken.callingAs("augmenting.jwt", () -> DirectoryBearer.withoutRequest(null)));
        assertTrue(DirectoryCallerToken.callingAs(null, DirectoryCallerToken::augmenting),
            "a caller without a bearer still marks the identity as being built, so nothing waits on it");
        assertFalse(DirectoryCallerToken.augmenting(), "marked only for the work");
        assertTrue(DirectoryCallerToken.current().isEmpty());
    }

    @Test
    void anEnclosingCallerIsRestoredAfterNestedWork() {
        DirectoryCallerToken.callingAs("outer", () -> {
            DirectoryCallerToken.callingAs("inner", () -> null);
            assertEquals(Optional.of("outer"), DirectoryCallerToken.current());
            return null;
        });
        assertFalse(DirectoryCallerToken.augmenting());
    }

    // ------------------------------------------------------------------ later in the request

    @Test
    void theRecordedCallerWinsAndARawAuthorizationHeaderIsNeverForwarded() {
        assertEquals(Optional.of("cookie-caller.jwt"), DirectoryBearer.callerOn(request(Map.of(
            DirectoryCallerToken.REQUEST_ATTRIBUTE, "cookie-caller.jwt"), "Bearer not-the-caller", null), WAIT, CONFIGURED));
        assertEquals(Optional.of("configured"),
            DirectoryBearer.callerOn(request(Map.of(), "Bearer not-the-caller", null), WAIT, CONFIGURED),
            "an Authorization header that authenticated no one is never forwarded");
    }

    /** Without the augmentor (an app on quantum-system alone), the established caller still wins. */
    @Test
    void anEstablishedCallersTokenIsUsedWithoutTheAugmentor() {
        var established = new QuarkusHttpUser(signedIn("established.jwt"));
        assertEquals(Optional.of("established.jwt"),
            DirectoryBearer.callerOn(request(Map.of(), "Bearer not-the-caller", established), WAIT, CONFIGURED));
    }

    /**
     * The identity the request settled on wins over a value recorded during augmentation, which
     * may describe another mechanism's identity (inclusive authentication) or a replaced principal.
     */
    @Test
    void theEstablishedCallerWinsOverAStaleRecordedValue() {
        var established = new QuarkusHttpUser(signedIn("final.jwt"));
        assertEquals(Optional.of("final.jwt"), DirectoryBearer.callerOn(request(Map.of(
            DirectoryCallerToken.REQUEST_ATTRIBUTE, DirectoryCallerToken.NO_CALLER_BEARER), null, established), WAIT, CONFIGURED));
        assertEquals(Optional.of("final.jwt"), DirectoryBearer.callerOn(request(Map.of(
            DirectoryCallerToken.REQUEST_ATTRIBUTE, "other-mechanism.jwt"), null, established), WAIT, CONFIGURED));
    }

    /** Authentication on first use: nothing has read the identity yet, so it is established now. */
    @Test
    void aPendingIdentityIsEstablishedRatherThanReplacedByTheServiceToken() {
        AtomicInteger subscriptions = new AtomicInteger();
        Uni<SecurityIdentity> pending = Uni.createFrom().item(() -> {
            subscriptions.incrementAndGet();
            return signedIn("lazy.jwt");
        });
        assertEquals(Optional.of("lazy.jwt"), DirectoryBearer.callerOn(
            request(Map.of(QuarkusHttpUser.DEFERRED_IDENTITY_KEY, pending), null, null), WAIT, CONFIGURED));
        assertEquals(1, subscriptions.get());
    }

    @Test
    void anAnonymousRequestUsesTheConfiguredToken() {
        Uni<SecurityIdentity> anonymous = Uni.createFrom().item(QuarkusSecurityIdentity.builder()
            .setAnonymous(true).build());
        assertEquals(Optional.of("configured"), DirectoryBearer.callerOn(
            request(Map.of(QuarkusHttpUser.DEFERRED_IDENTITY_KEY, anonymous), null, null), WAIT, CONFIGURED));
        assertEquals(Optional.of("configured"), DirectoryBearer.callerOn(request(Map.of(), null, null), WAIT, CONFIGURED));
    }

    @Test
    void aCallerWhoseIdentityCannotBeEstablishedIsRefusedNotServedAsTheService() {
        Uni<SecurityIdentity> never = Uni.createFrom().nothing();
        assertThrows(IllegalStateException.class, () -> DirectoryBearer.callerOn(
            request(Map.of(QuarkusHttpUser.DEFERRED_IDENTITY_KEY, never), null, null), WAIT, CONFIGURED));

        Uni<SecurityIdentity> rejected = Uni.createFrom().failure(new SecurityException("bad token"));
        assertThrows(IllegalStateException.class, () -> DirectoryBearer.callerOn(
            request(Map.of(QuarkusHttpUser.DEFERRED_IDENTITY_KEY, rejected), null, null), WAIT, CONFIGURED));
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

    // ------------------------------------------------------------------ fixtures

    private static SecurityIdentity signedIn(String raw) {
        return QuarkusSecurityIdentity.builder().setPrincipal(jwt(raw)).build();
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

    private static RoutingContext request(Map<String, Object> data, String authorization, Object user) {
        Map<String, Object> values = new HashMap<>(data);
        var http = (io.vertx.core.http.HttpServerRequest) Proxy.newProxyInstance(
            io.vertx.core.http.HttpServerRequest.class.getClassLoader(),
            new Class<?>[] {io.vertx.core.http.HttpServerRequest.class},
            (p, m, a) -> "getHeader".equals(m.getName()) ? authorization : null);
        return (RoutingContext) Proxy.newProxyInstance(RoutingContext.class.getClassLoader(),
            new Class<?>[] {RoutingContext.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "get" -> values.get(String.valueOf(args[0]));
                case "request" -> http;
                case "user" -> user;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            });
    }
}
