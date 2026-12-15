package com.e2eq.framework.service.access;

import com.e2eq.framework.api.system.SystemDirectory;
import com.e2eq.framework.model.auth.AuthProviderFactory;
import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.morphia.MorphiaDataStoreWrapper;
import com.e2eq.framework.model.security.AccessInvite;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.security.DomainContext;
import com.e2eq.framework.model.security.Realm;
import com.e2eq.framework.model.security.RealmTenancyMode;
import com.e2eq.framework.model.security.RealmTenantMembership;
import com.e2eq.framework.model.security.UserProfile;
import com.e2eq.framework.model.security.UserRealmRole;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.SecurityCallScope;
import com.e2eq.framework.persistent.BaseRepoTest;
import com.e2eq.framework.rest.requests.AccessInviteRequest;
import com.e2eq.framework.rest.responses.AccessInviteResponse;
import com.e2eq.framework.rest.responses.AccessMemberResponse;
import com.e2eq.framework.service.access.AccessInviteException.Code;
import com.e2eq.framework.system.membership.RealmMembershipService;
import com.e2eq.framework.util.EnvConfigUtils;
import dev.morphia.query.filters.Filters;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Membership administrators ({@code quantum.access-invites.membership-admin-roles}) manage the
 * invites and list the members of the tenant of their verified token only, and
 * {@code quantum.access-invites.create-roles} limits who may invite. Default behaviour (both unset)
 * is covered by {@link AccessInvitePooledRealmTest} and {@link AccessInviteServiceTest}.
 */
@QuarkusTest
@TestProfile(AccessInviteMembershipAdminTest.MembershipAdminProfile.class)
class AccessInviteMembershipAdminTest extends BaseRepoTest {

