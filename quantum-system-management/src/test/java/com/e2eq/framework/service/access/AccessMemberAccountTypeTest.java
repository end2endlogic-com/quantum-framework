package com.e2eq.framework.service.access;

import com.e2eq.framework.api.system.SystemDirectory;
import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.persistent.morphia.UserRealmRoleRepo;
import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.rest.responses.AccessMemberResponse;
import com.e2eq.framework.util.SecurityUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AccessMemberAccountTypeTest {
    @Test
    void listsClassificationUsingOneSystemScopedCredentialQuery() {
        var service = new AccessInviteService();
        service.systemPrincipalAuthority = org.mockito.Mockito.mock(SystemPrincipalAuthority.class);
        service.securityUtils = mock(SecurityUtils.class);
        var environment = mock(com.e2eq.framework.util.EnvConfigUtils.class);
        when(service.securityUtils.getEnvConfigUtils()).thenReturn(environment);
        when(environment.getSystemUserId()).thenReturn("system");
        service.systemDirectory = mock(SystemDirectory.class);
        service.userRealmRoleRepo = mock(UserRealmRoleRepo.class);
        service.credentialRepo = mock(CredentialRepo.class);
        service.issuerApplicationId = "auth";
        var principal = new PrincipalContext.Builder().withUserId("system").withDefaultRealm("system")
            .withRoles(new String[]{"system"}).withScope("systemGenerated")
            .withDataDomain(new DataDomain("org", "account", "tenant", 0, "system")).build();
        var resource = new ResourceContext.Builder().withRealm("system").build();
        when(service.securityUtils.getSystemPrincipalContext()).thenReturn(principal);
        when(service.systemPrincipalAuthority.isSystem(principal)).thenReturn(true);
        when(service.securityUtils.getSystemSecurityResourceContext()).thenReturn(resource);
        var realm = new Realm();
        realm.setTenancyMode(RealmTenancyMode.MULTI_TENANT);
        when(service.systemDirectory.findRealmByRefName("realm")).thenReturn(Optional.of(realm));
        var ids = List.of("user", "service", "token", "system", "legacy", "missing", "email",
            "conflict-service", "conflict-system", "interactive-with-token");
        when(service.userRealmRoleRepo.getList(eq("system"), eq(0), eq(0), anyList(), isNull()))
            .thenReturn(ids.stream().<UserRealmRole>map(id -> UserRealmRole.builder().userId(id).realmRefName("realm")
                .authorizedTenantIds(List.of("tenant")).build()).toList());
        when(service.credentialRepo.getList(eq("system"), eq(0), eq(0), anyList(), isNull()))
            .thenAnswer(call -> {
                assertEquals("system", SecurityContext.getPrincipalContext().orElseThrow().getUserId());
                assertEquals("auth", SecurityContext.getPrincipalContext().orElseThrow().getApplicationId());
                List<dev.morphia.query.filters.Filter> filters = call.getArgument(3);
                assertEquals(1, filters.size());
                assertEquals("userId", filters.get(0).getField());
                assertEquals("$in", filters.get(0).getName());
                assertEquals(java.util.Set.copyOf(ids), filters.get(0).getValue());
                return List.of(
                    credential("user", CredentialType.PASSWORD, AccountType.USER),
                    credential("service", CredentialType.PASSWORD, AccountType.SERVICE),
                    credential("token", CredentialType.SERVICE_TOKEN, null),
                    credential("system", CredentialType.PASSWORD, AccountType.SYSTEM),
                    credential("legacy", CredentialType.PASSWORD, null),
                    credential("email", CredentialType.EMAIL, AccountType.USER),
                    credential("conflict-service", CredentialType.PASSWORD, AccountType.USER),
                    credential("conflict-service", CredentialType.EMAIL, AccountType.SERVICE),
                    credential("conflict-system", CredentialType.EMAIL, AccountType.SYSTEM),
                    credential("conflict-system", CredentialType.PASSWORD, AccountType.SERVICE),
                    credential("conflict-system", CredentialType.PASSWORD, AccountType.USER),
                    credential("interactive-with-token", CredentialType.PASSWORD, AccountType.USER),
                    credential("interactive-with-token", CredentialType.SERVICE_TOKEN, AccountType.SERVICE));
            });
        List<AccessMemberResponse> members;
        try (var ignored = SecurityCallScope.open(principal, resource)) {
            members = service.listTenantMembers("realm", "tenant");
        }
        assertEquals(ids, members.stream().map(AccessMemberResponse::getUserId).toList());
        var expected = java.util.Arrays.asList("USER", "SERVICE", "SERVICE", "SYSTEM", null, null,
            "USER", "SERVICE", "SYSTEM", "USER");
        var mapper = new ObjectMapper();
        for (int i = 0; i < members.size(); i++) {
            var json = mapper.valueToTree(members.get(i));
            assertTrue(json.has("accountType"), "accountType must be present for " + ids.get(i));
            assertEquals(expected.get(i), json.get("accountType").isNull() ? null : json.get("accountType").asText(), ids.get(i));
            assertFalse(json.has("credentials"));
            assertFalse(json.has("passwordHash"));
        }
        verify(service.credentialRepo).getList(eq("system"), eq(0), eq(0), anyList(), isNull());
        verifyNoMoreInteractions(service.credentialRepo);
    }

    @Test
    void preservesConstructorsBuilderAndNullableSchema() throws Exception {
        assertNull(new AccessMemberResponse("u", "r", "t", "active", List.of(), List.of(), null).getAccountType());
        assertNull(new AccessMemberResponse("u", "r", "t", "active", List.of(), List.of(), null,
            "member", "org").getAccountType());
        assertEquals("SYSTEM", new AccessMemberResponse("u", "r", "t", "active", List.of(), List.of(), null,
            "member", "org", "SYSTEM").getAccountType());
        assertEquals("USER", AccessMemberResponse.builder().accountType("USER").build().getAccountType());
        var schema = AccessMemberResponse.class.getDeclaredField("accountType")
            .getAnnotation(org.eclipse.microprofile.openapi.annotations.media.Schema.class);
        assertTrue(schema.nullable());
        assertArrayEquals(new String[]{"USER", "SERVICE", "SYSTEM"}, schema.enumeration());
    }

    private static CredentialUserIdPassword credential(String user, CredentialType mechanism, AccountType type) {
        var credential = new CredentialUserIdPassword();
        credential.setUserId(user);
        credential.setCredentialType(mechanism);
        credential.setAccountType(type);
        return credential;
    }
}
