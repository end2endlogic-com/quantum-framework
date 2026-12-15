package com.e2eq.framework.rest.filters;

import com.e2eq.framework.model.persistent.migration.base.MigrationService;
import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.exceptions.DatabaseMigrationException;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.util.EnvConfigUtils;
import com.e2eq.framework.system.config.SystemRealmOwnership;
import com.e2eq.framework.realmsetup.RequestRealmSetup;
import io.quarkus.logging.Log;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.ext.Provider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.jwt.JsonWebToken;

import java.io.IOException;
import java.security.Principal;
import java.util.Optional;

@Provider
public class MigrationCheckRequestFilter implements ContainerRequestFilter {

    @Inject
    IdentityStoreRequestRealm identityStoreRequestRealm;

    @jakarta.ws.rs.core.Context
    jakarta.ws.rs.container.ResourceInfo resourceInfo;

    @Inject
    SecurityIdentity identity;

    @Inject
    MigrationService migrationService;

    @Inject
    EnvConfigUtils envConfigUtils;

    @Inject
    SystemRealmOwnership systemRealmOwnership;

    @Inject
    CredentialRepo credentialRepo;

    @Inject
    JsonWebToken jwt;

    @Inject
    SessionSelectionCoordinator sessionSelection;

    @Inject
    io.vertx.ext.web.RoutingContext routingContext;

    @Inject
    com.e2eq.framework.security.principal.RemotePrincipalSettings remotePrincipalSettings;

    @Inject
    com.e2eq.framework.security.principal.RequestRealmAdmission realmAdmission;

    @Inject
    Instance<RequestRealmSetup> realmSetups;

    /**
     * The deployment's realm setup ({@code quantum-realm-setup}), or null when it carries none and an
     * unmigrated realm is refused as before.
     */
    RequestRealmSetup realmSetup;

    @ConfigProperty(name = "quantum.database.migration.enabled", defaultValue = "true")
    boolean migrationCheckEnabled;

    @ConfigProperty(name = "quantum.auth.trust-token-claims", defaultValue = "false")
    boolean trustTokenClaims;

    @ConfigProperty(name = "quantum.security.session.realm")
    Optional<String> sessionRealm = Optional.empty();

    @PostConstruct
    void resolveRealmSetup() {
        if (realmSetups != null && realmSetups.isResolvable()) {
            realmSetup = realmSetups.get();
        }
    }

    /** Typed refusal code for a request whose realm this service has not migrated. */
    public static final String REALM_NOT_MIGRATED = RealmNotMigratedProblem.REALM_NOT_MIGRATED;

    @Override
    public void filter(ContainerRequestContext requestContext) throws IOException {
        if (requestContext.getUriInfo().getPath().contains("hello")) {
            return;
        }

        Optional<String> identityRealm = identityStoreRequestRealm == null ? Optional.empty()
                : identityStoreRequestRealm.realm(resourceInfo);
        if (identityRealm.isPresent()) {
            if (migrationCheckEnabled) {
                try {
                    checkOwnedRealm(identityRealm.get());
                } catch (DatabaseMigrationException failure) {
                    throw realmNotMigrated(identityRealm.get(), failure);
                }
            }
            return;
        }

        if (realmSetup != null) {
            // The request realm is set up, then checked, by RealmSetupRequestFilter once SecurityFilter has
            // authorized the caller for it; registration alone never lets a request change a realm.
            checkBeforeRealmSetup(requestContext);
            return;
        }

        if (!migrationCheckEnabled) {
            return;
        }

        String checkedRealm = null;
        DatabaseMigrationException ex = null;
        try {
            checkedRealm = resolveMigrationRealm(requestContext);
            checkOwnedRealm(checkedRealm);
            checkedRealm = envConfigUtils.getSystemRealm();
            checkOwnedRealm(checkedRealm);
        } catch (DatabaseMigrationException e) {
            Log.warnf("!! Migration check failed for realm %s: %s", checkedRealm, e.getMessage());
            Log.warnf(" Execution of Request:%s caused this error", requestContext.getUriInfo().getPath());
            ex = e;
        }

        if (ex != null && (requestContext.getUriInfo().getPath().contains("login") ||
                  requestContext.getUriInfo().getPath().contains("migration"))) {
            try {
                checkOwnedRealm(envConfigUtils.getSystemRealm());
            } catch (DatabaseMigrationException e) {
                Log.warn("!! System Migration check failed: " + e.getMessage());
                Log.warnf(" Execution of Request:%s caused this error", requestContext.getUriInfo().getPath());
            }
            ex = null;
        }

        if (ex != null) {
            throw realmNotMigrated(checkedRealm, ex);
        }
    }

    /**
     * With {@code quantum-realm-setup}: the request realm's name is still admitted here (an unregistered or
     * reserved name is refused before anything opens it) and the system realm checked; the request realm itself
     * is set up and checked by {@link RealmSetupRequestFilter}, which runs after {@link SecurityFilter}.
     */
    void checkBeforeRealmSetup(ContainerRequestContext requestContext) {
        resolveMigrationRealm(requestContext);
        if (!migrationCheckEnabled) {
            return;
        }
        String systemRealm = envConfigUtils.getSystemRealm();
        try {
            checkOwnedRealm(systemRealm);
        } catch (DatabaseMigrationException e) {
            Log.warnf("!! Migration check failed for realm %s: %s", systemRealm, e.getMessage());
            if (!exemptFromRealmCheck(requestContext)) {
                throw realmNotMigrated(systemRealm, e);
            }
        }
    }