    public static class MembershipAdminProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of();
        }
    }

    private static final String MEMBERSHIP_ADMIN = "admin";
    private static final String PASSWORD = "Inv1te-Members-P@ssw0rd!";
    private static final String POOLED = "invite-members-pooled";
    private static final String TENANT_A = "tenant-a.members";
    private static final String TENANT_B = "tenant-b.members";

    @Inject
    AccessInviteService inviteService;

    @Inject
    AuthProviderFactory authProviderFactory;

    @Inject
    EnvConfigUtils envConfigUtils;

    @Inject
    MorphiaDataStoreWrapper morphiaDataStoreWrapper;

    @Inject
    SystemDirectory systemDirectory;

    @Inject
    RealmMembershipService realmMembershipService;

    @Inject
    com.e2eq.framework.util.SecurityUtils securityUtils;

    private RealmAccessPolicyFixture policies;
    private String suffix;
    private final List<String> userIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        registerPooledRealm();
        policies = new RealmAccessPolicyFixture(ruleContext);
    }

    @AfterEach
    void tearDown() {
        String systemRealm = envConfigUtils.getSystemRealm();
        for (String userId : userIds) {
            morphiaDataStoreWrapper.getDataStore(systemRealm).find(CredentialUserIdPassword.class)
                .filter(Filters.eq("userId", userId)).delete(new dev.morphia.DeleteOptions().multi(true));
            morphiaDataStoreWrapper.getDataStore(systemRealm).find(UserRealmRole.class)
                .filter(Filters.eq("userId", userId)).delete(new dev.morphia.DeleteOptions().multi(true));
        }
        morphiaDataStoreWrapper.getDataStore(systemRealm).find(UserProfile.class)
            .filter(Filters.in("userId", userIds)).delete(new dev.morphia.DeleteOptions().multi(true));
        morphiaDataStoreWrapper.getDataStore(POOLED).find(UserProfile.class)
            .filter(Filters.in("userId", userIds)).delete(new dev.morphia.DeleteOptions().multi(true));
        morphiaDataStoreWrapper.getDataStore(POOLED).find(AccessInvite.class)
            .filter(Filters.or(Filters.in("invitedByUserId", userIds), Filters.in("email", userIds))).delete(new dev.morphia.DeleteOptions().multi(true));
        userIds.clear();
        policies.close();
    }

    @Test
    void adminManagesOwnTenantInvitesAndCannotProbeAnotherTenant() {
        String a = member("admin-a", List.of(TENANT_A), List.of("admin", "viewer"));
        String b = member("admin-b", List.of(TENANT_B), List.of("admin", "viewer"));
        var own = create(a, TENANT_A, request(user("own"), "viewer"));
        var foreign = create(b, TENANT_B, request(user("foreign"), "viewer"));
        as(signedIn(a, TENANT_A), () -> {
            assertEquals(List.of(own.getRefName()), inviteService.listInvites(POOLED).stream().map(AccessInviteResponse::getRefName).toList());
            for (String operation : List.of("get", "revoke", "resend")) {
                assertRefused(Code.INVITE_NOT_FOUND, () -> {
                    switch (operation) {
                        case "get" -> inviteService.getInvite(POOLED, foreign.getRefName());
                        case "revoke" -> inviteService.revokeInvite(POOLED, foreign.getRefName());
                        default -> inviteService.resendInvite(POOLED, foreign.getRefName(), null);
                    }
                });
            }
            assertNotNull(inviteService.resendInvite(POOLED, own.getRefName(), null));
            assertEquals("REVOKED", inviteService.revokeInvite(POOLED, own.getRefName()).getStatus());
            return null;
        });
    }

    @Test
    void adminSeesMembershipTenantNotCatalogPartition() {
        String a = member("admin-a", List.of(TENANT_A), List.of("admin"));
        String own = member("member-a", List.of(TENANT_A), List.of("user"));
        String foreign = member("member-b", List.of(TENANT_B), List.of("user"));
        as(signedIn(a, TENANT_A), () -> {
            var rows = inviteService.listTenantMembers(POOLED, null).stream().map(AccessMemberResponse::getUserId).toList();
            assertTrue(rows.containsAll(List.of(a, own)));
            assertFalse(rows.contains(foreign));
            assertTrue(inviteService.listTenantMembers(POOLED, TENANT_B).isEmpty());
            return null;
        });
    }

    @Test
    void userGets403ForMembersAndEveryInviteManagementAction() {
        String user = member("plain", List.of(TENANT_A), List.of("user"));
        as(signedIn(user, TENANT_A), () -> {
            for (Executable action : List.<Executable>of(
                    () -> inviteService.listTenantMembers(POOLED, null),
                    () -> inviteService.listInvites(POOLED),
                    () -> inviteService.createInvite(POOLED, user, request(user("invitee"))),
                    () -> inviteService.getInvite(POOLED, "unknown"),
                    () -> inviteService.revokeInvite(POOLED, "unknown"),
                    () -> inviteService.resendInvite(POOLED, "unknown", null))) {
                assertEquals(403, assertThrows(jakarta.ws.rs.ForbiddenException.class, action).getResponse().getStatus());
            }
            return null;
        });
    }

    @Test
    void selectedTenantControlsAdminScopeEvenWithMultipleAuthorizedTenants() {
        String admin = member("multi-admin", List.of(TENANT_A, TENANT_B), List.of("admin"));
        String a = member("a", List.of(TENANT_A), List.of("user"));
        String b = member("b", List.of(TENANT_B), List.of("user"));
        for (String tenant : List.of(TENANT_A, TENANT_B)) {
            var rows = as(signedIn(admin, tenant), () -> inviteService.listTenantMembers(POOLED, null))
                .stream().map(AccessMemberResponse::getUserId).toList();
            assertTrue(rows.contains(tenant.equals(TENANT_A) ? a : b));
            assertFalse(rows.contains(tenant.equals(TENANT_A) ? b : a));
        }
    }

    @Test
    void superuserSeesAllTenantsAndCannotSelectAnotherRealmInTheServiceCall() {
        String superuser = member("super", List.of(TENANT_A), List.of("superuser", "viewer"));
        String a = member("a", List.of(TENANT_A), List.of("admin", "viewer"));
        String b = member("b", List.of(TENANT_B), List.of("admin", "viewer"));
        var ia = create(a, TENANT_A, request(user("ia"), "viewer"));
        var ib = create(b, TENANT_B, request(user("ib"), "viewer"));
        as(signedIn(superuser, TENANT_A), () -> {
            assertTrue(inviteService.listTenantMembers(POOLED, null).stream().map(AccessMemberResponse::getUserId).toList().containsAll(List.of(a,b)));
            assertEquals(java.util.Set.of(ia.getRefName(), ib.getRefName()), inviteService.listInvites(POOLED).stream()
                .filter(row -> userIds.contains(row.getEmail()))
                .map(AccessInviteResponse::getRefName).collect(java.util.stream.Collectors.toSet()));
            assertNotNull(inviteService.resendInvite(POOLED, ib.getRefName(), null));
            assertEquals("REVOKED", inviteService.revokeInvite(POOLED, ia.getRefName()).getStatus());
            assertThrows(jakarta.ws.rs.ForbiddenException.class, () -> inviteService.listTenantMembers("other-realm", null));
            assertThrows(jakarta.ws.rs.ForbiddenException.class, () -> inviteService.listInvites("other-realm"));
            return null;
        });
    }

    @Test
    void frameworkSystemListsBothTenants() {
        String a = member("a", List.of(TENANT_A), List.of("user"));
        String b = member("b", List.of(TENANT_B), List.of("user"));
        assertTrue(asSystem(() -> inviteService.listTenantMembers(POOLED, null)).stream()
            .map(AccessMemberResponse::getUserId).toList().containsAll(List.of(a,b)));
    }

    @Inject com.e2eq.framework.rest.resources.security.UserRealmRoleResource roleResource;
    @Inject com.e2eq.framework.rest.resources.AccessMemberResource memberResource;
    @Inject com.e2eq.framework.model.persistent.morphia.CredentialRepo credentialRepo;

    @Test
    void foreignTenantMembersAndInviteReferencesStayOutsideTheSelectedTenant() {
        String admin = member("selector-admin", List.of(TENANT_A), List.of("admin", "viewer"));
        String foreign = member("selector-foreign", List.of(TENANT_B), List.of("admin", "viewer"));
        member("selector-shared", List.of(TENANT_A, TENANT_B), List.of("viewer"));
        var invite = create(foreign, TENANT_B, request(user("selector-invite"), "viewer"));
        as(signedIn(admin, TENANT_A), () -> {
            assertTrue(inviteService.listTenantMembers(POOLED, TENANT_B).isEmpty());
            var members = (List<?>) memberResource.list(TENANT_B).getEntity();
            assertTrue(members.isEmpty());
            assertTrue(roleResource.getList(null, 0, 100, "userId:" + foreign, null, null, false).getRows().isEmpty());
            var assigned = (com.e2eq.framework.rest.models.Collection<UserRealmRole>)
                roleResource.listAssignedUsers("fixture-app", POOLED).getEntity();
            assertFalse(assigned.getRows().stream().anyMatch(row -> foreign.equals(row.getUserId())));
            assertEquals(404, roleResource.getTenantGrant(foreign, POOLED).getStatus());
            assertFalse(inviteService.listInvites(POOLED).stream().anyMatch(row -> invite.getRefName().equals(row.getRefName())));
            assertEquals(Code.INVITE_NOT_FOUND, assertThrows(AccessInviteException.class,
                () -> inviteService.getInvite(POOLED, invite.getRefName())).getCode());
            assertEquals(TENANT_A, com.e2eq.framework.model.securityrules.SecurityContext.getPrincipalContext().orElseThrow().getDataDomain().getTenantId());
            return null;
        });
    }

    @Test
    void membershipListAndAssignedUsersApplyTheSameRealmAndTenantFilters() {
        String a = member("member-a", List.of(TENANT_A), List.of("user"));
        String b = member("member-b", List.of(TENANT_B), List.of("user"));
        asSystem(() -> realmMembershipService.upsertUserRealmRole(UserRealmRole.builder()
            .refName("foreign-" + suffix).userId(a).realmRefName(envConfigUtils.getSystemRealm())
            .status(UserRealmRole.STATUS_ACTIVE).roles(List.of("user")).authorizedTenantIds(List.of(TENANT_A))
            .authorizedApplications(List.of("fixture-app")).dataDomain(securityUtils.getSystemDataDomain()).build()));
        for (String role : List.of("admin", "superuser", "user")) {
            String caller = member(role, List.of(TENANT_A), List.of(role));
            as(signedIn(caller, TENANT_A), () -> {
                if (role.equals("user")) {
                    assertThrows(jakarta.ws.rs.ForbiddenException.class, () -> roleResource.getList(null, 0, 100, null, null, null, false));
                    assertThrows(jakarta.ws.rs.ForbiddenException.class, () -> roleResource.listAssignedUsers("fixture-app", POOLED));
                    assertThrows(jakarta.ws.rs.ForbiddenException.class, () -> memberResource.list(null));
                } else {
                    var rows = roleResource.getList(null, 0, 100, null, null, null, false).getRows();
                    assertTrue(rows.stream().allMatch(row -> POOLED.equals(row.getRealmRefName())));
                    assertTrue(rows.stream().anyMatch(row -> a.equals(row.getUserId())));
                    assertEquals(role.equals("superuser"), rows.stream().anyMatch(row -> b.equals(row.getUserId())));
                    var assigned = (com.e2eq.framework.rest.models.Collection<UserRealmRole>) roleResource.listAssignedUsers("fixture-app", POOLED).getEntity();
                    assertTrue(assigned.getRows().stream().allMatch(row -> POOLED.equals(row.getRealmRefName())));
                    assertTrue(assigned.getRows().stream().anyMatch(row -> a.equals(row.getUserId())));
                    assertEquals(role.equals("superuser"), assigned.getRows().stream().anyMatch(row -> b.equals(row.getUserId())));
                    assertThrows(jakarta.ws.rs.ForbiddenException.class, () -> roleResource.listAssignedUsers("fixture-app", "other-realm"));
                    assertEquals(200, memberResource.list(null).getStatus());
                }
                return null;
            });
        }
    }

    @Test
    void systemAccountWithoutSystemRoleUsesTheSharedException() {
        String operator = member("operator", List.of(TENANT_A), List.of("user"));
        String b = member("member-b", List.of(TENANT_B), List.of("user"));
        asSystem(() -> {
            var credential = credentialRepo.findByUserId(operator, envConfigUtils.getSystemRealm()).orElseThrow();
            credential.setAccountType(com.e2eq.framework.model.security.AccountType.SYSTEM);
            return credentialRepo.save(envConfigUtils.getSystemRealm(), credential);
        });
        as(signedIn(operator, TENANT_A), () -> {
            assertTrue(inviteService.listTenantMembers(POOLED, null).stream().anyMatch(row -> b.equals(row.getUserId())));
            assertTrue(roleResource.getList(null, 0, 100, null, null, null, false).getRows().stream().anyMatch(row -> b.equals(row.getUserId())));
            var invite = inviteService.createInvite(POOLED, operator, request(user("system-invitee")));
            assertNotNull(inviteService.resendInvite(POOLED, invite.getRefName(), null));
            assertEquals("REVOKED", inviteService.revokeInvite(POOLED, invite.getRefName()).getStatus());
            return null;
        });
    }

    @Test
    void anonymousTokenHolderAcceptsWithoutManagementRole() {
        String admin = member("admin", List.of(TENANT_A), List.of("admin"));
        var invite = create(admin, TENANT_A, request(user("accept")));
        var request = new com.e2eq.framework.rest.requests.AccessInviteAcceptRequest();
        request.setRealm(POOLED); request.setToken(invite.getInviteToken()); request.setPassword(PASSWORD);
        var anonymous = SecurityCallScope.anonymous(POOLED, partition(TENANT_A), envConfigUtils.getAnonymousUserId());
        assertNotNull(as(anonymous, () -> inviteService.acceptInvite(request)));
    }

    // ---- fixtures ---------------------------------------------------------------------------

    private void registerPooledRealm() {
        asSystem(() -> {
            Realm realm = systemDirectory.findRealmByRefName(POOLED).orElseGet(() -> systemDirectory.registerRealm(Realm.builder().applicationRef(com.e2eq.framework.model.persistent.base.EntityReference.builder().entityRefName("access-test-app").entityDisplayName("Access test").build())
                .refName(POOLED)
                .displayName(POOLED)
                .databaseName(POOLED)
                .emailDomain(POOLED + ".invite-test.example")
                .tenancyMode(RealmTenancyMode.MULTI_TENANT)
                .domainContext(DomainContext.builder()
                    .tenantId(TENANT_A).orgRefName("org-a").accountId("acct-a").defaultRealm(POOLED).build())
                .build()));
            ensureMembership(TENANT_A, "org-a", "acct-a");
            ensureMembership(TENANT_B, "org-b", "acct-b");
            return realm;
        });
    }

    private void ensureMembership(String tenantId, String org, String account) {
        if (realmMembershipService.tenantInRealm(POOLED, tenantId).isPresent()) {
            return;
        }
        realmMembershipService.upsertMembership(RealmTenantMembership.builder()
            .refName(org + "-" + POOLED)
            .displayName(org + " in " + POOLED)
            .realmRefName(POOLED)
            .tenantId(tenantId)
            .organizationRefName(org)
            .accountId(account)
            .membershipRole(TENANT_A.equals(tenantId) ? RealmTenantMembership.MEMBERSHIP_ROLE_OWNER : RealmTenantMembership.MEMBERSHIP_ROLE_PARTICIPANT)
            .participationStatus(RealmTenantMembership.PARTICIPATION_STATUS_ACTIVE)
            .build());
    }

    private String user(String label) {
        String userId = label + "-" + suffix + "@members-invite-test.example";
        userIds.add(userId);
        return userId;
    }

    /** A user whose home tenant is the first of {@code tenants}, with a realm assignment holding {@code roles}. */
    private String member(String label, List<String> tenants, List<String> roles) {
        String userId = user(label);
        createAccount(userId, Set.of("user"), home(tenants.get(0)));
        writeAssignment(userId, roles, tenants, UserRealmRole.STATUS_ACTIVE);
        return userId;
    }

    private static DataDomain partition(String tenant) {
        boolean a = TENANT_A.equals(tenant);
        return DataDomain.builder()
            .tenantId(tenant)
            .orgRefName(a ? "org-a" : "org-b")
            .accountNum(a ? "acct-a" : "acct-b")
            .dataSegment(0)
            .ownerId("unset")
            .build();
    }

    private static DomainContext home(String tenant) {
        boolean a = TENANT_A.equals(tenant);
        return DomainContext.builder().tenantId(tenant).defaultRealm(POOLED)
            .orgRefName(a ? "org-a" : "org-b").accountId(a ? "acct-a" : "acct-b").build();
    }

    /** The verified principal of {@code userId} signed in to POOLED with a token for {@code tenant}. */
    private PrincipalContext signedIn(String userId, String tenant) {
        // Admin principal roles only permit the policy-governed save; invite authority comes from
        // the caller's credential and realm assignment.
        return new PrincipalContext.Builder()
            .withDefaultRealm(POOLED)
            .withDataDomain(PooledRealmTenantInvitePolicy.copy(partition(tenant), userId))
            .withUserId(userId)
            .withScope("Authentication")
            .withRoles(asSystem(() -> realmMembershipService.realmsForUser(userId)).stream()
                .filter(row -> POOLED.equals(row.getRealmRefName()) && UserRealmRole.STATUS_ACTIVE.equals(row.getStatus()))
                .flatMap(row -> row.getRoles().stream()).toArray(String[]::new))
            .build();
    }

    private AccessInviteRequest request(String email, String... roles) {
        AccessInviteRequest request = new AccessInviteRequest();
        request.setEmail(email);
        request.setGrantedRoles(new ArrayList<>(List.of(roles)));
        return request;
    }

    private AccessInviteResponse create(String inviter, String tenant, AccessInviteRequest request) {
        return as(signedIn(inviter, tenant), () -> inviteService.createInvite(POOLED, inviter, request));
    }

    private void createAccount(String userId, Set<String> roles, DomainContext domainContext) {
        asSystem(() -> authProviderFactory.getUserManager().createUser(userId, PASSWORD, false, roles, domainContext));
    }

    private void writeAssignment(String userId, List<String> roles, List<String> tenants, String status) {
        writeAssignment(userId, roles, tenants, status, null);
    }

    private void writeAssignment(String userId, List<String> roles, List<String> tenants, String status, String tenantRegEx) {
        asSystem(() -> {
            UserRealmRole assignment = realmMembershipService.realmsForUser(userId).stream()
                .filter(candidate -> POOLED.equals(candidate.getRealmRefName()))
                .findFirst()
                .orElseGet(() -> UserRealmRole.builder()
                    .refName("user-realm-role:" + userId + ":" + POOLED)
                    .userId(userId)
                    .realmRefName(POOLED)
                    .dataDomain(securityUtils.getSystemDataDomain())
                    .build());
            assignment.setRoles(new ArrayList<>(roles));
            assignment.setAuthorizedApplications(List.of("fixture-app"));
            assignment.setAuthorizedTenantIds(new ArrayList<>(tenants));
            assignment.setStatus(status);
            assignment.setAuthorizedTenantRegEx(tenantRegEx);
            return realmMembershipService.upsertUserRealmRole(assignment);
        });
    }

    private <T> T as(PrincipalContext principal, Supplier<T> action) {
        return SecurityCallScope.runWithContexts(principal, rContext, action);
    }

    /** Test fixtures are written as the framework system principal, like the service's own writes. */
    private <T> T asSystem(Supplier<T> action) {
        return SecurityCallScope.runWithContexts(securityUtils.getSystemPrincipalContext(), securityUtils.getSystemSecurityResourceContext(), action);
    }

    private static void assertRefused(Code expected, Executable action) {
        AccessInviteException refused = assertThrows(AccessInviteException.class, action);
        assertEquals(expected, refused.getCode(), refused.getMessage());
    }
}
