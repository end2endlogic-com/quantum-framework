package com.e2eq.framework.service.access;

import com.e2eq.framework.api.system.SystemDirectory;
import com.e2eq.framework.model.auth.AuthProviderFactory;
import com.e2eq.framework.model.persistent.base.*;
import com.e2eq.framework.model.persistent.morphia.*;
import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.persistent.BaseRepoTest;
import com.e2eq.framework.rest.resources.security.*;
import com.e2eq.framework.system.membership.RealmMembershipService;
import com.e2eq.framework.util.*;
import dev.morphia.query.filters.Filters;
import io.quarkus.test.junit.*;
import io.quarkus.test.security.TestSecurity;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;

/** Mongo-backed CRUD through the real resources; provider login uses the same store. */
@QuarkusTest
@TestProfile(IdentityStoreLifecycleTest.Profile.class)
class IdentityStoreLifecycleTest extends BaseRepoTest {
    public static class Profile implements QuarkusTestProfile {
        public Map<String, String> getConfigOverrides() {
            return Map.of("quantum.security.identity-store-realm", "${quantum.realmConfig.systemRealm}",
                    "quantum.security.policy-store-realm", "${quantum.realmConfig.systemRealm}");
        }
    }
    @Inject CredentialRepo credentials;
    @Inject UserRealmRoleRepo memberships;
    @Inject UserProfileRepo profiles;
    @Inject CredentialsResource credentialResource;
    @Inject UserRealmRoleResource membershipResource;
    @Inject UserProfileResource profileResource;
    @Inject AccessInviteService access;
    @Inject AuthProviderFactory providers;
    @Inject MorphiaDataStoreWrapper stores;
    @Inject SystemDirectory directory;
    @Inject RealmMembershipService directoryMemberships;
    @Inject EnvConfigUtils env;
    @Inject SecurityUtils security;
    @Inject PolicyRepo policyRepo;
    @Inject AccessInviteRepo inviteRepo;
    @Inject PolicyResource policyResource;
    @Inject PermissionResource permissions;

