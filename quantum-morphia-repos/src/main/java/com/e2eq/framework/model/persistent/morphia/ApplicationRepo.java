package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.security.Application;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * Global application registry. Like credential, policy, and realm records,
 * applications are a system-plane resource: the {@code application} collection
 * exists ONLY in the configured identity store (the system realm by default). Pinning
 * both default and explicit storage realms here makes every inherited repo path — including
 * the generic {@code ApplicationResource} CRUD — read and write that single
 * registry regardless of the caller's request realm or X-Realm override.
 */
@ApplicationScoped
public class ApplicationRepo extends IdentityMorphiaRepo<Application> {

    @Override
    public String getSecurityContextRealmId() {
        return identityStoreRealm.filter(value -> !value.isBlank()).map(String::trim)
            .orElseGet(() -> envConfigUtils.getSystemRealm());
    }

    @Override
    protected String resolveStorageRealm(String requestedRealm) {
        // The application catalog is system-owned even for explicit-realm CRUD overloads.
        return getSecurityContextRealmId();
    }

    /**
     * Rule-free lookup for bootstrap/provisioning paths that run before or
     * outside a principal security context (mirrors the credential/realm repos).
     */
    public java.util.Optional<Application> findByRefNameWithIgnoreRules(String refName) {
        if (refName == null || refName.isBlank()) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.ofNullable(
            morphiaDataStoreWrapper.getDataStore(getSecurityContextRealmId())
                .find(Application.class)
                .filter(dev.morphia.query.filters.Filters.eq("refName", refName.trim()))
                .first());
    }

    /**
     * Every registered application, rule-free: identity-pack admission compares a new
     * declaration against all of them (which realms they declare), whatever their lifecycle
     * state, and runs at startup with no principal.
     */
    public java.util.List<Application> findAllWithIgnoreRules() {
        try (var cursor = morphiaDataStoreWrapper.getDataStore(getSecurityContextRealmId())
                .find(Application.class)
                .iterator()) {
            return cursor.toList();
        }
    }

    /**
     * Applications in a lifecycle state the public catalog lists, rule-free: the signed-out
     * catalog has no principal. Callers expose only {@code ApplicationCatalogEntry} fields.
     */
    public java.util.List<Application> findCataloguedWithIgnoreRules() {
        java.util.List<String> states = java.util.Arrays.stream(
                com.e2eq.framework.model.security.ApplicationLifecycleState.values())
            .filter(com.e2eq.framework.model.security.ApplicationLifecycleState::catalogued)
            .map(Enum::name)
            .toList();
        try (var cursor = morphiaDataStoreWrapper.getDataStore(getSecurityContextRealmId())
                .find(Application.class)
                .filter(dev.morphia.query.filters.Filters.in("lifecycleState", states))
                .iterator()) {
            return cursor.toList();
        }
    }

    /**
     * Idempotently registers an application in the global registry (system
     * realm). Provisioning uses this so creating a realm for a new application
     * also creates the application record — the registry is derived from use,
     * never hand-maintained.
     */
    public Application ensureRegistered(String refName,
                                        com.e2eq.framework.model.persistent.base.DataDomain dataDomain) {
        java.util.Optional<Application> existing = findByRefNameWithIgnoreRules(refName);
        if (existing.isPresent()) {
            Application application = existing.get();
            if (!java.util.Objects.equals(application.getDataDomain(), dataDomain)) {
                // Applications are global system-plane records. Converge legacy rows that were
                // stamped with an application/realm tenant domain; otherwise ordinary policy
                // filtering makes the registry appear empty to valid system-realm principals.
                application.setDataDomain(dataDomain);
                return save(getSecurityContextRealmId(), application);
            }
            return application;
        }
        Application application = new Application();
        application.setRefName(refName.trim());
        application.setDisplayName(refName.trim());
        application.setDataDomain(dataDomain);
        return save(getSecurityContextRealmId(), application);
    }
}
