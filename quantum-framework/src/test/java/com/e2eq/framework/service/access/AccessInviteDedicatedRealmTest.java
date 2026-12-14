package com.e2eq.framework.service.access;

import com.e2eq.framework.api.system.SystemDirectory;
import com.e2eq.framework.model.auth.AuthProviderFactory;
import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.morphia.MorphiaDataStoreWrapper;
import com.e2eq.framework.model.security.AccessInvite;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.security.DomainContext;
import com.e2eq.framework.model.security.Realm;
import com.e2eq.framework.model.security.RealmDeploymentType;
import com.e2eq.framework.model.security.RealmTenancyMode;
import com.e2eq.framework.model.security.UserProfile;
import com.e2eq.framework.model.security.UserRealmRole;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.SecurityCallScope;
import com.e2eq.framework.persistent.BaseRepoTest;
import com.e2eq.framework.rest.requests.AccessInviteAcceptRequest;
import com.e2eq.framework.rest.requests.AccessInviteRequest;
import com.e2eq.framework.rest.responses.AccessInviteAcceptResponse;
import com.e2eq.framework.rest.responses.AccessInviteResponse;
import com.e2eq.framework.system.membership.RealmMembershipService;
import com.e2eq.framework.util.EnvConfigUtils;
import com.e2eq.framework.util.SecurityUtils;
import dev.morphia.query.filters.Filters;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Invites in a dedicated realm that has one customer of its own, distinct from the process-wide
 * default data domain ({@code quantum.realmConfig.default*}). One Auth serves many such realms, so
 * the invite record must live in the inviter's verified partition, which is the realm's customer:
 * the realm administrator's write rule ("tenant admin can administer the tenant records": {@code dataDomain.tenantId:${pTenantId}})
 * only admits records of its own tenant.
 */
@QuarkusTest
class AccessInviteDedicatedRealmTest extends BaseRepoTest {

    private static final String PASSWORD = "Inv1te-Dedicated-P@ssw0rd!";

    private static final String REALM = "invite-dedicated-test";
    private static final String CUSTOMER_TENANT = "dedicated-customer.invite-test";
    private static final String CUSTOMER_ORG = "dedicated-customer-org";
    private static final String CUSTOMER_ACCOUNT = "dedicated-customer-acct";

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
    SecurityUtils securityUtils;

