package com.e2eq.framework.service.access;

import com.e2eq.framework.api.system.SystemDirectory;
import com.e2eq.framework.model.security.Realm;
import com.e2eq.framework.model.persistent.base.EntityReference;
import jakarta.ws.rs.ServiceUnavailableException;
import org.junit.jupiter.api.Test;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RealmPolicyApplicationResolverTest {
    @Test void catalogOwnerSelectsTheApplication() {
        var resolver = new RealmPolicyApplicationResolver();
        resolver.directory = mock(SystemDirectory.class);
        var realm = new Realm(); realm.setRefName("realm-a");
        realm.setApplicationRef(EntityReference.builder().entityDisplayName("Application").entityRefName("app-a").build());
        when(resolver.directory.findRealmByRefName("realm-a")).thenReturn(Optional.of(realm));
        assertEquals("app-a", resolver.resolve("realm-a"));
        assertThrows(ServiceUnavailableException.class, () -> resolver.resolve("missing"));
    }
    @Test void unownedAndWildcardRealmsFailClosed() {
        var realm = new Realm();
        assertThrows(ServiceUnavailableException.class, () -> RealmPolicyApplicationResolver.applicationOf(realm));
        realm.setApplicationRef(EntityReference.builder().entityDisplayName("Application").entityRefName("*").build());
        assertThrows(ServiceUnavailableException.class, () -> RealmPolicyApplicationResolver.applicationOf(realm));
    }
}
