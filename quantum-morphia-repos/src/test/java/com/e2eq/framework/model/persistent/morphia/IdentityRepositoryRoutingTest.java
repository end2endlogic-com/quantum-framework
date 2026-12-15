package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.security.*;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IdentityRepositoryRoutingTest {
    @Test
    void everyRealmBasedCrudPathUsesTheIdentityStore() {
        check(new CredentialRepo(), new CredentialUserIdPassword());
        check(new UserRealmRoleRepo(), new UserRealmRole());
        check(new UserProfileRepo(), new UserProfile());
        check(new AccessInviteRepo(), new AccessInvite());
        check(new PolicyRepo(), new Policy());
        check(new ApplicationRepo(), new Application());
        check(new UserGroupRepo(), new UserGroup());
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void check(IdentityMorphiaRepo repo, com.e2eq.framework.model.persistent.base.UnversionedBaseModel row) {
        assertEquals(row.getClass(), repo.getPersistentClass());
        repo.identityStoreRealm = Optional.of("quantum-auth");
        repo.morphiaDataStoreWrapper = mock(MorphiaDataStoreWrapper.class);
        RuntimeException reachedStore = new RuntimeException("datastore boundary");
        when(repo.morphiaDataStoreWrapper.getDataStore(anyString())).thenThrow(reachedStore);
        ObjectId id = new ObjectId();
        List<org.junit.jupiter.api.function.Executable> operations = List.of(
            () -> repo.save("app-r", row),
            () -> repo.findById(id, "app-r"),
            () -> repo.findByRefName("new-user", "app-r"),
            () -> repo.getListByQuery("app-r", 0, 10, null, List.of(), null),
            () -> repo.getCount("app-r", null),
            () -> repo.delete("app-r", id),
            () -> repo.getListFromIds("app-r", List.of(id)),
            () -> repo.updateActiveStatus("app-r", id.toHexString(), com.e2eq.framework.model.persistent.base.ActiveStatus.ACTIVE)
        );
        for (var operation : operations) {
            clearInvocations(repo.morphiaDataStoreWrapper);
            assertSame(reachedStore, assertThrows(RuntimeException.class, operation));
            verify(repo.morphiaDataStoreWrapper).getDataStore("quantum-auth");
            verifyNoMoreInteractions(repo.morphiaDataStoreWrapper);
        }
        repo.identityStoreRealm = Optional.empty();
        assertEquals("app-r", repo.resolveIdentityStoreRealm("app-r"));
        repo.identityStoreRealm = Optional.of("  ");
        assertEquals("app-r", repo.resolveIdentityStoreRealm("app-r"));
    }
}