    @Test
    // Resource role annotations need a Quarkus identity as well as the framework contexts.
    // Both tenant callers are admins; call(...) still selects their distinct policy/row scope.
    @TestSecurity(user = "fixture-authenticated", roles = {"admin", "user"})
    void adminCrudAndLoginShareOneStoreAndOtherTenantCannotReadOrDelete() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String realm = "test-quantum-identity-" + suffix;
        String user = "new-" + suffix + "@identity.test";
        String tenant = "t1-" + suffix;
        String other = "t2-" + suffix;
        String password = "Fixture-Identity-123!";
        HttpHeaders headers = (HttpHeaders) java.lang.reflect.Proxy.newProxyInstance(
            HttpHeaders.class.getClassLoader(), new Class<?>[]{HttpHeaders.class}, (proxy, method, args) -> {
                if (method.getName().equals("getHeaderString")) return null;
                throw new UnsupportedOperationException(method.getName());
            }); // no realm header; the caller is signed into R
        try (var system = asSystem()) {
            directory.registerRealm(Realm.builder().refName(realm).displayName(realm).databaseName(realm)
                .emailDomain(suffix + ".identity.test").tenancyMode(RealmTenancyMode.MULTI_TENANT)
                .applicationRef(EntityReference.builder().entityRefName("access-test-app").entityDisplayName("Access test").build())
                .domainContext(domain(realm, tenant)).build());
            for (String t : List.of(tenant, other)) {
                directoryMemberships.upsertMembership(RealmTenantMembership.builder().refName(realm + "-" + t)
                    .realmRefName(realm).tenantId(t).organizationRefName(t).accountId(t)
                    .membershipRole(RealmTenantMembership.MEMBERSHIP_ROLE_OWNER)
                    .participationStatus(RealmTenantMembership.PARTICIPATION_STATUS_ACTIVE).build());
            }
        }
        PrincipalContext admin = principal(realm, tenant, "admin-" + suffix);
        PrincipalContext admin2 = principal(realm, other, "other-" + suffix);
        try (var policies = new RealmAccessPolicyFixture(ruleContext)) {
            CredentialUserIdPassword credential = new CredentialUserIdPassword();
            credential.setRefName(user); credential.setUserId(user); credential.setSubject(UUID.randomUUID().toString());
            credential.setDomainContext(domain(realm, tenant)); credential.setAccountType(AccountType.USER);
            credential.setCredentialType(CredentialType.PASSWORD); credential.setPassword(password);
            credential.setRoles(new String[]{"user"}); credential.setRealmRegEx(realm);
            call(admin, "CREDENTIAL_USERID_PASSWORD", "CREATE", () -> credentialResource.save(headers, credential));
            UserRealmRole membership = UserRealmRole.builder().refName("membership-" + suffix).userId(user)
                .realmRefName(realm).roles(List.of("user")).authorizedTenantIds(List.of(tenant))
                .authorizedApplications(List.of("access-test-app")).status(UserRealmRole.STATUS_ACTIVE).build();
            call(admin, "USER_REALM_ROLE", "CREATE", () -> membershipResource.save(headers, membership));
            UserProfile profile = new UserProfile(); profile.setRefName(user + "-profile"); profile.setUserId(user); profile.setEmail(user);
            profile.setCredentialUserIdPasswordRef(credential.createEntityReference(env.getSystemRealm()));
            call(admin, "USER_PROFILE", "CREATE", () -> profileResource.save(headers, profile));
            assertEquals(realm, credential.getDomainContext().getDefaultRealm());
            assertEquals(tenant, credential.getDataDomain().getTenantId());
            for (Class<?> type : List.of(CredentialUserIdPassword.class, UserRealmRole.class, UserProfile.class)) {
                String ref = type == UserRealmRole.class ? membership.getRefName()
                    : type == UserProfile.class ? user + "-profile" : user;
                assertNotNull(stores.getDataStore(env.getSystemRealm()).find(type).filter(Filters.eq("refName", ref)).first());
                assertNull(stores.getDataStore(realm).find(type).filter(Filters.eq("refName", ref)).first());
            }
            call(admin, "CREDENTIAL_USERID_PASSWORD", "UPDATE", () -> {
                var saved = credentials.findById(credential.getId(), realm).orElseThrow();
                saved.setDisplayName("Updated identity");
                return credentialResource.save(headers, saved);
            });
            assertEquals("Updated identity", call(admin, "CREDENTIAL_USERID_PASSWORD", "VIEW",
                () -> credentials.findByRefName(user, realm).orElseThrow()).getDisplayName());
            var login = providers.getAuthProvider().login(user, password);
            assertTrue(login.authenticated(), () -> String.valueOf(login.negativeResponse()));
            assertTrue(call(admin, "USER_REALM_ROLE", "LIST", () -> membershipResource
                .getList(headers, 0, 100, "userId:" + user, null, null, false)).getRows().stream()
                .anyMatch(row -> user.equals(row.getUserId())));
            assertTrue(call(admin, "USER_REALM_ROLE", "LIST", () -> access.listTenantMembers(realm, tenant))
                .stream().anyMatch(row -> user.equals(row.getUserId())));
            assertTrue(call(admin2, "USER_REALM_ROLE", "LIST", () -> access.listTenantMembers(realm, tenant)).isEmpty());
            assertTrue(call(admin2, "USER_REALM_ROLE", "VIEW", () -> memberships.findByRefName(membership.getRefName(), realm)).isEmpty());
            assertTrue(call(admin2, "CREDENTIAL_USERID_PASSWORD", "VIEW", () -> credentials.findById(credential.getId(), realm)).isEmpty());
            assertEquals(404, call(admin2, "USER_REALM_ROLE", "DELETE", () -> {
                try { return membershipResource.deleteByRefName(headers, membership.getRefName()); }
                catch (Exception e) { throw new RuntimeException(e); }
            }).getStatus());
            assertEquals(404, call(admin2, "CREDENTIAL_USERID_PASSWORD", "DELETE", () -> {
                try { return credentialResource.deleteByRefName(headers, user); }
                catch (Exception e) { throw new RuntimeException(e); }
            }).getStatus());
            // A system-issued tenant membership has the same partition as an admin-issued one.
            String systemMemberUser = "system-member-" + suffix;
            UserRealmRole systemMember = UserRealmRole.builder().refName(systemMemberUser).userId(systemMemberUser)
                .realmRefName(realm).roles(List.of("user")).authorizedTenantIds(List.of(tenant)).build();
            try (var system = asSystem()) { membershipResource.save(headers, systemMember); }
            assertEquals(tenant, systemMember.getDataDomain().getTenantId());
            assertEquals(tenant, systemMember.getDataDomain().getOrgRefName());
            assertEquals(tenant, systemMember.getDataDomain().getAccountNum());
            assertTrue(call(admin, "USER_REALM_ROLE", "LIST", () -> membershipResource
                .getList(headers, 0, 100, "userId:" + systemMemberUser, null, null, false)).getRows().stream()
                .anyMatch(row -> systemMemberUser.equals(row.getUserId())));
            assertTrue(call(admin, "USER_REALM_ROLE", "LIST", () -> access.listTenantMembers(realm, tenant)).stream()
                .anyMatch(row -> systemMemberUser.equals(row.getUserId())));
            assertTrue(call(admin2, "USER_REALM_ROLE", "LIST", () -> membershipResource
                .getList(headers, 0, 100, "userId:" + systemMemberUser, null, null, false)).getRows().isEmpty());
            assertTrue(call(admin2, "USER_REALM_ROLE", "LIST", () -> access.listTenantMembers(realm, other)).stream()
                .noneMatch(row -> systemMemberUser.equals(row.getUserId())));

            try (var system = asSystem()) {
                CredentialUserIdPassword inviter = new CredentialUserIdPassword();
                inviter.setRefName(admin.getUserId()); inviter.setUserId(admin.getUserId());
                inviter.setSubject(UUID.randomUUID().toString()); inviter.setDomainContext(domain(realm, tenant));
                inviter.setAccountType(AccountType.USER); inviter.setCredentialType(CredentialType.PASSWORD);
                inviter.setPassword(password); inviter.setRoles(new String[]{"admin", "user"}); inviter.setRealmRegEx(realm);
                credentials.save(inviter);
            }
            // Invites and their conditional transitions share Auth's store, retaining realm + tenant filters.
            var request = new com.e2eq.framework.rest.requests.AccessInviteRequest();
            request.setEmail("invited-" + suffix + "@identity.test");
            var invite = call(admin, "ACCESS_INVITE", "CREATE", () -> access.createInvite(realm, admin.getUserId(), request));
            assertNotNull(stores.getDataStore(env.getSystemRealm()).find(AccessInvite.class)
                .filter(Filters.eq("refName", invite.getRefName())).first());
            assertNull(stores.getDataStore(realm).find(AccessInvite.class).filter(Filters.eq("refName", invite.getRefName())).first());
            var storedInvite = stores.getDataStore(env.getSystemRealm()).find(AccessInvite.class)
                .filter(Filters.eq("refName", invite.getRefName())).first();
            assertTrue(inviteRepo.findByTokenHash("other-realm", storedInvite.getTokenHash()).isEmpty());
            assertTrue(inviteRepo.revokePending("other-realm", storedInvite.getId()).isEmpty());
            assertTrue(call(admin, "ACCESS_INVITE", "LIST", () -> access.listInvites(realm)).stream()
                .anyMatch(row -> invite.getRefName().equals(row.getRefName())));
            assertTrue(call(admin2, "ACCESS_INVITE", "LIST", () -> access.listInvites(realm)).isEmpty());
            assertThrows(AccessInviteException.class, () -> call(admin2, "ACCESS_INVITE", "REVOKE",
                () -> access.revokeInvite(realm, invite.getRefName())));
            call(admin, "ACCESS_INVITE", "REVOKE", () -> access.revokeInvite(realm, invite.getRefName()));
            assertEquals(AccessInvite.Status.REVOKED, stores.getDataStore(env.getSystemRealm()).find(AccessInvite.class)
                .filter(Filters.eq("refName", invite.getRefName())).first().getStatus());

            var check = new PermissionResource.CheckRequest();
            check.identity = user; check.realm = realm; check.applicationId = "access-test-app";
            check.area = "SECURITY"; check.functionalDomain = "USER_REALM_ROLE"; check.action = "LIST";
            check.tenantId = tenant;
            assertEquals(200, call(admin, "permission", "check", () -> permissions.check(check)).getStatus());
            assertThrows(ApplicationAccessException.class,
                () -> call(admin2, "permission", "check", () -> permissions.check(check)));

            Policy direct = ApplicationAccessAuthorityTest.installListPolicy(user, null);
            direct.setRefName("DIRECT_" + suffix.toUpperCase(java.util.Locale.ROOT));
            direct.setApplicationId("access-test-app"); direct.setRealmRefName(realm);
            direct.getRules().get(0).setPriority(500);
            call(admin, "POLICY", "CREATE", () -> policyResource.save(headers, direct));
            assertNotNull(stores.getDataStore(env.getSystemRealm()).find(Policy.class)
                .filter(Filters.eq("refName", direct.getRefName())).first());
            assertNull(stores.getDataStore(realm).find(Policy.class).filter(Filters.eq("refName", direct.getRefName())).first());
            assertTrue(call(admin2, "POLICY", "VIEW", () -> policyRepo.findByRefName(direct.getRefName(), realm)).isEmpty());
            try (var system = asSystem()) {
                membershipResource.deleteByRefName(headers, systemMember.getRefName());
                policyResource.deleteByRefName(headers, direct.getRefName());
            }
            try (var system = asSystem()) {
                membershipResource.deleteByRefName(headers, membership.getRefName());
                profileResource.deleteByRefName(headers, user + "-profile");
                credentialResource.deleteByRefName(headers, user);
                assertTrue(credentials.findByRefName(user, realm).isEmpty());
                assertTrue(memberships.findByRefName(membership.getRefName(), realm).isEmpty());
                assertTrue(profiles.findByRefName(user + "-profile", realm).isEmpty());
            }
        } finally {
            // Fixture cleanup only, never application data.
            stores.getDataStore(env.getSystemRealm()).find(AccessInvite.class)
                .filter(Filters.eq("scope.realmRefName", realm)).delete();
            stores.getDataStore(env.getSystemRealm()).find(Policy.class)
                .filter(Filters.eq("refName", "DIRECT_" + suffix.toUpperCase(java.util.Locale.ROOT))).delete();
            stores.getDataStore(env.getSystemRealm()).find(UserRealmRole.class)
                .filter(Filters.eq("userId", "system-member-" + suffix)).delete();
            stores.getDataStore(env.getSystemRealm()).find(CredentialUserIdPassword.class)
                .filter(Filters.eq("userId", admin.getUserId())).delete();
            for (String store : List.of(env.getSystemRealm(), realm)) {
                stores.getDataStore(store).find(UserProfile.class).filter(Filters.eq("userId", user)).delete();
                stores.getDataStore(store).find(UserRealmRole.class).filter(Filters.eq("userId", user)).delete();
                stores.getDataStore(store).find(CredentialUserIdPassword.class).filter(Filters.eq("userId", user)).delete();
            }
        }
    }

    private static DomainContext domain(String realm, String tenant) {
        return DomainContext.builder().defaultRealm(realm).tenantId(tenant).orgRefName(tenant).accountId(tenant).build();
    }
    private static PrincipalContext principal(String realm, String tenant, String user) {
        return new PrincipalContext.Builder().withUserId(user).withDefaultRealm(realm).withApplicationId("access-test-app")
            .withDomainContext(domain(realm, tenant)).withDataDomain(domain(realm, tenant).toDataDomain(user))
            .withRoles(new String[]{"admin", "user"}).withScope("AUTHENTICATED").build();
    }
    private <T> T call(PrincipalContext principal, String functionalDomain, String action, Supplier<T> operation) {
        var resource = new ResourceContext.Builder().withRealm(principal.getDefaultRealm()).withApplicationId("access-test-app")
            .withArea("SECURITY").withFunctionalDomain(functionalDomain).withAction(action).build();
        return SecurityCallScope.runWithContexts(principal, resource, operation);
    }
}
