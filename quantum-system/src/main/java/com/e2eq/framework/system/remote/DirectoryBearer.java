package com.e2eq.framework.system.remote;

import com.e2eq.framework.system.config.QuantumModeConfig;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The bearer every call to the directory owner carries (realm catalog and memberships alike):
 * the caller's own token, else the configured directory token (startup, scheduled work).
 *
 * <p>The caller's token is the one the identity augmentor names ({@link DirectoryCallerToken})
 * while it builds the caller's identity, else the current HTTP request's {@code Authorization}
 * bearer. It is never read through an injected {@code JsonWebToken} or {@code SecurityIdentity}:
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
        return resolve(DirectoryCallerToken::current, this::inboundAuthorizationHeader,
            () -> quantumModeConfig == null ? Optional.empty() : quantumModeConfig.directoryToken()).get();
    }

    /** The bearer outside CDI: the augmenting caller's token, else the configured token. */
    public static Optional<String> withoutRequest(QuantumModeConfig config) {
        return resolve(DirectoryCallerToken::current, () -> null,
            () -> config == null ? Optional.empty() : config.directoryToken()).get();
    }

    static Supplier<Optional<String>> resolve(Supplier<Optional<String>> augmentingCaller,
                                              Supplier<String> authorizationHeader,
                                              Supplier<Optional<String>> configuredToken) {
        return () -> {
            Optional<String> caller = augmentingCaller.get();
            if (caller.isPresent()) {
                return caller;
            }
            Optional<String> inbound = bearerToken(authorizationHeader.get());
            return inbound.isPresent() ? inbound : configuredToken.get();
        };
    }

    static Optional<String> bearerToken(String authorization) {
        if (authorization == null) {
            return Optional.empty();
        }
        String value = authorization.trim();
        int space = value.indexOf(' ');
        if (space <= 0 || !"bearer".equals(value.substring(0, space).toLowerCase(Locale.ROOT))) {
            return Optional.empty();
        }
        String token = value.substring(space + 1).trim();
        return token.isEmpty() ? Optional.empty() : Optional.of(token);
    }

    private String inboundAuthorizationHeader() {
        try {
            if (currentRequest == null || !currentRequest.isResolvable()) {
                return null;
            }
            RoutingContext request = currentRequest.get().getCurrent();
            return request == null ? null : request.request().getHeader("Authorization");
        } catch (RuntimeException noRequest) {
            // No active request context (for example, startup).
            return null;
        }
    }
}
