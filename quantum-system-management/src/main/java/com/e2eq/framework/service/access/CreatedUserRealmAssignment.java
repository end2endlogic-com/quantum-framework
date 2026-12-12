package com.e2eq.framework.service.access;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.DomainContext;
import com.e2eq.framework.model.security.UserRealmRole;
import com.e2eq.framework.system.membership.RealmMembershipService;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Gives a newly created user an active assignment in the realm it was created in.
 *
 * <p>A credential and profile alone let the user sign in, but in a multi-tenant realm every later
 * request is refused with "Principal has no active assignment in realm". Creating a user is meant to
 * produce a user that works, so the create path writes the assignment as well: the realm the caller
 * was resolved into, the tenant the user was created for, and the roles the create request named.
 *
 * <p>The assignment is written only for the tenant the creator is itself acting in, unless the
 * creator is a system principal. A request that names another tenant is left as it was before this
 * class existed (credential and profile only), so creating a user never reaches further than the
 * creator's own tenant.
 */
@ApplicationScoped
public class CreatedUserRealmAssignment {

    @Inject
    RealmMembershipService realmMembershipService;

    /**
     * Writes (or completes) the new user's assignment in {@code realm}.
     *
     * @return the stored assignment, or empty when none was written and why is logged
     */
    public Optional<UserRealmRole> ensure(String userId, String subject, String realm, Collection<String> roles,
                                          DataDomain creatorDomain, DomainContext requested, boolean creatorIsSystem) {
        if (blank(userId) || blank(realm)) {
            Log.infof("CreatedUserRealmAssignment: no realm assignment written for user %s: no realm the creator may assign in", userId);
            return Optional.empty();
        }
        Optional<UserRealmRole> planned = plan(
                realmMembershipService.assignmentForUser(userId, realm).orElse(null),
                userId, subject, realm, roles, creatorDomain, requested, creatorIsSystem);
        if (planned.isEmpty()) {
            Log.infof("CreatedUserRealmAssignment: no realm assignment written for user %s in realm %s", userId, realm);
            return Optional.empty();
        }
        return Optional.of(realmMembershipService.upsertUserRealmRole(planned.get()));
    }

    /**
     * The realm the new user's assignment belongs in: the realm the creator's request resolved to
     * (its principal's realm), which is the realm the new user works in and is checked against on
     * every later request. It is not the realm the user records are stored in: an identity service
     * keeps credentials and profiles in its own realm, and an assignment written there is never
     * found. A system principal may name another realm in the request; anyone else naming a realm
     * other than its own gets no assignment. {@code storageRealm} is used only when the creator's
     * principal names no realm. Pure, for tests.
     */
    public static String realmFor(String creatorRealm, DomainContext requested, String storageRealm, boolean creatorIsSystem) {
        String own = blank(creatorRealm) ? (blank(storageRealm) ? null : storageRealm.trim()) : creatorRealm.trim();
        String named = requested == null || blank(requested.getDefaultRealm()) ? null : requested.getDefaultRealm().trim();
        if (named == null || named.equals(own)) {
            return own;
        }
        return creatorIsSystem ? named : null;
    }

    /** The assignment to store, or empty when this create must not write one. Pure, for tests. */
    static Optional<UserRealmRole> plan(UserRealmRole existing, String userId, String subject, String realm,
                                        Collection<String> roles, DataDomain creatorDomain, DomainContext requested,
                                        boolean creatorIsSystem) {
        if (blank(userId) || blank(realm)) {
            return Optional.empty();
        }
        String creatorTenant = creatorDomain == null ? null : creatorDomain.getTenantId();
        String tenant = requested != null && !blank(requested.getTenantId()) ? requested.getTenantId() : creatorTenant;
        if (blank(tenant)) {
            return Optional.empty();
        }
        tenant = tenant.trim();
        if (!creatorIsSystem && (blank(creatorTenant) || !tenant.equals(creatorTenant.trim()))) {
            return Optional.empty();
        }
        if (roles != null && roles.stream().anyMatch(UserRealmRole::isReservedExternalRole)) {
            // An external user is sponsored into a tenant through an invite, never created with roles.
            return Optional.empty();
        }
        String org = requested != null && !blank(requested.getOrgRefName())
                ? requested.getOrgRefName() : (creatorDomain == null ? null : creatorDomain.getOrgRefName());
        String account = requested != null && !blank(requested.getAccountId())
                ? requested.getAccountId() : (creatorDomain == null ? null : creatorDomain.getAccountNum());

        UserRealmRole assignment = existing != null ? existing : UserRealmRole.builder()
                .refName("user-realm-role:" + userId + ":" + realm)
                .displayName(userId + " in " + realm)
                .userId(userId)
                .realmRefName(realm)
                .build();
        if (blank(assignment.getSubject())) {
            assignment.setSubject(subject);
        }
        assignment.setRoles(unionIgnoreCase(assignment.getRoles(), roles));
        Set<String> tenants = new LinkedHashSet<>();
        if (assignment.getAuthorizedTenantIds() != null) {
            tenants.addAll(assignment.getAuthorizedTenantIds());
        }
        tenants.add(tenant);
        assignment.setAuthorizedTenantIds(new ArrayList<>(tenants));
        if (blank(assignment.getSponsoringOrgRefName())) {
            assignment.setSponsoringOrgRefName(org);
        }
        assignment.setStatus(UserRealmRole.STATUS_ACTIVE);
        if (assignment.getDataDomain() == null && !blank(org) && !blank(account)) {
            assignment.setDataDomain(DataDomain.builder()
                    .orgRefName(org)
                    .accountNum(account)
                    .tenantId(tenant)
                    .ownerId(userId)
                    .build());
        }
        return Optional.of(assignment);
    }

    private static List<String> unionIgnoreCase(Collection<String> current, Collection<String> added) {
        List<String> out = new ArrayList<>();
        for (Collection<String> source : List.of(current == null ? List.<String>of() : current,
                added == null ? List.<String>of() : added)) {
            for (String role : source) {
                if (blank(role)) {
                    continue;
                }
                String trimmed = role.trim();
                if (out.stream().noneMatch(trimmed::equalsIgnoreCase)) {
                    out.add(trimmed);
                }
            }
        }
        return out;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
