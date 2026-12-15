package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.morphia.*;
import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.security.ApplicationBindingValidator.Authority;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.util.EnvConfigUtils;
import com.e2eq.framework.util.SecurityUtils;
import jakarta.ws.rs.ForbiddenException;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ApplicationAccessBindingScopeTest {
    ApplicationAccessService service;
    PrincipalContext caller;
    ResourceContext resource;

    @BeforeEach void setup() {
        service = new ApplicationAccessService();
        service.accessDirectory = mock(ApplicationAccessDirectory.class);
        service.accessInviteService = mock(AccessInviteService.class);
        service.userAppRoleRepo = mock(UserAppRoleRepo.class);
        service.userGroupRepo = mock(UserGroupRepo.class);
        service.applicationRepo = mock(ApplicationRepo.class);
        service.envConfigUtils = mock(EnvConfigUtils.class);
        when(service.envConfigUtils.getSystemRealm()).thenReturn("system");
        when(service.envConfigUtils.getSystemOrgRefName()).thenReturn("system-org");
        when(service.envConfigUtils.getSystemTenantId()).thenReturn("system-tenant");
        service.securityUtils = mock(SecurityUtils.class);
        caller = principal("tenant-a", "admin-a");
        when(service.securityUtils.getSystemPrincipalContext()).thenReturn(principal("system-tenant", "system"));
        resource = new ResourceContext.Builder().withRealm("realm").withArea("SECURITY")
            .withFunctionalDomain("USER_APP_ROLE").withAction("CREATE").build();
        when(service.securityUtils.getSystemSecurityResourceContext()).thenReturn(resource);
        when(service.accessInviteService.requirePolicy(eq("realm"), eq("SECURITY"), eq("USER_APP_ROLE"), anyString())).thenReturn(resource);
        when(service.accessInviteService.bindingAuthority(eq("realm"), anyList())).thenReturn(Authority.TENANT_ADMIN);
        when(service.accessInviteService.hasActiveRealmMembership(anyString(), eq("realm"))).thenReturn(true);
        var app = new Application(); app.setRefName("app");
        when(service.applicationRepo.findByRefNameWithIgnoreRules("app")).thenReturn(Optional.of(app));
        when(service.userAppRoleRepo.save(any(UserAppRole.class))).thenAnswer(inv -> {
            assertEquals("system", SecurityContext.getPrincipalContext().orElseThrow().getUserId());
            return inv.getArgument(0);
        });
        when(service.userAppRoleRepo.upsertById(any(UserAppRole.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private static PrincipalContext principal(String tenant, String user) {
        return new PrincipalContext.Builder().withDefaultRealm("realm").withUserId(user)
            .withRoles(new String[]{"admin"}).withScope("AUTHENTICATED")
            .withDataDomain(new DataDomain("org", "account", tenant, 3, user)).build();
    }
    private static UserAppRole binding() {
        var row = new UserAppRole(); row.setApplicationId("app"); row.setUserId("member");
        row.setRealmRefName("realm"); row.setTenantIds(List.of("tenant-a")); row.setRoles(List.of());
        return row;
    }
    private UserAppRole put(UserAppRole row) {
        try (var scope = SecurityCallScope.open(caller, resource)) {
            var saved = service.putBinding("realm", row);
            assertSame(caller, SecurityContext.getPrincipalContext().orElseThrow());
            return saved;
        }
    }

    @Test void creationKeepsWholeCallerDomainDespiteSpoofedPayloadAndRaisedSaveScope() {
        var row = binding(); row.setDataDomain(principal("foreign", "other").getDataDomain());
        assertEquals(caller.getDataDomain(), put(row).getDataDomain());
        verify(service.accessInviteService).enforcePolicyRow(resource, row);
    }
    @Test void replacementKeepsStoredDomainAndChecksBothRows() {
        var stored = binding(); stored.setId(new ObjectId());
        stored.setDataDomain(principal("tenant-a", "original-owner").getDataDomain());
        when(service.userAppRoleRepo.findByIdWithIgnoreRules(stored.getId())).thenReturn(Optional.of(stored));
        var row = binding(); row.setId(stored.getId()); row.setDataDomain(caller.getDataDomain());
        assertEquals(stored.getDataDomain(), put(row).getDataDomain());
        verify(service.accessInviteService).enforcePolicyRow(resource, stored);
        verify(service.accessInviteService).enforcePolicyRow(resource, row);
    }
    @Test void callerPolicyDenialPreventsPersistence() {
        doThrow(new ForbiddenException()).when(service.accessInviteService).enforcePolicyRow(any(), any());
        assertThrows(ForbiddenException.class, () -> put(binding()));
        verify(service.userAppRoleRepo, never()).save(any(UserAppRole.class));
        verify(service.userAppRoleRepo, never()).upsertById(any(UserAppRole.class));
    }
    @Test void foreignStoredPartitionCannotBeReownedByReplacement() {
        var stored = binding(); stored.setId(new ObjectId());
        stored.setDataDomain(principal("tenant-b", "owner-b").getDataDomain());
        when(service.userAppRoleRepo.findByIdWithIgnoreRules(stored.getId())).thenReturn(Optional.of(stored));
        doThrow(new ForbiddenException()).when(service.accessInviteService).enforcePolicyRow(resource, stored);
        var row = binding(); row.setId(stored.getId());
        assertThrows(ForbiddenException.class, () -> put(row));
        verify(service.userAppRoleRepo, never()).upsertById(any(UserAppRole.class));
    }
    @Test void platformMultiTenantCreationStillUsesResolvedCallerPartition() {
        when(service.accessInviteService.callerIsSystemPrincipal()).thenReturn(true);
        when(service.accessInviteService.bindingAuthority(eq("realm"), anyList())).thenReturn(Authority.PLATFORM);
        caller = principal("system-tenant", "system");
        var row = binding(); row.setTenantIds(List.of("tenant-a", "tenant-b")); row.setDefaultTenantId("tenant-a");
        assertEquals(caller.getDataDomain(), put(row).getDataDomain());
    }
    @Test void groupBindingsUseCanonicalTenantRegardlessOfLegacyOwner() {
        var group = new UserGroup(); group.setRefName("team"); group.setDataDomain(caller.getDataDomain());
        when(service.userGroupRepo.findByRefNameWithIgnoreRules("system", "team")).thenReturn(Optional.of(group));
        for (String legacy : new String[]{null, "", "tenant-b"}) {
            group.setOwnerTenantId(legacy);
            var row = binding(); row.setUserId(null); row.setGroupRefName("team");
            put(row);
            row.setTenantIds(List.of("tenant-b"));
            assertThrows(ApplicationAccessException.class, () -> put(row));
        }
    }
    @Test void onlyPlatformCanBindSystemGroupAndInvalidScopeNeverBinds() {
        var group = new UserGroup(); group.setRefName("team");
        group.setDataDomain(new DataDomain("system-org", "account", "system-tenant", 0, "system"));
        group.setOwnerTenantId("tenant-a");
        when(service.userGroupRepo.findByRefNameWithIgnoreRules("system", "team")).thenReturn(Optional.of(group));
        var row = binding(); row.setUserId(null); row.setGroupRefName("team");
        assertThrows(ApplicationAccessException.class, () -> put(row));
        when(service.accessInviteService.callerIsSystemPrincipal()).thenReturn(true);
        put(row);
        group.setDataDomain(null);
        assertThrows(ApplicationAccessException.class, () -> put(row));
    }
}
