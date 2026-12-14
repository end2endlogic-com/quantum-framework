package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.security.AccountType;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.util.SecurityUtils;
import org.junit.jupiter.api.Test;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SystemPrincipalAuthorityTest {
    @Test void frameworkPrincipalAndSystemAccountAreTheOnlyExceptions() {
        var authority = new SystemPrincipalAuthority();
        authority.securityUtils = mock(SecurityUtils.class);
        authority.credentialRepo = mock(CredentialRepo.class);
        var system = principal("framework-system", "system");
        when(authority.securityUtils.getSystemPrincipalContext()).thenReturn(system);
        when(authority.securityUtils.getSystemSecurityResourceContext()).thenReturn(new ResourceContext.Builder().withRealm("catalog").withArea("SECURITY").withFunctionalDomain("CREDENTIAL_USERID_PASSWORD").withAction("VIEW").build());
        assertFalse(authority.isSystem(null));
        assertTrue(authority.isSystem(system));
        var credential = new CredentialUserIdPassword();
        credential.setAccountType(AccountType.SYSTEM);
        when(authority.credentialRepo.findByUserId("operator", "catalog")).thenReturn(Optional.of(credential));
        assertTrue(authority.isSystem(principal("operator", "user")));
        credential.setAccountType(AccountType.USER);
        assertFalse(authority.isSystem(principal("operator", "system")), "a role named system is not a SYSTEM account");
        credential.setAccountType(AccountType.SERVICE);
        assertFalse(authority.isSystem(principal("operator", "admin")));
    }
    private PrincipalContext principal(String user, String role) {
        return new PrincipalContext.Builder().withUserId(user).withDefaultRealm("catalog")
            .withDataDomain(new com.e2eq.framework.model.persistent.base.DataDomain("org", "account", "tenant", 0, user))
            .withRoles(new String[]{role}).withScope("AUTHENTICATED").build();
    }
}
