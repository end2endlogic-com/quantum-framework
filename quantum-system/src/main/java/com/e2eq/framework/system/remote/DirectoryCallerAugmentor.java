package com.e2eq.framework.system.remote;

import io.quarkus.security.identity.AuthenticationRequestContext;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.identity.SecurityIdentityAugmentor;
import io.quarkus.vertx.http.runtime.security.HttpSecurityUtils;
import io.smallrye.mutiny.Uni;
import io.vertx.ext.web.RoutingContext;
import io.quarkus.logging.Log;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import org.eclipse.microprofile.jwt.JsonWebToken;

import java.util.List;
import java.util.Map;

/**
 * Runs before every other identity augmentor and records on the request which bearer this
 * caller's directory calls carry: its validated token, or {@link
 * DirectoryCallerToken#NO_CALLER_BEARER} when it has none (anonymous, or not a JWT).
 *
 * <p>Any augmentor may consult the directory while the caller's identity is being built. With
 * authentication on first use, a directory call that found no caller recorded would have to wait
 * for that identity, which cannot complete until the augmentor making the call returns. Recording
 * the caller first means no directory call made during augmentation ever waits.</p>
 */
@ApplicationScoped
public class DirectoryCallerAugmentor implements SecurityIdentityAugmentor {

    /**
     * Another augmentor at the same, maximum priority may run first; if it consults the directory
     * under authentication on first use, that call waits for the caller's identity and is refused
     * after a bounded wait. Name such augmentors at startup instead of leaving it to a request.
     */
    void diagnoseTies(@Observes StartupEvent started, Instance<SecurityIdentityAugmentor> augmentors) {
        List<String> tied = conflicting(augmentors.stream().toList());
        if (!tied.isEmpty()) {
            Log.warnf("DIRECTORY_CALLER_AUGMENTOR_TIED: %s share priority Integer.MAX_VALUE with %s and may run before "
                + "the caller is recorded; a directory call they make under lazy authentication is refused. Give them "
                + "a lower priority.", tied, DirectoryCallerAugmentor.class.getSimpleName());
        }
    }

    static List<String> conflicting(List<SecurityIdentityAugmentor> augmentors) {
        return augmentors.stream()
            .filter(augmentor -> !(augmentor instanceof DirectoryCallerAugmentor))
            .filter(augmentor -> augmentor.priority() == Integer.MAX_VALUE)
            .map(augmentor -> augmentor.getClass().getName())
            .toList();
    }

    @Override
    public int priority() {
        return Integer.MAX_VALUE;
    }

    @Override
    public Uni<SecurityIdentity> augment(SecurityIdentity identity, AuthenticationRequestContext context) {
        return Uni.createFrom().item(identity);
    }

    @Override
    public Uni<SecurityIdentity> augment(SecurityIdentity identity, AuthenticationRequestContext context,
                                         Map<String, Object> attributes) {
        record(identity, HttpSecurityUtils.getRoutingContextAttribute(attributes));
        return Uni.createFrom().item(identity);
    }

    static void record(SecurityIdentity identity, RoutingContext request) {
        if (request == null || identity == null) {
            return;
        }
        String raw = !identity.isAnonymous() && identity.getPrincipal() instanceof JsonWebToken jwt
                ? jwt.getRawToken() : null;
        request.put(DirectoryCallerToken.REQUEST_ATTRIBUTE,
                raw == null || raw.isBlank() ? DirectoryCallerToken.NO_CALLER_BEARER : raw.trim());
    }
}
