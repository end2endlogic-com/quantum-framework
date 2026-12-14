package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.auth.RoleAssignment;
import com.e2eq.framework.model.auth.RoleSource;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.security.UserGroup;
import com.e2eq.framework.model.security.UserProfile;
import com.e2eq.framework.util.EnvConfigUtils;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import io.quarkus.logging.Log;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.*;

/**
 * Centralized logic to resolve effective roles for a given identity (userId or role).
 * - If a userId is provided and a credential exists, the result includes:
 *   - roles from the access token (SecurityIdentity)
 *   - roles stored on the credential document
 *   - roles from any UserGroup memberships of the associated UserProfile
 * - If a role is provided (no credential), no expansion is performed.
 *
 * Note: Credentials and central directory groups are stored in the configured
 * system realm. Tenant-local UserProfile/UserGroup lookup remains only as a
 * compatibility fallback for embedded auth mode.
 */
@ApplicationScoped
public class IdentityRoleResolver {

    @Inject
    CredentialRepo credentialRepo;

    @Inject
    UserProfileRepo userProfileRepo;

    @Inject
    UserGroupRepo userGroupRepo;

    @Inject
    UserRealmRoleRepo userRealmRoleRepo;

    @Inject
    EnvConfigUtils envConfigUtils;

    /**
     * {@code quantum.directory.mode}. When it is {@code remote}, realm assignments live at the
     * directory owner (quantum-auth-service), so this service's local UserRealmRole copy is not
     * an authority and is never read: a stale local row could otherwise keep a role that was
     * revoked at Auth. Realm roles then come from the token Auth issued. Unset keeps the older
     * behaviour.
     */
    @ConfigProperty(name = "quantum.directory.mode")
    Optional<String> directoryMode = Optional.empty();

    @ConfigProperty(name = "quantum.security.identity-store-realm")
    Optional<String> identityStoreRealm = Optional.empty();

    boolean readsApplicationGroups() {
        return identityStoreRealm.filter(value -> !value.isBlank()).isEmpty();
    }

    boolean localRealmAssignmentsAuthoritative() {
        return directoryMode == null || directoryMode
            .map(value -> !"remote".equalsIgnoreCase(value.trim()))
            .orElse(true);
    }

    /**
     * Resolve the effective roles for an already resolved credential, also considering the access token roles
     * and user group memberships. This delegates to the centralized provenance builder to avoid duplicated logic.
     * Note: This method does not perform a realm lookup by userId; callers should ensure the identity corresponds
     * to the current principal when intending to include TOKEN roles.
     * @deprecated Use {@link #resolveEffectiveRoles(SecurityIdentity, CredentialUserIdPassword, String)} with explicit realm
     */
    @Deprecated
    public String[] resolveEffectiveRoles(SecurityIdentity identity, CredentialUserIdPassword credential) {
        // Fallback: use credential's domain context realm if available
        String realm = (credential != null && credential.getDomainContext() != null)
            ? credential.getDomainContext().getDefaultRealm()
            : null;
        return resolveEffectiveRoles(identity, credential, realm);
    }

    /**
     * Resolve the effective roles for an already resolved credential within a specific realm,
     * also considering the access token roles and user group memberships.
     * @param identity the security identity from the token
     * @param credential the user's credential
     * @param realm the target realm for UserProfile/UserGroup lookups (e.g., from X-Realm header or credential's default)
     */
    public String[] resolveEffectiveRoles(SecurityIdentity identity, CredentialUserIdPassword credential, String realm) {
        String authorityRealm = credentialHomeRealm(credential);
        return resolveEffectiveRoles(identity, credential, authorityRealm, realm);
    }

    /**
     * Resolve roles for an effective realm while keeping token and flat credential
     * authorities bound to the realm in which they were issued.
     */
    public String[] resolveEffectiveRoles(SecurityIdentity identity,
                                          CredentialUserIdPassword credential,
                                          String authorityRealm,
                                          String effectiveRealm) {
        return resolveEffectiveRoles(identity, credential, authorityRealm, effectiveRealm, null);
    }

    public String[] resolveEffectiveRoles(SecurityIdentity identity,
                                          CredentialUserIdPassword credential,
                                          String authorityRealm,
                                          String effectiveRealm,
                                          String applicationId) {
        return resolveEffectiveRoles(identity, credential, authorityRealm, effectiveRealm, applicationId,
                homeTenant(credential));
    }

