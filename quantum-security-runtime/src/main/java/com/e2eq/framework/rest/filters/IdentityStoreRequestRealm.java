package com.e2eq.framework.rest.filters;

import com.e2eq.framework.annotations.FunctionalMapping;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.security.UserProfile;
import com.e2eq.framework.model.security.AccessInvite;
import com.e2eq.framework.model.security.Policy;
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

    @ConfigProperty(name = "quantum.security.policy-store-realm")
    Optional<String> policyStoreRealm = Optional.empty();

    Optional<String> realm(ResourceInfo resource) {
        if (resource == null || resource.getResourceClass() == null) return Optional.empty();
        Class<?> type = resource.getResourceClass();
        Class<?> model = ModelMappingExtractor.findModelClass(type);
        boolean identityModel = model == CredentialUserIdPassword.class || model == UserRealmRole.class
                || model == com.e2eq.framework.model.security.Application.class || model == UserProfile.class
                || model == com.e2eq.framework.model.security.UserGroup.class || model == AccessInvite.class || model == Policy.class;
        if (model == Policy.class && policyStoreRealm.filter(value -> !value.isBlank()).isPresent()) {
            return policyStoreRealm.map(String::trim);
        }
        // Non-CRUD membership resources use the same model's functional domain (access/members).
        FunctionalMapping mapping = type.getAnnotation(FunctionalMapping.class);
        boolean membershipResource = mapping != null && "SECURITY".equalsIgnoreCase(mapping.area())
                && ("USER_REALM_ROLE".equalsIgnoreCase(mapping.domain())
                    || "ACCESS_INVITE".equalsIgnoreCase(mapping.domain()));
        boolean permissionResource = mapping != null && "system".equalsIgnoreCase(mapping.area())
                && "permission".equalsIgnoreCase(mapping.domain())
                && resource.getResourceMethod() != null
                && resource.getResourceMethod().isAnnotationPresent(com.e2eq.framework.annotations.FunctionalAction.class)
                && "check".equalsIgnoreCase(resource.getResourceMethod()
                    .getAnnotation(com.e2eq.framework.annotations.FunctionalAction.class).value());
        return identityModel || membershipResource || permissionResource
                ? identityStoreRealm.filter(value -> !value.isBlank()).map(String::trim) : Optional.empty();
    }
}
