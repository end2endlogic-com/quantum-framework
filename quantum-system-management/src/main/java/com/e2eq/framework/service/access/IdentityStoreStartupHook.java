package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.morphia.changesets.AddSystemUserCredential;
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

    @Override
    public void afterMigration(boolean embedded) {
        if (!embedded || identityStoreRealm.filter(value -> !value.isBlank()).isEmpty()) return;
        SecurityCallScope.runWithContexts(securityUtils.getSystemPrincipalContext(),
                securityUtils.getSystemSecurityResourceContext(), systemCredential::repairSystemAccountType);
    }
}
