package com.e2eq.framework.model.persistent.morphia;

import org.junit.jupiter.api.Test;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;

class PolicyStoreRoutingTest {
    @Test void explicitPolicyStoreWinsForDefaultAndExplicitRealmCalls() {
        var repo = new PolicyRepo();
        repo.identityStoreRealm = Optional.of("identity");
        repo.policyStoreRealm = Optional.of(" policy ");
        assertEquals("policy", repo.getSecurityContextRealmId());
        assertEquals("policy", repo.resolveStorageRealm("app"));
    }
    @Test void identityStoreIsUsedWhenPolicyStoreIsAbsent() {
        var repo = new PolicyRepo(); repo.identityStoreRealm = Optional.of("auth");
        assertEquals("auth", repo.getSecurityContextRealmId());
        assertEquals("auth", repo.resolveStorageRealm("app"));
        repo.identityStoreRealm = Optional.empty();
        assertEquals("app", repo.resolveStorageRealm("app"));
    }
}
