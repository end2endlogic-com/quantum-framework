package com.e2eq.framework.system.local;

import com.e2eq.framework.api.system.SystemDirectory;
import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.persistent.morphia.RealmRepo;
import com.e2eq.framework.system.config.QuantumModeConfig;
import com.e2eq.framework.system.remote.DirectoryCallerToken;
import com.e2eq.framework.system.remote.RemoteSystemDirectory;
import com.e2eq.framework.system.remote.SplitSystemDirectory;
import com.e2eq.framework.util.EnvConfigUtils;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;

import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Selects the {@link SystemDirectory} implementation from the deployment mode
 * (CONTROL_PLANE_SPLIT_DESIGN.md §4). Lives in the {@code quantum-system}
 * control-plane module; an application/framework that depends on this jar
 * gets the producer via Jandex bean discovery.
 *
 * {@code quantum.directory.mode} ({@link QuantumModeConfig}), when set, decides:
 * local → the system realm DB via repos; remote → the directory owner over the
 * control-plane client, or {@link SplitSystemDirectory} when this deployment
 * still owns a system realm (embedded). When it is unset the older routing
 * applies unchanged: {@code quantum.system.directory.mode}, else
 * {@code quantum.mode} (embedded → local, remote → control-plane client).
 *
 * Remote mode fails loud until the control-plane client exists — no silent
 * fallback to local.
 */
@ApplicationScoped
public class SystemDirectoryProducer {

    @Inject RealmRepo realmRepo;
    @Inject CredentialRepo credentialRepo;
    @Inject EnvConfigUtils envConfigUtils;
    @Inject QuantumModeConfig quantumModeConfig;
    @Inject Instance<CurrentVertxRequest> currentRequest;

    @Produces
    @ApplicationScoped
    public SystemDirectory systemDirectory() {
        Optional<String> explicit = quantumModeConfig.directoryMode();
        if (explicit.isPresent()) {
            // quantum.directory.mode covers the catalog and memberships together.
            if (QuantumModeConfig.DIRECTORY_LOCAL.equals(explicit.get())) {
                return local();
            }
            // A deployment that owns a system realm keeps it for its own records and reads
            // only the realm catalog from the directory owner.
            return quantumModeConfig.isRemote() ? remote() : new SplitSystemDirectory(local(), remote());
        }
        // Unset: the older routing, as QuantumModeConfig (the one parser of the mode keys) reads it.
        return quantumModeConfig.catalogRemote() ? remote() : local();
    }

    private SystemDirectory local() {
        return new LocalSystemDirectory(realmRepo, credentialRepo, envConfigUtils);
    }

    /**
     * Phase C: realm-catalog operations go to the directory owner; identity and
     * system-realm accessors fail loud by design (JWKS validates identity; no
     * local system realm exists in tier 2).
     */
    private SystemDirectory remote() {
        return new RemoteSystemDirectory(
            quantumModeConfig.directoryBaseUrl().orElseThrow(() ->
                new IllegalStateException("quantum.directory.base-url is required for a remote directory")),
            directoryBearer(DirectoryCallerToken::current, this::inboundAuthorizationHeader,
                quantumModeConfig::directoryToken));
    }

    /**
     * The bearer a directory call carries: the caller's own token, else the configured directory
     * token (startup, scheduled work). The caller's token is the one the identity augmentor names
     * ({@link DirectoryCallerToken}) while it builds the caller's identity, else the current HTTP
     * request's {@code Authorization} header.
     *
     * <p>It is never read through an injected {@code JsonWebToken}. The directory is consulted
     * while the caller's {@code SecurityIdentity} is still being built (RolesAugmentor checks an
     * X-Realm against the catalog), and {@code JsonWebToken} waits, without a timeout, for that
     * same identity: the request would wait on itself forever.</p>
     */
    static Supplier<Optional<String>> directoryBearer(Supplier<Optional<String>> augmentingCaller,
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
            // No active request context (for example, startup). A configured service token is
            // still allowed; otherwise the remote call fails closed.
            return null;
        }
    }
}
