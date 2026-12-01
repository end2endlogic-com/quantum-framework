package com.e2eq.framework.system.remote;

import com.e2eq.framework.system.config.QuantumModeConfig;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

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
     * The caller token the augmentor recorded on {@code request}; never the request's raw
     * {@code Authorization} header, which need not be what authenticated the caller.
     */
    static Optional<String> recordedOn(RoutingContext request) {
        Object token = request == null ? null : request.get(DirectoryCallerToken.REQUEST_ATTRIBUTE);
        return token instanceof String value && !value.isBlank() ? Optional.of(value) : Optional.empty();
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
