package com.e2eq.framework.system.local;

import com.e2eq.framework.system.remote.DirectoryCallerToken;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The bearer a remote directory call carries, and where it is read from. */
class SystemDirectoryProducerBearerTest {

    @Test
    void theAugmentingCallersTokenWinsOverTheHeaderAndTheConfiguredToken() {
        var bearer = SystemDirectoryProducer.directoryBearer(DirectoryCallerToken::current,
            () -> "Bearer header.jwt", () -> Optional.of("configured"));

        assertEquals(Optional.of("augmenting.jwt"),
            DirectoryCallerToken.callingAs("augmenting.jwt", bearer::get));
        assertTrue(DirectoryCallerToken.current().isEmpty(), "the caller's token is named only for the work");
    }

    @Test
    void theCallersBearerFromTheRequestHeaderWinsOverTheConfiguredToken() {
        AtomicInteger configuredReads = new AtomicInteger();
        var bearer = SystemDirectoryProducer.directoryBearer(Optional::empty, () -> "Bearer caller.jwt",
            () -> { configuredReads.incrementAndGet(); return Optional.of("configured"); });

        assertEquals(Optional.of("caller.jwt"), bearer.get());
        assertEquals(0, configuredReads.get());
    }

    @Test
    void withoutACallerTheConfiguredTokenIsUsed() {
        var bearer = SystemDirectoryProducer.directoryBearer(Optional::empty, () -> null,
            () -> Optional.of("configured"));

        assertEquals(Optional.of("configured"), bearer.get());
    }

    @Test
    void withNeitherTheCallCarriesNoBearer() {
        var bearer = SystemDirectoryProducer.directoryBearer(Optional::empty, () -> null, Optional::empty);

        assertTrue(bearer.get().isEmpty());
    }

    @Test
    void onlyABearerSchemeIsForwarded() {
        assertEquals(Optional.of("abc"), SystemDirectoryProducer.bearerToken("Bearer abc"));
        assertEquals(Optional.of("abc"), SystemDirectoryProducer.bearerToken("  bearer   abc  "));
        assertTrue(SystemDirectoryProducer.bearerToken("Basic dXNlcjpwdw==").isEmpty());
        assertTrue(SystemDirectoryProducer.bearerToken("Bearer ").isEmpty());
        assertTrue(SystemDirectoryProducer.bearerToken("Bearer").isEmpty());
        assertTrue(SystemDirectoryProducer.bearerToken("").isEmpty());
        assertTrue(SystemDirectoryProducer.bearerToken(null).isEmpty());
    }

    /**
     * The directory is consulted while the caller's SecurityIdentity is still being built
     * (RolesAugmentor checks an X-Realm against the catalog). A JsonWebToken waits, without a
     * timeout, for that same identity, so reading the bearer through one hangs the request.
     */
    @Test
    void theProducerNeverReadsTheBearerThroughTheSecurityIdentity() {
        boolean injectsJwt = Arrays.stream(SystemDirectoryProducer.class.getDeclaredFields())
            .map(Field::getType)
            .anyMatch(type -> type.getName().equals("org.eclipse.microprofile.jwt.JsonWebToken")
                || type.getName().equals("io.quarkus.security.identity.SecurityIdentity"));

        assertFalse(injectsJwt, "SystemDirectoryProducer must read the bearer from the request header, "
            + "not from JsonWebToken/SecurityIdentity: the directory is called while the identity is being built");
    }
}