    private RealmAccessPolicyFixture policies;
    private String suffix;
    private final List<String> userIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        policies = new RealmAccessPolicyFixture(ruleContext);
        suffix = UUID.randomUUID().toString().substring(0, 8);
        asSystem(() -> systemDirectory.findRealmByRefName(REALM).orElseGet(() -> systemDirectory.registerRealm(Realm.builder().applicationRef(com.e2eq.framework.model.persistent.base.EntityReference.builder().entityRefName("access-test-app").entityDisplayName("Access test").build())
            .refName(REALM)
            .displayName(REALM)
            .databaseName(REALM)
            .emailDomain(CUSTOMER_TENANT)
            .tenancyMode(RealmTenancyMode.SINGLE_TENANT)
            .deploymentType(RealmDeploymentType.DEDICATED)
            .domainContext(customerHome())
            .build())));
    }

    @AfterEach
    void tearDown() {
        policies.close();
        String systemRealm = envConfigUtils.getSystemRealm();
        for (String userId : userIds) {
            morphiaDataStoreWrapper.getDataStore(systemRealm).find(CredentialUserIdPassword.class)
                .filter(Filters.eq("userId", userId)).delete(new dev.morphia.DeleteOptions().multi(true));
            morphiaDataStoreWrapper.getDataStore(systemRealm).find(UserRealmRole.class)
                .filter(Filters.eq("userId", userId)).delete(new dev.morphia.DeleteOptions().multi(true));
        }
        for (String r : List.of(systemRealm, REALM)) {
            morphiaDataStoreWrapper.getDataStore(r).find(UserProfile.class)
                .filter(Filters.in("userId", userIds)).delete(new dev.morphia.DeleteOptions().multi(true));
        }
        morphiaDataStoreWrapper.getDataStore(REALM).find(AccessInvite.class)
            .filter(Filters.in("invitedByUserId", userIds)).delete(new dev.morphia.DeleteOptions().multi(true));
        userIds.clear();
    }

    @Test
    void realmAdminInvitesIntoTheRealmsOwnCustomer() {
        assertNotEquals(CUSTOMER_TENANT, securityUtils.getDefaultDataDomain().getTenantId(),
            "the realm's customer must differ from the process default for this case to mean anything");
        String admin = realmAdmin("admin");
        String invitee = user("invitee");

        AccessInviteResponse invite = create(admin, request(invitee, "user"));

        assertEquals(DedicatedRealmInvitePolicy.ID, invite.getAcceptancePolicy());
        AccessInvite stored = storedInvite(invite);
        assertEquals(CUSTOMER_TENANT, stored.getDataDomain().getTenantId(), "the invite lives in the realm's customer");
        assertEquals(CUSTOMER_ORG, stored.getDataDomain().getOrgRefName());
        assertEquals(CUSTOMER_ACCOUNT, stored.getDataDomain().getAccountNum());
        assertEquals(admin, stored.getDataDomain().getOwnerId(), "the inviter owns the invite record");
        assertEquals(invite.getScope().getDataDomain().getTenantId(), stored.getDataDomain().getTenantId(),
            "the record is the inviter's verified partition, not the process default");

        // The realm admin manages the invite it created under its own rules.
        assertEquals(invite.getRefName(), as(adminPrincipal(admin), () -> inviteService.getInvite(REALM, invite.getRefName())).getRefName());

        AccessInviteAcceptResponse accepted = acceptAnonymously(invite, invitee);
        assertEquals(CUSTOMER_TENANT, accepted.getTenantId());
        UserRealmRole assignment = asSystem(() -> realmMembershipService.realmsForUser(invitee)).stream()
            .filter(candidate -> REALM.equals(candidate.getRealmRefName()))
            .findFirst()
            .orElseThrow();
        assertEquals(List.of(CUSTOMER_TENANT), assignment.getAuthorizedTenantIds());
        assertEquals(CUSTOMER_TENANT, assignment.getDataDomain().getTenantId());

        UserProfile profile = realmProfile(invitee);
        assertEquals(CUSTOMER_TENANT, profile.getDataDomain().getTenantId(), "the invitee's realm profile lives in the realm's customer");
        assertEquals(CUSTOMER_ORG, profile.getDataDomain().getOrgRefName());
        assertEquals(invitee, profile.getDataDomain().getOwnerId());
    }

    @Test
    void realmAdminCanRevokeItsDedicatedRealmInvite() {
        String admin = realmAdmin("revoker");
        AccessInviteResponse invite = create(admin, request(user("revoked")));
        AccessInviteResponse revoked = as(adminPrincipal(admin), () -> inviteService.revokeInvite(REALM, invite.getRefName()));
        assertEquals(AccessInvite.Status.REVOKED.name(), revoked.getStatus());
    }

    // ---- helpers ---------------------------------------------------------------------------

    private static DomainContext customerHome() {
        return DomainContext.builder()
            .tenantId(CUSTOMER_TENANT)
            .orgRefName(CUSTOMER_ORG)
            .accountId(CUSTOMER_ACCOUNT)
            .defaultRealm(REALM)
            .build();
    }

    private String user(String label) {
        String userId = label + "-" + suffix + "@dedicated-invite-test.example";
        userIds.add(userId);
        return userId;
    }

    /** A realm administrator: home realm REALM in the realm's customer, realm role admin. */
    private String realmAdmin(String label) {
        String userId = user(label);
        asSystem(() -> authProviderFactory.getUserManager().createUser(userId, PASSWORD, false, Set.of("user"), customerHome()));
        asSystem(() -> realmMembershipService.upsertUserRealmRole(UserRealmRole.builder()
            .refName("user-realm-role:" + userId + ":" + REALM)
            .userId(userId)
            .realmRefName(REALM)
            .status(UserRealmRole.STATUS_ACTIVE)
            .roles(new ArrayList<>(List.of("admin", "user")))
            .authorizedTenantIds(new ArrayList<>(List.of(CUSTOMER_TENANT)))
            .dataDomain(customerHome().toDataDomain(userId))
            .build()));
        return userId;
    }

    /** The verified principal of the signed-in realm admin: the realm's customer, its own owner id. */
    private PrincipalContext adminPrincipal(String userId) {
        DataDomain own = customerHome().toDataDomain(userId);
        return new PrincipalContext.Builder()
            .withDefaultRealm(REALM)
            .withDataDomain(own)
            .withUserId(userId)
            .withScope("Authentication")
            .withRoles(new String[]{"admin", "user"})
            .build();
    }

    private AccessInviteRequest request(String email, String... roles) {
        AccessInviteRequest request = new AccessInviteRequest();
        request.setEmail(email);
        request.setGrantedRoles(new ArrayList<>(List.of(roles)));
        return request;
    }

    private AccessInviteResponse create(String admin, AccessInviteRequest request) {
        return as(adminPrincipal(admin), () -> inviteService.createInvite(REALM, admin, request));
    }

    private AccessInviteAcceptResponse acceptAnonymously(AccessInviteResponse invite, String invitee) {
        AccessInviteAcceptRequest request = new AccessInviteAcceptRequest();
        request.setRealm(REALM);
        request.setToken(invite.getInviteToken());
        request.setPassword(PASSWORD);
        PrincipalContext anonymous = SecurityCallScope.anonymous(REALM, testUtils.getTestDataDomain(), envConfigUtils.getAnonymousUserId());
        return SecurityCallScope.runWithContexts(anonymous, rContext, () -> inviteService.acceptInvite(request));
    }

    private AccessInvite storedInvite(AccessInviteResponse invite) {
        try (var cursor = morphiaDataStoreWrapper.getDataStore(REALM).find(AccessInvite.class)
            .filter(Filters.eq("refName", invite.getRefName())).iterator()) {
            return cursor.toList().get(0);
        }
    }

    private UserProfile realmProfile(String userId) {
        try (var cursor = morphiaDataStoreWrapper.getDataStore(REALM).find(UserProfile.class)
            .filter(Filters.eq("userId", userId)).iterator()) {
            List<UserProfile> found = cursor.toList();
            assertEquals(1, found.size());
            return found.get(0);
        }
    }

    private <T> T as(PrincipalContext principal, Supplier<T> action) {
        return SecurityCallScope.runWithContexts(principal, rContext, action);
    }

    private <T> T asSystem(Supplier<T> action) {
        return SecurityCallScope.runWithContexts(securityUtils.getSystemPrincipalContext(), securityUtils.getSystemSecurityResourceContext(), action);
    }
}
