package com.e2eq.framework.service.access;

import com.e2eq.framework.api.system.SystemDirectory;
import com.e2eq.framework.model.auth.AuthProviderFactory;
import com.e2eq.framework.model.auth.RoleSource;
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
    @Inject ApplicationResource applications;
    @Inject ApplicationRepo applicationRepo;

    @Test
    // Resource role annotations need a Quarkus identity as well as the framework contexts.
    // Both tenant callers are admins; call(...) still selects their distinct policy/row scope.
    @TestSecurity(user = "fixture-authenticated", roles = {"system", "admin", "user"})
    void adminCrudAndLoginShareOneStoreAndOtherTenantCannotReadOrDelete() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String realm = "test-quantum-identity-" + suffix;
        String user = "New-" + suffix + "@identity.test";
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
            String appRef = "registry-" + suffix;
            Application application = new Application(); application.setRefName(appRef); application.setDisplayName(appRef);
            try (var system = asSystem()) { applications.save(headers, application); }
            Application loaded = (Application) call(admin, "APPLICATION", "VIEW",
                () -> applications.byRefName(headers, appRef)).getEntity();
            loaded.setRoles(List.of(ApplicationRole.builder().name("extra").displayName("Extra").build()));
            call(admin, "APPLICATION", "UPDATE", () -> applications.save(headers, loaded));
            assertEquals("extra", applicationRepo.findByRefNameWithIgnoreRules(appRef).orElseThrow().getRoles().get(0).getName());
            assertNull(stores.getDataStore(realm).find(Application.class).filter(Filters.eq("refName", appRef)).first());
            try (var system = asSystem()) { applications.deleteByRefName(headers, appRef); }
            CredentialUserIdPassword credential = new CredentialUserIdPassword();
            credential.setRefName(user); credential.setUserId(user); credential.setSubject(UUID.randomUUID().toString());
            credential.setDomainContext(domain(realm, tenant)); credential.setAccountType(AccountType.USER);
            credential.setCredentialType(CredentialType.PASSWORD); credential.setPassword(password);
            credential.setRoles(new String[]{"user"});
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
            var forbiddenUpdate = new CredentialUserIdPassword();
            forbiddenUpdate.setId(credential.getId()); forbiddenUpdate.setRealmRegEx(".*");
            var refusal = assertThrows(jakarta.ws.rs.BadRequestException.class, () -> call(admin,
                "CREDENTIAL_USERID_PASSWORD", "UPDATE", () -> credentialResource.save(headers, forbiddenUpdate)));
            assertEquals(400, refusal.getResponse().getStatus());
            assertTrue(refusal.getResponse().getEntity().toString().contains("CREDENTIAL_ACCESS_DEDICATED_ENDPOINT"));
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
            request.setScope(com.e2eq.framework.rest.requests.AccessInviteScopeClaim.builder().tenantId(other).build());
            assertThrows(AccessInviteException.class, () -> call(admin, "ACCESS_INVITE", "CREATE",
                () -> access.createInvite(realm, admin.getUserId(), request)));
            request.setScope(com.e2eq.framework.rest.requests.AccessInviteScopeClaim.builder().tenantId(tenant).build());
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

            // Check the same persisted rows/request scope as the management call, not a sample row.
            for (PrincipalContext actor : List.of(admin, admin2)) {
                var self = new PermissionResource.CheckRequest();
                self.identity = actor.getUserId(); self.realm = realm;
                self.area = "SECURITY"; self.functionalDomain = "USER_REALM_ROLE"; self.action = "VIEW";
                self.resource = Map.of("realmRefName", realm, "authorizedTenantIds", List.of(tenant),
                    "dataDomain", Map.of("tenantId", tenant));
                var decision = (SecurityCheckResponse) call(actor, "permission", "check", () -> permissions.check(self)).getEntity();
                assertEquals(actor == admin ? RuleEffect.ALLOW : RuleEffect.DENY, decision.getFinalEffect());
                assertEquals(actor == admin, !call(actor, "USER_REALM_ROLE", "VIEW",
                    () -> access.listTenantMembers(realm, tenant)).isEmpty());
                self.identity = admin.getUserId(); self.functionalDomain = "ACCESS_INVITE"; self.action = "CREATE";
                self.resource = Map.of("scope", Map.of("tenantId", actor == admin ? tenant : other));
                decision = (SecurityCheckResponse) call(admin, "permission", "check", () -> permissions.check(self)).getEntity();
                assertEquals(actor == admin ? RuleEffect.ALLOW : RuleEffect.DENY, decision.getFinalEffect());
            }
            var foreign = new PermissionResource.CheckRequest();
            foreign.identity = admin.getUserId(); foreign.realm = realm; foreign.area = "SECURITY";
            foreign.functionalDomain = "USER_REALM_ROLE"; foreign.action = "LIST";
            foreign.resource = Map.of("authorizedTenantIds", List.of(other));
            assertEquals(RuleEffect.DENY, ((SecurityCheckResponse) call(admin, "permission", "check",
                () -> permissions.check(foreign)).getEntity()).getFinalEffect());
            assertTrue(call(admin, "USER_REALM_ROLE", "VIEW", () -> access.listTenantMembers(realm, other)).isEmpty());
            PrincipalContext plain = new PrincipalContext.Builder().withUserId(user).withDefaultRealm(realm)
                .withApplicationId("access-test-app").withDataDomain(domain(realm, tenant).toDataDomain(user))
                .withRoles(new String[]{"user"}).withScope("AUTHENTICATED").build();
            check.identity = user; check.action = "VIEW";
            check.resource = Map.of("realmRefName", realm, "authorizedTenantIds", List.of(tenant));
            assertEquals(RuleEffect.DENY, ((SecurityCheckResponse) call(plain, "permission", "check",
                () -> permissions.check(check)).getEntity()).getFinalEffect());
            Policy direct = ApplicationAccessAuthorityTest.installListPolicy(user, null);
            direct.setRefName("DIRECT_" + suffix.toUpperCase(java.util.Locale.ROOT));
            direct.setApplicationId("access-test-app"); direct.setRealmRefName(realm);
            direct.setPrincipalId(user); direct.setPrincipalType(Policy.PrincipalType.USER);
            Rule grant = new Rule.Builder().withName("direct-member-view").withPriority(-4).withFinalRule(true)
                .withEffect(RuleEffect.ALLOW).withAndFilterString("authorizedTenantIds:${pTenantId}")
                .withSecurityURI(new SecurityURI(new SecurityURIHeader(user, "SECURITY", "USER_REALM_ROLE", "VIEW"),
                    new SecurityURIBody())).build();
            direct.setRules(List.of(grant));
            call(admin, "POLICY", "CREATE", () -> policyResource.save(headers, direct));
            assertEquals(RuleEffect.ALLOW, ((SecurityCheckResponse) call(plain, "permission", "check",
                () -> permissions.check(check)).getEntity()).getFinalEffect());
            assertFalse(call(plain, "USER_REALM_ROLE", "VIEW", () -> access.listTenantMembers(realm, tenant)).isEmpty());
            assertNotNull(stores.getDataStore(env.getSystemRealm()).find(Policy.class)
                .filter(Filters.eq("refName", direct.getRefName())).first());
            assertNull(stores.getDataStore(realm).find(Policy.class).filter(Filters.eq("refName", direct.getRefName())).first());
            assertTrue(call(admin2, "POLICY", "VIEW", () -> policyRepo.findByRefName(direct.getRefName(), realm)).isEmpty());
            try (var system = asSystem()) {
                membershipResource.deleteByRefName(headers, systemMember.getRefName());
                policyResource.deleteByRefName(headers, direct.getRefName());
            }
            assertEquals(RuleEffect.DENY, ((SecurityCheckResponse) call(plain, "permission", "check",
                () -> permissions.check(check)).getEntity()).getFinalEffect());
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

    @Inject UserGroupRepo groups;
    @Inject UserGroupResource groupResource;

    @Test
    @TestSecurity(user = "fixture-system", roles = {"system", "admin", "user"})
    void systemListsAndDeletesApplicationPoliciesWithOrWithoutRealmWhileTenantScopeStaysBounded() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String app = "policy-app-" + suffix;
        String realm = "policy-realm-" + suffix;
        String tenant = "policy-tenant-" + suffix;
        PrincipalContext platform = RealmPolicyApplicationResolver.forPolicy(security.getSystemPrincipalContext(), "quantum-system");
        PrincipalContext tenantAdmin = new PrincipalContext.Builder().withUserId("other-admin-" + suffix)
            .withDefaultRealm(env.getSystemRealm()).withApplicationId("other-app-" + suffix)
            .withRoles(new String[]{"admin", "user"}).withScope("AUTHENTICATED")
            .withDataDomain(domain(env.getSystemRealm(), "other-tenant-" + suffix).toDataDomain("other-admin")).build();
        var resource = new ResourceContext.Builder().withApplicationId("quantum-system")
            .withArea("SECURITY").withFunctionalDomain("POLICY").withAction("LIST").build();
        // Exercise strict application scope after fixture bootstrap (BaseRepoTest migrates legacy contexts).
        var actualRules = io.quarkus.arc.ClientProxy.unwrap(ruleContext);
        var required = com.e2eq.framework.security.runtime.RuleContext.class.getDeclaredField("requireApplicationScope");
        required.setAccessible(true);
        boolean previous = required.getBoolean(actualRules);
        List<Policy> created = new ArrayList<>();
        List<UserGroup> createdGroups = new ArrayList<>();
        try (var system = SecurityCallScope.open(platform, resource)) {
            // Auth seeds this global system-role policy; Framework's bare test bootstrap does not.
            // The built-in system URI alone is confined to the system realm/data domain.
            Policy platformPolicy;
            try (var input = getClass().getResourceAsStream("/access-policy/platform-system-policy.json")) {
                platformPolicy = new com.fasterxml.jackson.databind.ObjectMapper().readValue(input, Policy.class);
            }
            platformPolicy.setRefName("PLATFORM_SYSTEM_FIXTURE_" + suffix.toUpperCase(java.util.Locale.ROOT));
            platformPolicy.setDataDomain(security.getSystemDataDomain());
            SecurityCallScope.runWithContexts(platform, new ResourceContext.Builder().withApplicationId("quantum-system")
                .withArea("SECURITY").withFunctionalDomain("POLICY").withAction("CREATE").build(),
                () -> policyRepo.save(platformPolicy));
            created.add(platformPolicy);
            ruleContext.invalidateAllCaches();
            for (boolean realmHeader : List.of(false, true)) {
                HttpHeaders headers = (HttpHeaders) java.lang.reflect.Proxy.newProxyInstance(
                    HttpHeaders.class.getClassLoader(), new Class<?>[]{HttpHeaders.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getHeaderString")) return switch ((String) args[0]) {
                            case "X-Application-Id" -> app;
                            case "X-Realm" -> realmHeader ? realm : null;
                            case "X-Tenant-Id" -> realmHeader ? tenant : null;
                            default -> null;
                        };
                        throw new UnsupportedOperationException(method.getName());
                    });
                Policy row = new Policy(); row.setRefName(("SYSTEM_LIST_" + suffix + "_" + realmHeader).toUpperCase(java.util.Locale.ROOT));
                row.setApplicationId(app); row.setRealmRefName(realm); row.setPrincipalId("unused-fixture-role");
                row.setPrincipalType(Policy.PrincipalType.ROLE); row.setRules(List.of());
                row.setDataDomain(domain(realm, tenant).toDataDomain(platform.getUserId()));
                SecurityCallScope.runWithContexts(platform, new ResourceContext.Builder().withApplicationId("quantum-system").withArea("SECURITY").withFunctionalDomain("POLICY").withAction("CREATE").build(), () -> policyRepo.save(row)); created.add(row);
                UserGroup group = new UserGroup(); group.setRefName(("GROUP_" + suffix + "_" + realmHeader).toUpperCase(java.util.Locale.ROOT));
                group.setApplicationId(app); group.setRoles(List.of("user"));
                group.setDataDomain(row.getDataDomain()); SecurityCallScope.runWithContexts(platform, new ResourceContext.Builder().withApplicationId("quantum-system").withArea("SECURITY").withFunctionalDomain("USER_GROUP").withAction("CREATE").build(), () -> groups.save(group)); createdGroups.add(group);
                required.setBoolean(actualRules, true);
                PrincipalContext selected = realmHeader ? new PrincipalContext.Builder()
                    .withUserId(platform.getUserId()).withRoles(platform.getRoles()).withScope(platform.getScope())
                    .withApplicationId(platform.getApplicationId()).withDefaultRealm(realm)
                    .withDataDomain(domain(realm, tenant).toDataDomain(platform.getUserId())).build() : platform;
                try (var selectedScope = SecurityCallScope.open(selected, resource)) {
                    var listed = policyResource.getList(headers, 0, 100, "applicationId:" + app, null, null, null);
                    assertTrue(listed.getRows().stream().anyMatch(p -> row.getId().equals(p.getId())));
                    assertTrue(listed.getRows().stream().allMatch(p -> app.equals(p.getApplicationId())));
                    assertTrue(groupResource.getList(headers, 0, 100, "applicationId:" + app, null, null, null)
                        .getRows().stream().anyMatch(g -> group.getId().equals(g.getId())));
                }
                // A header/filter naming the target application cannot replace a tenant caller's scope.
                var tenantResource = new ResourceContext.Builder().withApplicationId(tenantAdmin.getApplicationId())
                    .withArea("SECURITY").withFunctionalDomain("POLICY").withAction("LIST").build();
                try (var scopedTenant = SecurityCallScope.open(tenantAdmin, tenantResource)) {
                    assertTrue(policyResource.getList(headers, 0, 100, "applicationId:" + app, null, null, null)
                        .getRows().stream().noneMatch(p -> row.getId().equals(p.getId())));
                    assertEquals(404, policyResource.delete(headers, row.getId().toHexString()).getStatus());
                    assertTrue(groupResource.getList(headers, 0, 100, "applicationId:" + app, null, null, null)
                        .getRows().stream().noneMatch(g -> group.getId().equals(g.getId())));
                }
                try (var selectedScope = SecurityCallScope.open(selected, resource)) {
                    assertEquals(200, policyResource.delete(headers, row.getId().toHexString()).getStatus());
                    assertTrue(policyRepo.findById(row.getId()).isEmpty());
                    assertEquals(200, groupResource.delete(headers, group.getId().toHexString()).getStatus());
                }
                required.setBoolean(actualRules, previous);
            }
        } finally {
            required.setBoolean(actualRules, previous);
            try (var system = SecurityCallScope.open(platform, resource)) {
                for (Policy row : created) policyRepo.delete(row.getId());
                for (UserGroup group : createdGroups) groups.delete(group.getId());
            }
        }
    }

    @Inject IdentityRoleResolver roleResolver;

    @Test
    @TestSecurity(user = "fixture-authenticated", roles = {"admin", "user"})
    void tenantAdminGroupGrantsMembersAndPermissionUntilMembershipIsRemoved() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String realm = "test-quantum-group-" + suffix;
        String tenant = "t1-" + suffix;
        String other = "t2-" + suffix;
        String user = "group-member-" + suffix + "@identity.test";
        String otherUser = "other-member-" + suffix + "@identity.test";
        String groupRef = ("ADMIN_GROUP_" + suffix).toUpperCase(java.util.Locale.ROOT);
        HttpHeaders headers = (HttpHeaders) java.lang.reflect.Proxy.newProxyInstance(
            HttpHeaders.class.getClassLoader(), new Class<?>[]{HttpHeaders.class}, (proxy, method, args) -> {
                if (method.getName().equals("getHeaderString")) return null;
                throw new UnsupportedOperationException(method.getName());
            });
        CredentialUserIdPassword credential = new CredentialUserIdPassword();
        credential.setRefName(user); credential.setUserId(user); credential.setSubject(UUID.randomUUID().toString());
        credential.setDomainContext(domain(realm, tenant)); credential.setAccountType(AccountType.USER);
        credential.setCredentialType(CredentialType.PASSWORD); credential.setPassword("Fixture-Group-123!");
        credential.setRoles(new String[]{"user"}); credential.setRealmRegEx(realm);
        UserProfile profile = new UserProfile();
        profile.setRefName(user + "-profile"); profile.setUserId(user); profile.setEmail(user);
        try (var policies = new RealmAccessPolicyFixture(ruleContext)) {
            try (var system = asSystem()) {
                directory.registerRealm(Realm.builder().refName(realm).displayName(realm).databaseName(realm)
                    .emailDomain(suffix + ".identity.test").tenancyMode(RealmTenancyMode.MULTI_TENANT)
                    .applicationRef(EntityReference.builder().entityRefName("access-test-app")
                        .entityDisplayName("Access test").build())
                    .domainContext(domain(realm, tenant)).build());
                for (String t : List.of(tenant, other)) {
                    directoryMemberships.upsertMembership(RealmTenantMembership.builder().refName(realm + "-" + t)
                        .realmRefName(realm).tenantId(t).organizationRefName(t).accountId(t)
                        .membershipRole(RealmTenantMembership.MEMBERSHIP_ROLE_OWNER)
                        .participationStatus(RealmTenantMembership.PARTICIPATION_STATUS_ACTIVE).build());
                    membershipResource.save(headers, UserRealmRole.builder().refName("membership-" + t)
                        .userId(t.equals(tenant) ? user : otherUser).realmRefName(realm).roles(List.of("user"))
                        .authorizedTenantIds(List.of(t)).authorizedApplications(List.of("access-test-app"))
                        .status(UserRealmRole.STATUS_ACTIVE).build());
                }
                credentials.save(credential);
                profile.setCredentialUserIdPasswordRef(credential.createEntityReference(env.getSystemRealm()));
                profileResource.save(headers, profile);
            }
            // Every decision uses fresh authoritative resolution, never the test identity's admin role.
            PrincipalContext before = resolveGroupMember(credential, realm, tenant);
            assertEquals(Set.of("user"), Set.of(before.getRoles()));
            assertThrows(jakarta.ws.rs.ForbiddenException.class, () -> call(before, "USER_REALM_ROLE", "VIEW",
                () -> access.listTenantMembers(realm, tenant)));
            assertMemberPermission(before, realm, tenant, RuleEffect.DENY);

            PrincipalContext admin = principal(realm, tenant, "group-admin-" + suffix);
            UserGroup forbidden = new UserGroup(); forbidden.setRoles(List.of("system"));
            var protectedRole = assertThrows(jakarta.ws.rs.BadRequestException.class,
                () -> call(admin, "USER_GROUP", "CREATE", () -> groupResource.save(headers, forbidden)));
            assertEquals(400, protectedRole.getResponse().getStatus());
            assertTrue(protectedRole.getResponse().getEntity().toString().contains("PROTECTED_ROLE_DEDICATED_ENDPOINT"));
            UserGroup group = new UserGroup(); group.setRefName(groupRef);
            group.setApplicationId("access-test-app"); group.setOwnerTenantId(tenant);
            group.setRoles(List.of("admin")); group.setUserProfiles(List.of(profile.createEntityReference()));
            call(admin, "USER_GROUP", "CREATE", () -> groupResource.save(headers, group));
            UserGroup stored = stores.getDataStore(env.getSystemRealm()).find(UserGroup.class)
                .filter(Filters.eq("refName", groupRef)).first();
            assertNotNull(stored);
            assertThrows(jakarta.ws.rs.BadRequestException.class, () -> call(admin, "USER_GROUP", "UPDATE", () ->
                patchGroup(headers, stored.getId().toHexString(), org.apache.commons.lang3.tuple.Pair.of("roles", "system"))));
            // Seed/bootstrap can create a system-bearing group. Its system tenant remains policy protected.
            UserGroup systemGroup = new UserGroup(); systemGroup.setRefName("SYSTEM_" + groupRef);
            systemGroup.setApplicationId("*"); systemGroup.setRoles(List.of("system"));
            systemGroup.setDataDomain(security.getSystemDataDomain());
            try (var system = asSystem()) { groups.save(systemGroup); }
            try {
                assertTrue(call(admin, "USER_GROUP", "VIEW", () -> groups.findById(systemGroup.getId())).isEmpty());
                var refused = call(admin, "USER_GROUP", "UPDATE", () -> patchGroup(headers,
                    systemGroup.getId().toHexString(), org.apache.commons.lang3.tuple.Pair.of("userProfiles", List.of(profile.createEntityReference()))));
                assertEquals(404, refused.getStatus());
                try (var system = asSystem()) {
                    assertTrue(groups.findById(systemGroup.getId()).orElseThrow().getUserProfiles() == null
                        || groups.findById(systemGroup.getId()).orElseThrow().getUserProfiles().isEmpty());
                }
            } finally {
                try (var system = asSystem()) { groups.delete(systemGroup.getId()); }
            }
            assertEquals(tenant, stored.getOwnerTenantId());
            assertEquals("access-test-app", stored.getApplicationId());
            assertNull(stores.getDataStore(realm).find(UserGroup.class).filter(Filters.eq("refName", groupRef)).first());
            assertEquals(EnumSet.of(RoleSource.USERGROUP), roleResolver.resolveRoleSources(
                user, realm, "access-test-app", null).get("admin"));
            PrincipalContext granted = resolveGroupMember(credential, realm, tenant);
            assertEquals(Set.of("user", "admin"), Set.of(granted.getRoles()));
            var visible = call(granted, "USER_REALM_ROLE", "VIEW", () -> access.listTenantMembers(realm, tenant));
            assertEquals(Set.of(user), visible.stream().map(row -> row.getUserId())
                .collect(java.util.stream.Collectors.toSet()));
            assertTrue(call(granted, "USER_REALM_ROLE", "VIEW", () -> access.listTenantMembers(realm, other)).isEmpty());
            assertMemberPermission(granted, realm, tenant, RuleEffect.ALLOW);
            assertMemberPermission(granted, realm, other, RuleEffect.DENY);

            // Read/modify/save the full persisted group; no resolver or policy cache reset.
            call(admin, "USER_GROUP", "UPDATE", () -> {
                UserGroup existing = groups.findByRefName(groupRef, realm).orElseThrow();
                existing.setUserProfiles(List.of());
                return groupResource.save(headers, existing);
            });
            PrincipalContext revoked = resolveGroupMember(credential, realm, tenant);
            assertEquals(Set.of("user"), Set.of(revoked.getRoles()));
            assertThrows(jakarta.ws.rs.ForbiddenException.class, () -> call(revoked, "USER_REALM_ROLE", "VIEW",
                () -> access.listTenantMembers(realm, tenant)));
            assertMemberPermission(revoked, realm, tenant, RuleEffect.DENY);
        } finally {
            // Remove only this test's uniquely named fixture rows.
            stores.getDataStore(env.getSystemRealm()).find(UserGroup.class).filter(Filters.eq("refName", groupRef)).delete();
            stores.getDataStore(env.getSystemRealm()).find(UserProfile.class).filter(Filters.eq("userId", user)).delete();
            stores.getDataStore(env.getSystemRealm()).find(CredentialUserIdPassword.class).filter(Filters.eq("userId", user)).delete();
            stores.getDataStore(env.getSystemRealm()).find(UserRealmRole.class).filter(Filters.eq("realmRefName", realm)).delete();
        }
    }

    private jakarta.ws.rs.core.Response patchGroup(HttpHeaders headers, String id,
            org.apache.commons.lang3.tuple.Pair<String, Object> pair) {
        try { return groupResource.update(headers, id, pair); }
        catch (com.e2eq.framework.model.persistent.InvalidStateTransitionException e) { throw new AssertionError(e); }
    }

    private PrincipalContext resolveGroupMember(CredentialUserIdPassword credential, String realm, String tenant) {
        String[] resolved = roleResolver.resolveEffectiveRoles(null, credential, null, realm, "access-test-app", tenant);
        return new PrincipalContext.Builder().withUserId(credential.getUserId()).withDefaultRealm(realm)
            .withApplicationId("access-test-app").withDomainContext(domain(realm, tenant))
            .withDataDomain(domain(realm, tenant).toDataDomain(credential.getUserId()))
            .withRoles(resolved).withScope("AUTHENTICATED").build();
    }

    private void assertMemberPermission(PrincipalContext actor, String realm, String tenant, RuleEffect expected) {
        var request = new PermissionResource.CheckRequest();
        request.identity = actor.getUserId(); request.realm = realm; request.applicationId = "access-test-app";
        request.area = "SECURITY"; request.functionalDomain = "USER_REALM_ROLE"; request.action = "VIEW";
        request.resource = Map.of("realmRefName", realm, "authorizedTenantIds", List.of(tenant),
            "dataDomain", Map.of("tenantId", tenant));
        var response = call(actor, "permission", "check", () -> permissions.check(request));
        assertEquals(200, response.getStatus());
        assertEquals(expected, ((SecurityCheckResponse) response.getEntity()).getFinalEffect());
    }

    @Test
    @TestSecurity(user = "fixture-authenticated", roles = {"system", "admin", "user"})
    void protectedRoleRoundTripAndMissingTenantDirectoryPreserveMembership() {
        String key = "r12-" + UUID.randomUUID();
        HttpHeaders headers = (HttpHeaders) java.lang.reflect.Proxy.newProxyInstance(
                HttpHeaders.class.getClassLoader(), new Class<?>[]{HttpHeaders.class},
                (proxy, method, args) -> null);
        try (var system = asSystem()) {
            var ds = stores.getDataStore(env.getSystemRealm());
            var row = UserRealmRole.builder().refName(key).userId(key).realmRefName(key)
                    .roles(List.of("user", "admin")).authorizedTenantIds(List.of(key))
                    .status(UserRealmRole.STATUS_ACTIVE).dataDomain(security.getSystemDataDomain()).build();
            try {
                var expected = row.getDataDomain();
                memberships.save(row);
                var stored = memberships.findById(row.getId()).orElseThrow();
                assertEquals(expected, stored.getDataDomain());
                assertEquals(List.of(key), stored.getAuthorizedTenantIds());
                stored.setRoles(List.of("user", "admin", "viewer"));
                membershipResource.save(headers, stored);
                var updated = memberships.findById(row.getId()).orElseThrow();
                assertEquals(List.of("user", "admin", "viewer"), updated.getRoles());
                updated.setRoles(List.of("user"));
                var refused = assertThrows(jakarta.ws.rs.BadRequestException.class,
                        () -> membershipResource.save(headers, updated));
                assertTrue(refused.getMessage().contains("/security/admin-role"));
                ds.save(RealmTenantMembership.builder().refName(key).realmRefName(key).tenantId(key)
                        .organizationRefName("org-" + key).accountId("account-" + key)
                        .participationStatus(RealmTenantMembership.PARTICIPATION_STATUS_ACTIVE).build());
                var known = memberships.findById(row.getId()).orElseThrow();
                memberships.save(known);
                var stamped = ds.find(UserRealmRole.class).filter(Filters.eq("_id", row.getId())).first();
                assertNotNull(stamped);
                assertEquals(key, stamped.getDataDomain().getTenantId());
                assertEquals("org-" + key, stamped.getDataDomain().getOrgRefName());
                assertEquals("account-" + key, stamped.getDataDomain().getAccountNum());
                assertEquals(expected.getOwnerId(), stamped.getDataDomain().getOwnerId());
            } finally {
                ds.find(UserRealmRole.class).filter(Filters.eq("refName", key)).delete();
                ds.find(RealmTenantMembership.class).filter(Filters.eq("refName", key)).delete();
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
