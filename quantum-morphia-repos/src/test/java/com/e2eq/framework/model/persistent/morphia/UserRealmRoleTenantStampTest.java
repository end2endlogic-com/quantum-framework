package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.*;
import dev.morphia.Datastore;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class UserRealmRoleTenantStampTest {
    static class Repo extends UserRealmRoleRepo {
        RealmTenantMembership tenant = RealmTenantMembership.builder().tenantId("T1")
                .organizationRefName("org1").accountId("account1").build();
        Repo() { identityStoreRealm = Optional.of("auth"); }
        @Override RealmTenantMembership findTenantPartition(Datastore ds, String realm, String tenantId) {
            assertEquals("R", realm); assertEquals("T1", tenantId); return tenant;
        }
    }
    private UserRealmRole row(String... tenants) {
        return UserRealmRole.builder().realmRefName("R").authorizedTenantIds(List.of(tenants))
                .dataDomain(new DataDomain("system", "system", "system.com", 3, "creator")).build();
    }
    @Test void systemCreatedSingleTenantUsesDirectoryPartitionAndKeepsOwner() {
        var row = row("T1");
        row.getDataDomain().setLocationId("location");
        row.getDataDomain().setBusinessTransactionId("transaction");
        new Repo().stampAuthorizedTenant(null, row);
        var expected = new DataDomain("org1", "account1", "T1", 3, "creator");
        expected.setLocationId("location"); expected.setBusinessTransactionId("transaction");
        assertEquals(expected, row.getDataDomain());
    }
    @Test void multipleTenantsAndPatternsNeverExpandTheRowPartition() {
        for (var row : List.of(row("T1", "T2"), row(), row("*"))) {
            var before = row.getDataDomain(); new Repo().stampAuthorizedTenant(null, row);
            assertSame(before, row.getDataDomain());
        }
        var row = row("T1"); row.setAuthorizedTenantRegEx("T.*");
        var before = row.getDataDomain(); new Repo().stampAuthorizedTenant(null, row);
        assertSame(before, row.getDataDomain());
    }
    @Test void missingDirectoryEntryPreservesEveryCallerField() {
        var repo = new Repo(); repo.tenant = null;
        var row = row("T1");
        var domain = row.getDataDomain();
        domain.setLocationId("location"); domain.setBusinessTransactionId("transaction");
        var tenants = row.getAuthorizedTenantIds();
        assertDoesNotThrow(() -> repo.stampAuthorizedTenant(null, row));
        assertSame(domain, row.getDataDomain());
        assertSame(tenants, row.getAuthorizedTenantIds());
        row.setDataDomain(null);
        assertDoesNotThrow(() -> repo.stampAuthorizedTenant(null, row));
        assertNull(row.getDataDomain());
    }
    @Test void embeddedModeKeepsExistingPlacement() {
        var repo = new Repo(); repo.identityStoreRealm = Optional.empty(); var row = row("T1");
        repo.stampAuthorizedTenant(null, row); assertEquals("system.com", row.getDataDomain().getTenantId());
    }
    @Test void partialTenantUpdatesMustUseTheFullSavePath() {
        var repo = new Repo();
        for (String field : List.of("authorizedTenantIds", "authorizedTenantIds.0", "authorizedTenantRegEx", "realmRefName"))
            assertThrows(IllegalArgumentException.class, () -> repo.validateFieldUpdate(field, "T2"));
    }
}
