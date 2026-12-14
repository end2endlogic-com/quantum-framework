package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.persistent.base.UnversionedBaseModel;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import java.util.Optional;

/** Identity and access-management storage placement is independent of the caller's authorization realm and tenant.
 * Explicit Datastore/session overloads remain owned by trusted transactional callers.
 */
public abstract class IdentityMorphiaRepo<T extends UnversionedBaseModel> extends MorphiaRepo<T> {
    @ConfigProperty(name = "quantum.security.identity-store-realm")
    Optional<String> identityStoreRealm = Optional.empty();

    @Override
    public String getSecurityContextRealmId() {
        return identityStoreRealm.filter(value -> !value.isBlank()).map(String::trim)
                .orElseGet(super::getSecurityContextRealmId);
    }

    String resolveIdentityStoreRealm(String requestedRealm) {
        return identityStoreRealm.filter(value -> !value.isBlank()).map(String::trim).orElse(requestedRealm);
    }

    @Override
    protected String resolveStorageRealm(String requestedRealm) {
        return resolveIdentityStoreRealm(requestedRealm);
    }
}
