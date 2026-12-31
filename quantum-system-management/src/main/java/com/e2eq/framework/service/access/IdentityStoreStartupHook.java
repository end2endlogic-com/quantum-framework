package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.morphia.changesets.AddSystemUserCredential;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.SecurityCallScope;
import com.e2eq.framework.service.startup.FrameworkStartupHook;
import com.e2eq.framework.util.SecurityUtils;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import java.util.Optional;

/** Repairs Auth's seeded platform identity after migrations, independently of local bootstrap. */
@ApplicationScoped
public class IdentityStoreStartupHook implements FrameworkStartupHook {
    @Inject AddSystemUserCredential systemCredential;
    @Inject SecurityUtils securityUtils;
    @ConfigProperty(name = "quantum.security.identity-store-realm")
    Optional<String> identityStoreRealm = Optional.empty();
    @ConfigProperty(name = "quantum.migration.application-id")
    Optional<String> migrationApplicationId = Optional.empty();

    @Override
    public void afterMigration(boolean embedded) {
        if (!embedded || identityStoreRealm.filter(value -> !value.isBlank()).isEmpty()) return;
        PrincipalContext principal = securityUtils.getSystemPrincipalContext();
        ResourceContext resource = securityUtils.getSystemSecurityResourceContext();
        String applicationId = migrationApplicationId
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .orElse(null);
        if (applicationId != null) {
            principal = new PrincipalContext.Builder()
                    .withDefaultRealm(principal.getDefaultRealm())
                    .withApplicationId(applicationId)
                    .withDomainContext(principal.getDomainContext())
                    .withDataDomain(principal.getDataDomain())
                    .withUserId(principal.getUserId())
                    .withRoles(principal.getRoles())
                    .withScope(principal.getScope())
                    .build();
            resource = new ResourceContext.Builder()
                    .withRealm(resource.getRealm())
                    .withApplicationId(applicationId)
                    .withArea(resource.getArea())
                    .withFunctionalDomain(resource.getFunctionalDomain())
                    .withAction(resource.getAction())
                    .withResourceId(resource.getResourceId())
                    .withOwnerId(resource.getOwnerId())
                    .build();
        }
        SecurityCallScope.runWithContexts(principal, resource, systemCredential::repairSystemAccountType);
    }
}
