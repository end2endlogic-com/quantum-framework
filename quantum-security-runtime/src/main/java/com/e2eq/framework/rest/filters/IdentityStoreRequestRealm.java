package com.e2eq.framework.rest.filters;

import com.e2eq.framework.annotations.FunctionalMapping;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.security.UserProfile;
import com.e2eq.framework.model.security.UserRealmRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.container.ResourceInfo;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import java.util.Optional;

/** Selects schema ownership for identity resources, never authorization scope. */
@ApplicationScoped
public class IdentityStoreRequestRealm {
    @ConfigProperty(name = "quantum.security.identity-store-realm")
    Optional<String> identityStoreRealm = Optional.empty();

    Optional<String> realm(ResourceInfo resource) {
        if (resource == null || resource.getResourceClass() == null) return Optional.empty();
        Class<?> type = resource.getResourceClass();
        Class<?> model = ModelMappingExtractor.findModelClass(type);
        boolean identityModel = model == CredentialUserIdPassword.class || model == UserRealmRole.class
                || model == UserProfile.class;
        // Non-CRUD membership resources use the same model's functional domain (access/members).
        FunctionalMapping mapping = type.getAnnotation(FunctionalMapping.class);
        boolean membershipResource = mapping != null && "SECURITY".equalsIgnoreCase(mapping.area())
                && "USER_REALM_ROLE".equalsIgnoreCase(mapping.domain());
        return identityModel || membershipResource
                ? identityStoreRealm.filter(value -> !value.isBlank()).map(String::trim) : Optional.empty();
    }
}