    /**
     * As {@link #resolveEffectiveRoles(SecurityIdentity, CredentialUserIdPassword, String, String, String)},
     * counting a tenant-owned group only when {@code sessionTenantId} owns it (the other overloads use the
     * identity's home tenant). A group no tenant owns counts as before.
     */
    public String[] resolveEffectiveRoles(SecurityIdentity identity,
                                          CredentialUserIdPassword credential,
                                          String authorityRealm,
                                          String effectiveRealm,
                                          String applicationId,
                                          String sessionTenantId) {
        String targetRealm = requireRealm(effectiveRealm);
        LinkedHashMap<String, EnumSet<RoleSource>> provenance = new LinkedHashMap<>();
        // A token's role claims include the UserRealmRole roles of the realm it was issued for.
        // They are honored only in that realm: after a realm switch (X-Realm) the target realm's
        // own assignment supplies realm roles (REALM below) and the credential supplies the flat
        // roles, which apply in every realm by design (CREDENTIAL below). Without a credential
        // there is nothing to re-derive from, so the token's roles stand; with a credential but no
        // known authority realm they are not honored (fail closed).
        boolean tokenRolesApply = credential == null || sameRealm(authorityRealm, targetRealm);
        if (identity != null && tokenRolesApply) {
            addRoles(provenance, identity.getRoles(), RoleSource.TOKEN);
        }
        if (credential != null) {
            addRoles(provenance, credential.getRoles(), RoleSource.CREDENTIAL);
        }

        if (credential != null) {
            try {
                if (localRealmAssignmentsAuthoritative()) {
                    userRealmRoleRepo.findActiveAssignmentForRealmWithIgnoreRules(
                                    credential.getUserId(), targetRealm, envConfigUtils.getSystemRealm())
                            .ifPresent(assignment -> addRoles(provenance, assignment.getRoles(), RoleSource.REALM));
                }

                addUserGroupRoles(provenance, credential, envConfigUtils.getSystemRealm(), applicationId, sessionTenantId);
                if (readsApplicationGroups() && !sameRealm(targetRealm, envConfigUtils.getSystemRealm())) {
                    addUserGroupRoles(provenance, credential, targetRealm, applicationId, sessionTenantId);
                }
            } catch (RuntimeException e) {
                throw new IllegalStateException(String.format(
                        "Unable to resolve role authorities for user '%s' in realm '%s'",
                        credential.getUserId(), targetRealm), e);
            }
        }

        if (provenance.isEmpty()) return new String[]{"ANONYMOUS"};
        return provenance.keySet().toArray(new String[0]);
    }

    /**
     * Given an identity that may be a userId or a role, return the set of identities to use for permission evaluation.
     * If identity resolves to a credential (userId), include the user's implied roles; otherwise, treat it as a role.
     */
    public Set<String> resolveRolesForIdentity(String identity, String realm, SecurityIdentity securityIdentity) {
        return resolveRolesForIdentity(identity, realm, null, securityIdentity);
    }

