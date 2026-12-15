package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.security.AccountType;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.SecurityCallScope;
import com.e2eq.framework.util.SecurityUtils;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Arrays;

/** The one SYSTEM exception for access-management endpoints. Never trusts account metadata in input. */
@ApplicationScoped
public class SystemPrincipalAuthority {
    @Inject CredentialRepo credentialRepo;
    @Inject SecurityUtils securityUtils;

    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "quantum.access-invites.issuer-application-id", defaultValue = "quantum-system")
    String issuerApplicationId = "quantum-system";

    public boolean isSystem(PrincipalContext caller) {
        if (caller == null || caller.getUserId() == null || caller.getUserId().isBlank()) return false;
        PrincipalContext system = securityUtils.getSystemPrincipalContext();
        if (caller.getUserId().equals(system.getUserId()) && caller.getRoles() != null
                && Arrays.stream(caller.getRoles()).anyMatch("system"::equalsIgnoreCase)) return true;
        // Account type belongs to the identity directory. Use its governed system read, never a
        // request claim or an ignoreRules query. Directory failures propagate (fail closed).
        var resource = new com.e2eq.framework.model.securityrules.ResourceContext.Builder()
            .withRealm(system.getDefaultRealm()).withApplicationId(issuerApplicationId)
            .withArea("SECURITY").withFunctionalDomain("CREDENTIAL_USERID_PASSWORD").withAction("VIEW").build();
        return SecurityCallScope.runWithContexts(system, resource,
            () -> credentialRepo.findByUserId(caller.getUserId(), system.getDefaultRealm())
                .map(c -> c.getAccountType() == AccountType.SYSTEM).orElse(false));
    }
}