    /** Login and migration requests are answered even when a realm is not migrated. */
    static boolean exemptFromRealmCheck(ContainerRequestContext requestContext) {
        String path = requestContext.getUriInfo().getPath();
        return path.contains("login") || path.contains("migration");
    }

    /** The typed 409 for an unmigrated request realm ({@link RealmNotMigratedProblem}). */
    static WebApplicationException realmNotMigrated(String realm, DatabaseMigrationException cause) {
        return RealmNotMigratedProblem.of(realm, cause);
    }

    /** Remote services validate their application schema, not the control plane's schema. */
    private void checkOwnedRealm(String realm) {
        if (java.util.Objects.equals(realm, envConfigUtils.getSystemRealm())
                && !systemRealmOwnership.ownedLocally()) {
            return;
        }
        migrationService.checkInitialized(realm);
    }

    String resolveMigrationRealm(ContainerRequestContext requestContext) {
        // Anonymous selectors belong to the public handler, not datastore selection.
        // Keep configured schema checks without admitting or opening an input realm.
        if (identity == null || identity.isAnonymous()) {
            return envConfigUtils.getDefaultRealm();
        }
        // Remote mode: the realm is the one Auth resolved for this request (X-Realm included),
        // never the token's realm claim. A refusal was already answered by RemotePrincipalRefusalFilter.
        if (remotePrincipalSettings != null && remotePrincipalSettings.remote()
                && identity != null && !identity.isAnonymous()
                && identity.getPrincipal() instanceof JsonWebToken token) {
            return RemotePrincipals.resolve(remotePrincipalSettings, routingContext, token,
                    requestContext::getHeaderString, true).getDefaultRealm();
        }
        String realmOverride = sessionSelection != null && sessionSelection.enabled()
                ? sessionSelection.realm(routingContext, identity, requestContext.getHeaderString("X-Realm"),
                    sessionRealm.map(String::trim).filter(value -> !value.isEmpty()).orElse(null))
                : requestContext.getHeaderString("X-Realm");
        if (realmOverride != null && !realmOverride.isBlank()) {
            Log.debug("Realm override found: " + realmOverride);
            // Caller input (on any request, signed in or not): checking it opens its datastore,
            // which creates the database, so an unregistered or reserved name is refused first.
            return realmAdmission == null ? realmOverride : realmAdmission.admit(realmOverride);
        }

        if (trustTokenClaims && identity != null && !identity.isAnonymous()
                && identity.getPrincipal() instanceof JsonWebToken token) {
            Object kind = token.getClaim("token_type") /* DelegatedIdentityHeaders.TOKEN_TYPE_CLAIM */;
            if (kind != null && com.e2eq.framework.model.securityrules.DelegatedIdentityHeaders.SERVICE_TOKEN_TYPE
                    .equalsIgnoreCase(kind.toString())) {
                return envConfigUtils.getSystemRealm();
            }
            String selected = sessionSelection != null && sessionSelection.enabled() ? null
                    : sessionRealm.map(String::trim).filter(value -> !value.isEmpty()).orElse(null);
            if (selected != null) return selected;
            // The realm the roles augmentor resolved the identity's roles for (the signed realm on
            // this claims path), not a claim read of our own.
            String signedRealm = com.e2eq.framework.model.securityrules.PrincipalIdentityAttributes.rolesRealm(identity);
            if (signedRealm == null) {
                throw new jakarta.ws.rs.ForbiddenException("Trusted-issuer token is missing the required realm claim");
            }
            return signedRealm;
        }

        String authenticatedRealm = resolveAuthenticatedPrincipalRealm();
        if (authenticatedRealm != null && !authenticatedRealm.isBlank()) {
            Log.debugf("Using authenticated principal default realm for migration check: %s", authenticatedRealm);
            return authenticatedRealm;
        }

        return envConfigUtils.getDefaultRealm();
    }

    private String resolveAuthenticatedPrincipalRealm() {
        if (identity == null || identity.isAnonymous() || credentialRepo == null || envConfigUtils == null) {
            return null;
        }

        String systemRealm = envConfigUtils.getSystemRealm();

        Principal principal = identity.getPrincipal();
        String principalName = principal != null ? principal.getName() : null;

        String realm = realmFromCredentialLookup(principalName, systemRealm, true);
        if (realm != null) {
            return realm;
        }

        realm = realmFromCredentialLookup(principalName, systemRealm, false);
        if (realm != null) {
            return realm;
        }

        if (jwt != null) {
            try {
                String subject = jwt.getClaim("sub");
                realm = realmFromCredentialLookup(subject, systemRealm, false);
                if (realm != null) {
                    return realm;
                }
                realm = realmFromCredentialLookup(subject, systemRealm, true);
                if (realm != null) {
                    return realm;
                }
            } catch (Exception e) {
                Log.debugf("Unable to resolve JWT subject for migration realm fallback: %s", e.getMessage());
            }
        }

        return null;
    }

    private String realmFromCredentialLookup(String identityValue, String systemRealm, boolean lookupByUserId) {
        if (identityValue == null || identityValue.isBlank()) {
            return null;
        }

        try {
            Optional<CredentialUserIdPassword> credential = lookupByUserId
                ? credentialRepo.findByUserId(identityValue, systemRealm, true)
                : credentialRepo.findBySubject(identityValue, systemRealm, true);
            return credential
                .map(CredentialUserIdPassword::getDomainContext)
                .map(dc -> dc.getDefaultRealm())
                .filter(realm -> !realm.isBlank())
                .orElse(null);
        } catch (Exception e) {
            Log.debugf("Unable to resolve realm from credential lookup (%s=%s): %s",
                lookupByUserId ? "userId" : "subject",
                identityValue,
                e.getMessage());
            return null;
        }
    }
}