    /**
     * As {@link #resolveRolesForIdentity(String, String, SecurityIdentity)}, counting only the user groups
     * that apply to {@code applicationId} (its own groups and {@code *} groups), the way a request to that
     * application resolves them. A blank {@code applicationId} counts every group.
     */
    public Set<String> resolveRolesForIdentity(String identity, String realm, String applicationId,
                                               SecurityIdentity securityIdentity) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (identity == null || identity.isBlank()) return out;
        out.add(identity);
        Map<String, EnumSet<RoleSource>> provenance = resolveRoleSources(identity, realm, applicationId, securityIdentity);
        if (!provenance.isEmpty()) {
            out.addAll(provenance.keySet());
        }
        return out;
    }

    /**
     * Resolve role provenance (role -> sources) for a given identity within a realm.
     * If the identity matches a credential, include sources from IDP, CREDENTIAL, and USERGROUP.
     * If no credential exists, only IDP roles can be derived.
     *
     * Note: Credentials and central directory groups are looked up from the
     * configured system realm. Tenant-local UserProfile/UserGroup lookup remains
     * only as a compatibility fallback for embedded auth mode.
     */
    public Map<String, EnumSet<RoleSource>> resolveRoleSources(String identity, String realm, SecurityIdentity securityIdentity) {
        return resolveRoleSources(identity, realm, null, securityIdentity);
    }

    public Map<String, EnumSet<RoleSource>> resolveRoleSources(String identity,
                                                               String realm,
                                                               String applicationId,
                                                               SecurityIdentity securityIdentity) {
        LinkedHashMap<String, EnumSet<RoleSource>> out = new LinkedHashMap<>();
        String targetRealm = requireRealm(realm);
        String systemRealm = envConfigUtils.getSystemRealm();
        Optional<CredentialUserIdPassword> credential = credentialRepo.findByUserId(identity, systemRealm, true);
        // The realm the identity's roles were resolved for, as its principal source recorded it.
        // Unknown provenance is never guessed (e.g. from the credential's home realm): the
        // identity's roles then do not count where a credential exists, which still contributes
        // its own, realm-assignment and group roles below.
        String authorityRealm = identityRealm(securityIdentity);

        // Token roles are honored only in the realm the token was issued for (see resolveEffectiveRoles).
        if (currentIdentityMatches(identity, securityIdentity)
            && (credential.isEmpty() || sameRealm(authorityRealm, targetRealm))) {
            addRoles(out, securityIdentity.getRoles(), RoleSource.TOKEN);
        }

        if (credential.isPresent()) {
            CredentialUserIdPassword cred = credential.get();
            addRoles(out, cred.getRoles(), RoleSource.CREDENTIAL);
            if (localRealmAssignmentsAuthoritative()) {
                userRealmRoleRepo.findActiveAssignmentForRealmWithIgnoreRules(
                                cred.getUserId(), targetRealm, systemRealm)
                        .ifPresent(assignment -> addRoles(out, assignment.getRoles(), RoleSource.REALM));
            }

            addUserGroupRoles(out, cred, systemRealm, applicationId, homeTenant(cred));
            if (readsApplicationGroups() && !sameRealm(targetRealm, systemRealm)) {
                addUserGroupRoles(out, cred, targetRealm, applicationId, homeTenant(cred));
            }
        }
        return out;
    }

    /**
     * The roles {@code identity} holds through platform user groups: groups stored in the system
     * realm, with no {@code ownerTenantId}, that apply to {@code applicationId}. Both conditions are
     * needed. The system realm also holds tenant-owned groups (a tenant administrator's group saved
     * without {@code X-Realm} lands there, and Launchpad organization administrators are homed
     * there); Auth sets such a group's {@code ownerTenantId} to its writer's tenant, so a blank owner
     * there means a platform principal wrote it. A group in any other realm is left out whatever
     * its owner field says. {@code realm} is the realm the authority is asked for; it is validated
     * but does not widen the lookup. The same group lookup as {@link #resolveRoleSources}.
     */
    public java.util.Set<String> platformGroupRoles(String identity, String realm, String applicationId) {
        requireRealm(realm);
        String systemRealm = envConfigUtils.getSystemRealm();
        Optional<CredentialUserIdPassword> credential = credentialRepo.findByUserId(identity, systemRealm, true);
        java.util.LinkedHashSet<String> roles = new java.util.LinkedHashSet<>();
        if (credential.isEmpty()) {
            return roles;
        }
        collectGroupRoles(roles, credential.get(), systemRealm, applicationId);
        return roles;
    }

    private void collectGroupRoles(java.util.Set<String> roles, CredentialUserIdPassword credential, String groupRealm,
                                   String applicationId) {
        for (UserGroup group : groupsOf(credential, groupRealm)) {
            if (group != null && platformOwned(group) && groupAppliesToApplication(group, applicationId)
                    && group.getRoles() != null) {
                group.getRoles().stream().filter(role -> role != null && !role.isBlank()).forEach(roles::add);
            }
        }
    }

    /**
     * A group no tenant owns: its {@code ownerTenantId} is unset or empty after {@link String#trim()}
     * (the blank Auth's writers use). Any other value, a Unicode space included, is an owner.
     */
    static boolean platformOwned(UserGroup group) {
        return group.getOwnerTenantId() == null || group.getOwnerTenantId().trim().isEmpty();
    }

    private List<UserGroup> groupsOf(CredentialUserIdPassword credential, String groupRealm) {
        if (credential == null || credential.getSubject() == null || groupRealm == null || groupRealm.isBlank()) {
            return List.of();
        }
        Optional<UserProfile> profile = userProfileRepo.getBySubject(groupRealm, credential.getSubject());
        if (profile.isEmpty()) {
            return List.of();
        }
        List<UserGroup> groups = userGroupRepo.findByUserProfileRefWithIgnoreRules(
                groupRealm, profile.get().createEntityReference());
        return groups == null ? List.of() : groups;
    }

    private void addUserGroupRoles(Map<String, EnumSet<RoleSource>> target,
                                   CredentialUserIdPassword credential,
                                   String groupRealm,
                                   String applicationId,
                                   String sessionTenantId) {
        if (credential == null || credential.getSubject() == null || groupRealm == null || groupRealm.isBlank()) {
            return;
        }
        Optional<UserProfile> profile = userProfileRepo.getBySubject(groupRealm, credential.getSubject());
        if (profile.isEmpty()) {
            return;
        }
        List<UserGroup> groups = userGroupRepo.findByUserProfileRefWithIgnoreRules(
                groupRealm, profile.get().createEntityReference());
        if (groups == null) {
            return;
        }
        for (UserGroup group : groups) {
            // A group no tenant owns grants its members as before. A tenant-owned group grants only in a
            // session of its owner tenant: another tenant's administrator naming this identity in a group
            // must not raise its roles where it acts. Platform (realm-wide) authority is decided
            // separately, by platformGroupRoles, which counts only ownerless system-realm groups.
            if (group != null && groupAppliesToApplication(group, applicationId)
                    && grantsInSessionTenant(group, sessionTenantId)) {
                addRoles(target, group.getRoles(), RoleSource.USERGROUP);
            }
        }
    }

    /** A group no tenant owns, or one {@code sessionTenantId} owns. */
    static boolean grantsInSessionTenant(UserGroup group, String sessionTenantId) {
        if (platformOwned(group)) {
            return true;
        }
        return sessionTenantId != null && group.getOwnerTenantId().trim().equals(sessionTenantId.trim());
    }

    /** The tenant the identity is homed in: its credential's {@code domainContext.tenantId}. */
    static String homeTenant(CredentialUserIdPassword credential) {
        if (credential == null || credential.getDomainContext() == null) {
            return null;
        }
        String tenant = credential.getDomainContext().getTenantId();
        return tenant == null || tenant.isBlank() ? null : tenant.trim();
    }

    /**
     * {@code roles}, resolved for the identity's home tenant, adjusted to the tenant the session
     * selected: the roles only groups its home tenant owns gave are dropped, and the roles of groups
     * {@code sessionTenantId} owns are added. Unchanged when no tenant was selected or the home tenant
     * was. A role another source also gives (the credential, the realm assignment, a group no tenant
     * owns, a group the selected tenant owns) is kept. Under a remote directory the roles came from Auth,
     * which applied this rule for the selected tenant, so they are returned unchanged and no local store is read;
     * likewise without a local credential (roles supplied by a claims provider).
     */
    public String[] withSessionTenantGroups(String[] roles, CredentialUserIdPassword credential, String realm,
                                            String applicationId, String sessionTenantId) {
        if (roles == null || credential == null || credential.getSubject() == null || sessionTenantId == null
                || sessionTenantId.isBlank() || realm == null || realm.isBlank()
                || !localRealmAssignmentsAuthoritative()) {
            return roles;
        }
        String systemRealm = envConfigUtils.getSystemRealm();
        String home = homeTenant(credential);
        String session = sessionTenantId.trim();
        if (session.equals(home)) {
            return roles;
        }
        java.util.Set<String> homeOnly = new java.util.LinkedHashSet<>();
        java.util.Set<String> kept = new java.util.LinkedHashSet<>();
        java.util.Set<String> added = new java.util.LinkedHashSet<>();
        addAll(kept, credential.getRoles() == null ? null : java.util.Arrays.asList(credential.getRoles()));
        userRealmRoleRepo.findActiveAssignmentForRealmWithIgnoreRules(credential.getUserId(), realm, systemRealm)
                .ifPresent(assignment -> addAll(kept, assignment.getRoles()));
        List<UserGroup> groups = new java.util.ArrayList<>(groupsOf(credential, systemRealm));
        if (readsApplicationGroups() && !sameRealm(realm, systemRealm)) {
            groups.addAll(groupsOf(credential, realm));
        }
        for (UserGroup group : groups) {
            if (group == null || !groupAppliesToApplication(group, applicationId)) {
                continue;
            }
            if (platformOwned(group)) {
                addAll(kept, group.getRoles());
            } else if (group.getOwnerTenantId().trim().equals(session)) {
                addAll(added, group.getRoles());
            } else if (home != null && group.getOwnerTenantId().trim().equals(home)) {
                addAll(homeOnly, group.getRoles());
            }
        }
        homeOnly.removeAll(kept);
        homeOnly.removeAll(added);
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (String role : roles) {
            if (role != null && !homeOnly.contains(role)) {
                out.add(role);
            }
        }
        out.addAll(added);
        if (out.size() > 1) {
            out.remove("ANONYMOUS");
        }
        return out.isEmpty() ? new String[]{"ANONYMOUS"} : out.toArray(new String[0]);
    }

    private static void addAll(java.util.Set<String> target, java.util.Collection<String> roles) {
        if (roles != null) {
            roles.stream().filter(role -> role != null && !role.isBlank()).forEach(target::add);
        }
    }

    static boolean groupAppliesToApplication(UserGroup group, String applicationId) {
        String groupApplication = group.getApplicationId();
        if (applicationId == null || applicationId.isBlank()) {
            return true;
        }
        return groupApplication != null
                && ("*".equals(groupApplication.trim())
                    || groupApplication.trim().equalsIgnoreCase(applicationId.trim()));
    }

    private String credentialHomeRealm(CredentialUserIdPassword credential) {
        if (credential == null || credential.getDomainContext() == null) return null;
        return credential.getDomainContext().getDefaultRealm();
    }

    /** The realm the identity's roles were resolved for, as its principal source recorded it. */
    private String identityRealm(SecurityIdentity identity) {
        return com.e2eq.framework.model.securityrules.PrincipalIdentityAttributes.rolesRealm(identity);
    }

    private boolean currentIdentityMatches(String identity, SecurityIdentity securityIdentity) {
        if (identity == null || securityIdentity == null || securityIdentity.getPrincipal() == null) return false;
        if (identity.equals(securityIdentity.getPrincipal().getName())) return true;
        Object userId = securityIdentity.getAttribute("userId");
        return userId instanceof String s && identity.equals(s);
    }

    private String requireRealm(String realm) {
        if (realm == null || realm.isBlank()) {
            throw new IllegalArgumentException("A non-blank realm is required for role resolution");
        }
        return realm.trim();
    }

    private boolean sameRealm(String left, String right) {
        return left != null && right != null && left.equalsIgnoreCase(right);
    }

    private void addRoles(Map<String, EnumSet<RoleSource>> target,
                          Collection<String> roles,
                          RoleSource source) {
        if (roles == null) return;
        for (String role : roles) {
            if (role == null || role.isBlank()) continue;
            target.computeIfAbsent(role, ignored -> EnumSet.noneOf(RoleSource.class)).add(source);
        }
    }

    private void addRoles(Map<String, EnumSet<RoleSource>> target,
                          String[] roles,
                          RoleSource source) {
        addRoles(target, roles == null ? null : Arrays.asList(roles), source);
    }

    /** Small immutable DTO bundling the union of roles with their assignments. */
    public static final class RoleResolutionResult {
        private final java.util.Set<String> roles;
        private final java.util.List<RoleAssignment> assignments;

        public RoleResolutionResult(java.util.Set<String> roles, java.util.List<RoleAssignment> assignments) {
            this.roles = (roles == null) ? java.util.Set.of() : java.util.Set.copyOf(roles);
            this.assignments = (assignments == null) ? java.util.List.of() : java.util.List.copyOf(assignments);
        }

        public java.util.Set<String> getRoles() { return roles; }
        public java.util.List<RoleAssignment> getAssignments() { return assignments; }
    }

    /**
     * Convenience API for plugins/framework callers: build both the union of roles and the
     * corresponding roleAssignments (with provenance) in one call. The returned roles set is the
     * key set of the provenance map and therefore never includes the raw identity/userId.
     */
    public RoleResolutionResult buildRoleResolution(String identity, String realm, SecurityIdentity securityIdentity) {
        Map<String, EnumSet<RoleSource>> provenance = resolveRoleSources(identity, realm, securityIdentity);
        // Union of roles is the provenance key set; avoid nulls and blanks
        java.util.LinkedHashSet<String> roles = new java.util.LinkedHashSet<>();
        for (String r : provenance.keySet()) {
            if (r != null && !r.isBlank()) roles.add(r);
        }
        java.util.List<RoleAssignment> assignments = toAssignments(provenance);
        return new RoleResolutionResult(roles, assignments);
    }

    public RoleResolutionResult buildRoleResolution(String identity,
                                                     String realm,
                                                     String applicationId,
                                                     SecurityIdentity securityIdentity) {
        Map<String, EnumSet<RoleSource>> provenance = resolveRoleSources(
                identity, realm, applicationId, securityIdentity);
        java.util.LinkedHashSet<String> roles = new java.util.LinkedHashSet<>();
        for (String role : provenance.keySet()) {
            if (role != null && !role.isBlank()) roles.add(role);
        }
        return new RoleResolutionResult(roles, toAssignments(provenance));
    }

    /** Utility to convert provenance map to role assignments list. */
    public List<RoleAssignment> toAssignments(Map<String, EnumSet<RoleSource>> provenance) {
        if (provenance == null || provenance.isEmpty()) return List.of();
        return provenance.entrySet().stream()
                .map(e -> new RoleAssignment(e.getKey(), e.getValue()))
                .toList();
    }
}
