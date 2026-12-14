package com.e2eq.framework.rest.filters;

import com.e2eq.framework.exceptions.DatabaseMigrationException;
import com.e2eq.framework.model.persistent.migration.base.MigrationService;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.SecurityContext;
import com.e2eq.framework.realmsetup.RealmSetupFailedException;
import com.e2eq.framework.realmsetup.RequestRealmSetup;
import com.e2eq.framework.util.EnvConfigUtils;
import io.quarkus.logging.Log;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.ext.Provider;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Decision O1 (auth-system-decoupling): an application sets a realm up itself on the first signed-in request
 * into it, instead of waiting for another service's callback.
 *
 * <p>Runs after {@link SecurityFilter} ({@link #PRIORITY}) and only for the realm SecurityFilter built the
 * caller's context in, the realm every repository of the request then reads and writes. A request SecurityFilter
 * refuses never gets here, so naming another registered realm in {@code X-Realm} cannot set it up: registration
 * alone ({@link com.e2eq.framework.security.principal.RequestRealmAdmission}) is not access.</p>
 *
 * <p>Only with {@code quantum-realm-setup} (a {@link RequestRealmSetup} bean), only for a signed-in caller, never
 * for the system realm, never for login or the migration/repair endpoints (they stay reachable to repair a realm
 * whose setup fails). A failed setup answers the typed 503 {@code REALM_SETUP_FAILED} and records nothing, so a
 * retry runs it again. The realm is then checked as {@link MigrationCheckRequestFilter} checks it without setup
 * ({@code quantum.database.migration.enabled} turns off that check only, not setup).</p>
 */
@Provider
@Priority(RealmSetupRequestFilter.PRIORITY)
public class RealmSetupRequestFilter implements ContainerRequestFilter {

    /** After {@link SecurityFilter#SECURITY_FILTER_PRIORITY}: the caller is authorized for the realm first. */
    public static final int PRIORITY = SecurityFilter.SECURITY_FILTER_PRIORITY + 10;

    @Inject
    IdentityStoreRequestRealm identityStoreRequestRealm;

    @jakarta.ws.rs.core.Context
    jakarta.ws.rs.container.ResourceInfo resourceInfo;

    @Inject
    Instance<RequestRealmSetup> realmSetups;

    RequestRealmSetup realmSetup;

    @Inject
    SecurityIdentity identity;

    @Inject
    EnvConfigUtils envConfigUtils;

    @Inject
    MigrationService migrationService;

    @ConfigProperty(name = "quantum.database.migration.enabled", defaultValue = "true")
    boolean migrationCheckEnabled;

    @PostConstruct
    void resolveRealmSetup() {
        if (realmSetups != null && realmSetups.isResolvable()) {
            realmSetup = realmSetups.get();
        }
    }

    @Override
    public void filter(ContainerRequestContext requestContext) {
        if (realmSetup == null || requestContext.getUriInfo().getPath().contains("hello")) {
            return;
        }
        // The identity store was checked by MigrationCheckRequestFilter. No app datastore is touched.
        if (identityStoreRequestRealm != null && identityStoreRequestRealm.realm(resourceInfo).isPresent()) {
            return;
        }
        PrincipalContext caller = SecurityContext.getPrincipalContext().orElse(null);
        if (caller == null || caller.getDefaultRealm() == null || caller.getDefaultRealm().isBlank()) {
            // SecurityFilter authorized no realm for this request: nothing to set up or check.
            return;
        }
        String realm = caller.getDefaultRealm();
        if (realm.equals(envConfigUtils.getSystemRealm())) {
            return;
        }
        boolean recovery = MigrationCheckRequestFilter.exemptFromRealmCheck(requestContext);
        if (recovery) {
            // Login and the migration/repair endpoints stay reachable for a realm whose setup fails, as they do
            // for one whose migration check fails, so an administrator can repair it.
            return;
        }
        if (identity != null && !identity.isAnonymous()) {
            try {
                realmSetup.ensureSetUp(realm);
            } catch (RealmSetupFailedException e) {
                throw RealmSetupFailedProblem.of(e);
            }
        }
        if (!migrationCheckEnabled) {
            return;
        }
        try {
            migrationService.checkInitialized(realm);
        } catch (DatabaseMigrationException e) {
            Log.warnf("!! Migration check failed for realm %s: %s", realm, e.getMessage());
            throw MigrationCheckRequestFilter.realmNotMigrated(realm, e);
        }
    }
}
