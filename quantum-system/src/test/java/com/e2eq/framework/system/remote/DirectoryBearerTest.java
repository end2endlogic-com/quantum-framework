package com.e2eq.framework.system.remote;

import com.e2eq.framework.system.local.SystemDirectoryProducer;
import com.e2eq.framework.system.membership.RealmMembershipService;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The bearer every directory call carries, and where it is read from. */
class DirectoryBearerTest {

    @Test
    void theAugmentingCallersTokenWinsOverTheHeaderAndTheConfiguredToken() {
        var bearer = DirectoryBearer.resolve(DirectoryCallerToken::current,
            () -> "Bearer header.jwt", () -> Optional.of("configured"));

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
    void theRequestHeaderBearerWinsOverTheConfiguredToken() {
        AtomicInteger configuredReads = new AtomicInteger();
        var bearer = DirectoryBearer.resolve(Optional::empty, () -> "Bearer caller.jwt",
            () -> { configuredReads.incrementAndGet(); return Optional.of("configured"); });

        assertEquals(Optional.of("caller.jwt"), bearer.get());
        assertEquals(0, configuredReads.get());
    }

    @Test
    void withoutACallerTheConfiguredTokenIsUsed() {
        assertEquals(Optional.of("configured"),
            DirectoryBearer.resolve(Optional::empty, () -> null, () -> Optional.of("configured")).get());
        assertTrue(DirectoryBearer.resolve(Optional::empty, () -> null, Optional::empty).get().isEmpty());
    }

    @Test
    void onlyABearerSchemeIsForwarded() {
        assertEquals(Optional.of("abc"), DirectoryBearer.bearerToken("Bearer abc"));
        assertEquals(Optional.of("abc"), DirectoryBearer.bearerToken("  bearer   abc  "));
        assertTrue(DirectoryBearer.bearerToken("Basic dXNlcjpwdw==").isEmpty());
        assertTrue(DirectoryBearer.bearerToken("Bearer ").isEmpty());
        assertTrue(DirectoryBearer.bearerToken("Bearer").isEmpty());
        assertTrue(DirectoryBearer.bearerToken("").isEmpty());
        assertTrue(DirectoryBearer.bearerToken(null).isEmpty());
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
