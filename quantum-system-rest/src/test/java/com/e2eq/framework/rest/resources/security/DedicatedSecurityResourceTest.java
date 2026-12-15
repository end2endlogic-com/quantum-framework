package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.model.persistent.morphia.*;
import com.e2eq.framework.model.security.*;
import com.e2eq.framework.rest.core.BaseResource;
import com.e2eq.framework.rest.resources.AccessInviteResource;
import com.e2eq.framework.rest.requests.AccessInviteRequest;
import jakarta.ws.rs.WebApplicationException;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;

class DedicatedSecurityResourceTest {
    @Test void generalResourcesRejectBeforeRepositoryOrPolicyExecution() throws Exception {
        var membership = new UserRealmRole(); membership.setRoles(List.of("system"));
        var credential = new CredentialUserIdPassword(); credential.setRoles(new String[]{"SYSTEM"});
        var group = new UserGroup(); group.setRoles(List.of("System"));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> new UserRealmRoleResource(emptyRepo(UserRealmRoleRepo.class, UserRealmRole.class)).save(null, membership));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> new UserGroupResource(emptyRepo(UserGroupRepo.class, UserGroup.class)).save(null, group));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> new CredentialsResource(emptyRepo(CredentialRepo.class, CredentialUserIdPassword.class)).save(null, credential));
        var binding = new UserAppRole(); binding.setRoles(List.of("system"));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> new UserAppRoleResource().put(binding));
        var invite = new AccessInviteRequest(); invite.setGrantedRoles(List.of("system"));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> new AccessInviteResource().create(invite));
        credential.setRoles(new String[]{"user"}); credential.setRealmRegEx(".*");
        refused("CREDENTIAL_ACCESS_DEDICATED_ENDPOINT", () -> new CredentialsResource(emptyRepo(CredentialRepo.class, CredentialUserIdPassword.class)).save(null, credential));
    }
    @Test void directAdminInputsUseDedicatedEndpoint() {
        var membership = new UserRealmRole(); membership.setRoles(List.of("admin"));
        var credential = new CredentialUserIdPassword(); credential.setRoles(new String[]{"ADMIN"});
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> new UserRealmRoleResource(emptyRepo(UserRealmRoleRepo.class, UserRealmRole.class)).save(null, membership));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> new CredentialsResource(emptyRepo(CredentialRepo.class, CredentialUserIdPassword.class)).save(null, credential));
        var binding = new UserAppRole(); binding.setRoles(List.of("admin"));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> new UserAppRoleResource().put(binding));
        var invite = new AccessInviteRequest(); invite.setGrantedRoles(List.of("admin"));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> new AccessInviteResource().create(invite));
        var resource = new UserRealmRoleResource(emptyRepo(UserRealmRoleRepo.class, UserRealmRole.class));
        var pairs = new Pair[]{Pair.of("roles", "[\"admin\"]")};
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> resource.update(null, "id", pairs));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> resource.updateManyByQuery(null, "", false, pairs));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> resource.updateManyByIds(null, List.of(), pairs));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> resource.updateManyByRefAndDomain(null, List.of(), pairs));
    }
    @Test void otherRolesReachExistingPolicyAndCannotOverrideItsDenial() {
        var resource = new UserAppRoleResource() { @Override String realm() { return "selected"; } };
        resource.accessService = new com.e2eq.framework.service.access.ApplicationAccessService() {
            @Override public UserAppRole putBinding(String realm, UserAppRole binding) {
                assertEquals("selected", realm); assertEquals(List.of("user"), binding.getRoles());
                throw new jakarta.ws.rs.ForbiddenException("fixture policy denial");
            }
        };
        var binding = new UserAppRole(); binding.setRoles(List.of("user"));
        assertThrows(jakarta.ws.rs.ForbiddenException.class, () -> resource.put(binding));
    }
    @Test void fieldAndEveryBulkAliasRejectReservedValues() {
        for (BaseResource resource : List.of(new UserRealmRoleResource(emptyRepo(UserRealmRoleRepo.class, UserRealmRole.class)),
                new UserGroupResource(emptyRepo(UserGroupRepo.class, UserGroup.class)), new CredentialsResource(emptyRepo(CredentialRepo.class, CredentialUserIdPassword.class)))) {
            var pairs = new Pair[]{Pair.of("roles", "system")};
            refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> resource.update(null, "id", pairs));
            refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> resource.updateManyByQuery(null, "", false, pairs));
            refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> resource.updateManyByIds(null, List.of(), pairs));
            refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> resource.updateManyByRefAndDomain(null, List.of(), pairs));
        }
    }
    @Test void dedicatedEndpointReadsThenSavesFullCredentialAndClearsOnlyAccessFields() {
        var stored = new CredentialUserIdPassword();
        stored.setUserId("target"); stored.setRefName("target-ref"); stored.setDescription("ordinary");
        stored.setRoles(new String[]{"user"}); stored.setPasswordHash("server-secret-fixture");
        var repo = new CredentialRepo() {
            @Override public Optional<CredentialUserIdPassword> findByUserId(String id) { assertEquals("target", id); return Optional.of(stored); }
            @Override public CredentialUserIdPassword save(CredentialUserIdPassword value) { assertSame(stored, value); return value; }
        };
        var resource = new CredentialAccessResource(); resource.repo = repo;
        var request = new CredentialAccessResource.Request(); request.userId = "target"; request.realmRegEx = ".*"; request.superuser = true;
        assertEquals(204, resource.put(request).getStatus());
        assertEquals(".*", stored.getRealmRegEx()); assertTrue(stored.getSuperUser());
        request.realmRegEx = null; request.superuser = null;
        assertEquals(204, resource.put(request).getStatus());
        assertNull(stored.getRealmRegEx()); assertNull(stored.getSuperUser());
        assertEquals("ordinary", stored.getDescription()); assertEquals("server-secret-fixture", stored.getPasswordHash());
        assertArrayEquals(new String[]{"user"}, stored.getRoles());
    }
    @Test void dedicatedEndpointRequiresExactlyOneIdentity() {
        var resource = new CredentialAccessResource();
        assertThrows(jakarta.ws.rs.BadRequestException.class, () -> resource.put(null));
        var request = new CredentialAccessResource.Request(); request.userId = "a"; request.refName = "b";
        assertThrows(jakarta.ws.rs.BadRequestException.class, () -> resource.put(request));
    }
    @Test void everyPairPathAllowsKeptAdminAndRefusesRemovalBeforeWrite() throws Exception {
        var stored = new UserRealmRole(); stored.setId(new org.bson.types.ObjectId());
        stored.setRefName("member"); stored.setRoles(List.of("user", "admin"));
        stored.setDataDomain(new com.e2eq.framework.model.persistent.base.DataDomain("org", "account", "tenant", 0, "owner"));
        var repo = emptyRepo(UserRealmRoleRepo.class, UserRealmRole.class);
        org.mockito.Mockito.when(repo.findById(stored.getId().toHexString())).thenReturn(Optional.of(stored));
        org.mockito.Mockito.when(repo.findById(stored.getId())).thenReturn(Optional.of(stored));
        org.mockito.Mockito.when(repo.getListByQuery(0, 0, "refName:member")).thenReturn(List.of(stored));
        org.mockito.Mockito.when(repo.getList(org.mockito.ArgumentMatchers.eq(0), org.mockito.ArgumentMatchers.eq(0),
                org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.isNull())).thenReturn(List.of(stored));
        var resource = new UserRealmRoleResource(repo);
        var selector = new BaseResource.EntityRefDomainSelector(); selector.refName = "member"; selector.dataDomain = stored.getDataDomain();
        var kept = new Pair[]{Pair.of("roles", List.of("user", "admin", "viewer"))};
        assertDoesNotThrow(() -> resource.update(null, stored.getId().toHexString(), kept));
        assertEquals(200, resource.updateManyByQuery(null, "refName:member", false, kept).getStatus());
        assertEquals(200, resource.updateManyByIds(null, List.of(stored.getId().toHexString()), kept).getStatus());
        assertEquals(200, resource.updateManyByRefAndDomain(null, List.of(selector), kept).getStatus());
        org.mockito.Mockito.clearInvocations(repo);
        var removed = new Pair[]{Pair.of("roles", List.of("user"))};
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> resource.update(null, stored.getId().toHexString(), removed));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> resource.updateManyByQuery(null, "refName:member", false, removed));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> resource.updateManyByIds(null, List.of(stored.getId().toHexString()), removed));
        refused("PROTECTED_ROLE_DEDICATED_ENDPOINT", () -> resource.updateManyByRefAndDomain(null, List.of(selector), removed));
        assertTrue(org.mockito.Mockito.mockingDetails(repo).getInvocations().stream()
                .noneMatch(invocation -> invocation.getMethod().getName().startsWith("update")));
    }
    static <T extends com.e2eq.framework.model.persistent.base.UnversionedBaseModel, R extends BaseMorphiaRepo<T>> R emptyRepo(Class<R> type, Class<T> model) {
        R repo = org.mockito.Mockito.mock(type);
        org.mockito.Mockito.when(repo.getPersistentClass()).thenReturn(model);
        org.mockito.Mockito.when(repo.findById(org.mockito.ArgumentMatchers.anyString())).thenReturn(Optional.empty());
        org.mockito.Mockito.when(repo.getListByQuery(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyString())).thenReturn(List.of());
        return repo;
    }
    static void refused(String code, org.junit.jupiter.api.function.Executable call) {
        var error = assertThrows(WebApplicationException.class, call);
        assertEquals(400, error.getResponse().getStatus());
        assertTrue(error.getResponse().getEntity().toString().contains(code));
    }
}
