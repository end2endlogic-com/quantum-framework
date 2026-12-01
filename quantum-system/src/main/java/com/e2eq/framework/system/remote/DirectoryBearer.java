package com.e2eq.framework.system.remote;

import com.e2eq.framework.system.config.QuantumModeConfig;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.quarkus.vertx.http.runtime.security.QuarkusHttpUser;
import io.smallrye.mutiny.Uni;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.jwt.JsonWebToken;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The bearer every call to the directory owner carries (realm catalog and memberships alike):
 * the signed-in caller's own validated token, else the configured directory token (anonymous
 * requests, startup, scheduled work).
 *
 * <p>Where the caller's token comes from:</p>
 * <ul>
 *   <li>While the caller's identity is being built ({@link DirectoryCallerToken#augmenting()}, an
 *       X-Realm check or a delegated session's membership): the token the augmentor names. Nothing
 *       here may wait for the identity then: it is the identity being built, and an injected
 *       {@code JsonWebToken} or {@code SecurityIdentity} would wait on itself forever.</li>
 *   <li>Otherwise, in a request: the identity the request established, else (still being built)
 *       what {@link DirectoryCallerAugmentor} recorded before any augmentor ran (the caller's
 *       token, or that it has none), else (authentication on first use, nothing has read the
 *       identity yet) the request's pending identity, established now with a bounded wait. If it cannot be
 *       established the call is refused: the service's own token never stands in for a caller
 *       who presented credentials.</li>
 * </ul>
 * <p>A raw {@code Authorization} header is never forwarded: it is not necessarily what
 * authenticated the caller (a cookie may have).</p>
 */
@ApplicationScoped
public class DirectoryBearer {

    static final Duration IDENTITY_WAIT = Duration.ofSeconds(10);

    @Inject QuantumModeConfig quantumModeConfig;
    @Inject Instance<CurrentVertxRequest> currentRequest;

    /** The bearer for a directory call made now. */
    public Optional<String> current() {
        Supplier<Optional<String>> configured = () -> configured(quantumModeConfig);
        if (DirectoryCallerToken.augmenting()) {
            return DirectoryCallerToken.current().or(configured);
        }
        RoutingContext request = currentRoutingContext();
        return request == null ? configured.get() : callerOn(request, IDENTITY_WAIT, configured);
    }

    /** The bearer outside CDI: the augmenting caller's token, else the configured token. */
    public static Optional<String> withoutRequest(QuantumModeConfig config) {
        return DirectoryCallerToken.current().or(() -> configured(config));
    }

    /**
     * The caller's bearer for a directory call made in {@code request} outside identity building.
     *
     * @throws IllegalStateException when the caller's pending identity cannot be established
     */
    static Optional<String> callerOn(RoutingContext request, Duration wait, Supplier<Optional<String>> configured) {
        // The identity the request settled on wins: with several mechanisms, or a principal
        // replaced later, a value recorded during augmentation may describe another identity.
        if (request.user() instanceof QuarkusHttpUser established && established.getSecurityIdentity() != null) {
            return bearerOf(established.getSecurityIdentity(), configured);
        }
        // Still being built: what DirectoryCallerAugmentor recorded before any augmentor ran.
        Object recorded = request.get(DirectoryCallerToken.REQUEST_ATTRIBUTE);
        if (recorded instanceof String value) {
            return value.isBlank() ? configured.get() : Optional.of(value);
        }
        // Nothing has asked for the identity yet (authentication on first use): establish it now.
        if (request.get(QuarkusHttpUser.DEFERRED_IDENTITY_KEY) instanceof Uni<?> pending) {
            SecurityIdentity identity;
            try {
                identity = (SecurityIdentity) pending.await().atMost(wait);
            } catch (RuntimeException notEstablished) {
                throw new IllegalStateException("A directory call needs the caller's identity and it could not be "
                    + "established; the call is refused rather than made as this service", notEstablished);
            }
            return bearerOf(identity, configured);
        }
        return configured.get();
    }

    private static Optional<String> bearerOf(SecurityIdentity identity, Supplier<Optional<String>> configured) {
        if (identity != null && !identity.isAnonymous() && identity.getPrincipal() instanceof JsonWebToken jwt
                && jwt.getRawToken() != null && !jwt.getRawToken().isBlank()) {
            return Optional.of(jwt.getRawToken().trim());
        }
        return configured.get();
    }

    private static Optional<String> configured(QuantumModeConfig config) {
        return config == null ? Optional.empty() : config.directoryToken();
    }

    private RoutingContext currentRoutingContext() {
        try {
            if (currentRequest == null || !currentRequest.isResolvable()) {
                return null;
            }
            return currentRequest.get().getCurrent();
        } catch (RuntimeException noRequest) {
            // No active request context (for example, startup).
            return null;
        }
    }
}
