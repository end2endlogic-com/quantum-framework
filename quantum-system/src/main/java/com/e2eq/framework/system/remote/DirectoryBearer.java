package com.e2eq.framework.system.remote;

import com.e2eq.framework.system.config.QuantumModeConfig;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.quarkus.vertx.http.runtime.security.QuarkusHttpUser;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.jwt.JsonWebToken;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * The bearer every call to the directory owner carries (realm catalog and memberships alike):
 * the caller's own token, else the configured directory token (startup, scheduled work).
 *
 * <p>The caller's token is the validated one the identity augmentor names ({@link
 * DirectoryCallerToken}): while it builds the caller's identity, and afterwards from the request
 * attribute it records, whether the token arrived in a header or a cookie. A raw
 * {@code Authorization} header is never forwarded: it is not necessarily what authenticated the
 * caller. The token is never read through an injected {@code JsonWebToken} or {@code SecurityIdentity}:
 * the directory is consulted while the caller's identity is still being built (an X-Realm check,
 * a delegated session's membership), and those wait, without a timeout, for that same identity,
 * so the request would wait on itself forever.</p>
 */
@ApplicationScoped
public class DirectoryBearer {

    @Inject QuantumModeConfig quantumModeConfig;
    @Inject Instance<CurrentVertxRequest> currentRequest;

    /** The bearer for a directory call made now. */
    public Optional<String> current() {
        return resolve(DirectoryCallerToken::current, this::requestCallerToken,
            () -> quantumModeConfig == null ? Optional.empty() : quantumModeConfig.directoryToken()).get();
    }

    /** The bearer outside CDI: the augmenting caller's token, else the configured token. */
    public static Optional<String> withoutRequest(QuantumModeConfig config) {
        return resolve(DirectoryCallerToken::current, Optional::empty,
            () -> config == null ? Optional.empty() : config.directoryToken()).get();
    }

    static Supplier<Optional<String>> resolve(Supplier<Optional<String>> augmentingCaller,
                                              Supplier<Optional<String>> requestCaller,
                                              Supplier<Optional<String>> configuredToken) {
        return () -> {
            Optional<String> caller = augmentingCaller.get();
            if (caller.isPresent()) {
                return caller;
            }
            Optional<String> recorded = requestCaller.get();
            return recorded.isPresent() ? recorded : configuredToken.get();
        };
    }

    /**
     * The caller's validated token on {@code request}: the one the augmentor recorded, else the
     * token of the identity the request has already established (with or without that augmentor).
     * Reading an established identity never triggers or waits on authentication: it is set on the
     * request only once the identity is built. Never the request's raw {@code Authorization}
     * header, which need not be what authenticated the caller.
     */
    static Optional<String> recordedOn(RoutingContext request) {
        if (request == null) {
            return Optional.empty();
        }
        Object recorded = request.get(DirectoryCallerToken.REQUEST_ATTRIBUTE);
        if (recorded instanceof String value && !value.isBlank()) {
            return Optional.of(value);
        }
        if (request.user() instanceof QuarkusHttpUser established
                && established.getSecurityIdentity() != null
                && established.getSecurityIdentity().getPrincipal() instanceof JsonWebToken jwt) {
            String raw = jwt.getRawToken();
            return raw == null || raw.isBlank() ? Optional.empty() : Optional.of(raw.trim());
        }
        return Optional.empty();
    }

    private Optional<String> requestCallerToken() {
        try {
            if (currentRequest == null || !currentRequest.isResolvable()) {
                return Optional.empty();
            }
            return recordedOn(currentRequest.get().getCurrent());
        } catch (RuntimeException noRequest) {
            // No active request context (for example, startup).
            return Optional.empty();
        }
    }
}
