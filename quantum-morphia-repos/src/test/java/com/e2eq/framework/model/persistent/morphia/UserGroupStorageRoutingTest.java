package com.e2eq.framework.model.persistent.morphia;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class UserGroupStorageRoutingTest {
    @Test void explicitRealmKeepsGroupListsInTheConfiguredIdentityStore() {
        var repo = new UserGroupRepo();
        repo.identityStoreRealm = Optional.of("auth");
        assertEquals("auth", repo.getSecurityContextRealmId());
        assertEquals("auth", repo.resolveStorageRealm("app-realm"));
    }
    @Test void embeddedGroupsKeepTheirRequestedRealm() {
        var repo = new UserGroupRepo();
        repo.identityStoreRealm = Optional.empty();
        assertEquals("app-realm", repo.resolveStorageRealm("app-realm"));
    }
}
