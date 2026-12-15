package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.DomainContext;
import com.e2eq.framework.model.security.UserRealmRole;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CreatedUserRealmAssignmentTest {

    private static DataDomain creator(String tenant) {
        return DataDomain.builder().orgRefName("org-a").accountNum("acct-a").tenantId(tenant).ownerId("creator").build();
    }

    private static DomainContext requested(String tenant) {
        return DomainContext.builder().defaultRealm("pooled").orgRefName("org-a").accountId("acct-a").tenantId(tenant).build();
    }

    @Test
    void aCreatedUserGetsAnActiveAssignmentInTheCreatorsRealmAndTenant() {
        UserRealmRole assignment = CreatedUserRealmAssignment.plan(null, "new@x.test", "sub-1", "pooled",
                Set.of("station-operator"), creator("tenant-a"), null, false).orElseThrow();

        assertEquals("new@x.test", assignment.getUserId());
        assertEquals("sub-1", assignment.getSubject());
        assertEquals("pooled", assignment.getRealmRefName());
        assertEquals(UserRealmRole.STATUS_ACTIVE, assignment.getStatus());
        assertEquals(List.of("station-operator"), assignment.getRoles());
        assertEquals(List.of("tenant-a"), assignment.getAuthorizedTenantIds());
        assertEquals("tenant-a", assignment.getDataDomain().getTenantId());
        assertEquals("org-a", assignment.getSponsoringOrgRefName());
    }

    @Test
    void internalBootstrapCanStillPlanSystemMembership() {
        var membership = CreatedUserRealmAssignment.plan(null, "system@system.test", "system-subject", "system-realm",
                Set.of("system", "admin", "user"), creator("system-tenant"), null, true).orElseThrow();
        assertTrue(membership.getRoles().contains("system"));
    }

    @Test
    void aTenantAdminCannotAssignTheNewUserToAnotherTenant() {
        Optional<UserRealmRole> assignment = CreatedUserRealmAssignment.plan(null, "new@x.test", "sub-1", "pooled",
                Set.of("station-operator"), creator("tenant-a"), requested("tenant-b"), false);

        assertTrue(assignment.isEmpty());
    }

    @Test
    void aSystemPrincipalMayCreateTheUserForAnyTenant() {
        UserRealmRole assignment = CreatedUserRealmAssignment.plan(null, "new@x.test", "sub-1", "pooled",
                Set.of("admin"), creator("system-tenant"), requested("tenant-b"), true).orElseThrow();

        assertEquals(List.of("tenant-b"), assignment.getAuthorizedTenantIds());
        assertEquals("tenant-b", assignment.getDataDomain().getTenantId());
    }

    @Test
    void anAssignmentThatAlreadyExistsKeepsItsRolesTenantsAndStorageScope() {
        UserRealmRole existing = UserRealmRole.builder()
                .refName("user-realm-role:new@x.test:pooled").userId("new@x.test").realmRefName("pooled")
                .subject("sub-old").roles(List.of("Viewer")).authorizedTenantIds(List.of("tenant-z"))
                .dataDomain(creator("tenant-z")).status("suspended").build();

        UserRealmRole assignment = CreatedUserRealmAssignment.plan(existing, "new@x.test", "sub-1", "pooled",
                Set.of("viewer", "station-operator"), creator("tenant-a"), null, false).orElseThrow();

        assertEquals("sub-old", assignment.getSubject());
        assertEquals(List.of("Viewer", "station-operator"), assignment.getRoles());
        assertEquals(List.of("tenant-z", "tenant-a"), assignment.getAuthorizedTenantIds());
        assertEquals("tenant-z", assignment.getDataDomain().getTenantId());
        assertEquals(UserRealmRole.STATUS_ACTIVE, assignment.getStatus());
    }

    @Test
    void noAssignmentIsWrittenWithoutATenantOrForAnExternalUser() {
        assertTrue(CreatedUserRealmAssignment.plan(null, "new@x.test", "sub-1", "pooled",
                Set.of("viewer"), null, null, false).isEmpty());
        assertTrue(CreatedUserRealmAssignment.plan(null, "new@x.test", "sub-1", "pooled",
                Set.of("external"), creator("tenant-a"), null, false).isEmpty());
    }

    @Test
    void theAssignmentGoesToTheCreatorsRealmNotTheRealmUserRecordsAreStoredIn() {
        // An identity service stores credentials in its own realm; the caller works in dock-d1.
        assertEquals("dock-d1", CreatedUserRealmAssignment.realmFor("dock-d1", null, "quantum-auth", false));
    }

    @Test
    void theStorageRealmIsUsedOnlyWhenTheCreatorNamesNoRealm() {
        assertEquals("pooled", CreatedUserRealmAssignment.realmFor(" ", null, "pooled", false));
    }

    @Test
    void aRequestNamingTheCreatorsOwnRealmChangesNothing() {
        assertEquals("pooled", CreatedUserRealmAssignment.realmFor("pooled", requested("tenant-a"), "pooled", false));
    }

    @Test
    void onlyASystemPrincipalMayPlaceTheNewUserInAnotherRealm() {
        DomainContext other = DomainContext.builder().defaultRealm("other-realm").orgRefName("org-a").accountId("acct-a").tenantId("tenant-a").build();

        assertEquals("other-realm", CreatedUserRealmAssignment.realmFor("pooled", other, "pooled", true));
        assertNull(CreatedUserRealmAssignment.realmFor("pooled", other, "pooled", false));
        assertTrue(CreatedUserRealmAssignment.plan(null, "new@x.test", "sub-1", null,
                Set.of("station-operator"), creator("tenant-a"), other, false).isEmpty());
    }
}
