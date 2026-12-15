package com.e2eq.framework.rest.filters;

import com.e2eq.framework.model.persistent.base.EntityReference;
import com.e2eq.framework.model.security.CredentialUserIdPassword;
import com.e2eq.framework.model.security.UserGroup;
import com.e2eq.framework.model.security.UserProfile;
import com.e2eq.framework.model.persistent.morphia.UserGroupRepo;
import com.e2eq.framework.model.persistent.morphia.IdentityRoleResolver;
import com.e2eq.framework.model.persistent.morphia.UserProfileRepo;
import com.e2eq.framework.model.persistent.morphia.UserRealmRoleRepo;
import com.e2eq.framework.model.security.UserRealmRole;
import com.e2eq.framework.util.EnvConfigUtils;
import io.quarkus.security.identity.SecurityIdentity;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for SecurityFilter.resolveEffectiveRoles.
 * These tests validate that roles are the union of:
 * Signed SecurityIdentity roles must not restore revoked grants.
 * - CredentialUserIdPassword roles
 * - Roles from all UserGroups associated to the UserProfile referenced by the credential's subject
 */
public class SecurityFilterResolveEffectiveRolesTest {

    private static SecurityIdentity identityWithRoles(Set<String> roles) {
        return (SecurityIdentity) java.lang.reflect.Proxy.newProxyInstance(
                SecurityIdentity.class.getClassLoader(),
                new Class[]{SecurityIdentity.class},
                (proxy, method, args) -> {
                    if ("getRoles".equals(method.getName())) {
                        return roles;
                    }
                    Class<?> rt = method.getReturnType();
                    if (rt.equals(boolean.class)) return false;
                    if (rt.isPrimitive()) {
                        if (rt.equals(int.class)) return 0;
                        if (rt.equals(long.class)) return 0L;
                        if (rt.equals(double.class)) return 0.0;
                        if (rt.equals(float.class)) return 0f;
                        if (rt.equals(short.class)) return (short)0;
                        if (rt.equals(byte.class)) return (byte)0;
                        if (rt.equals(char.class)) return (char)0;
                    }
                    return null;
                }
        );
    }

    // Simple stubs for repos
    private static class StubUserProfileRepo extends UserProfileRepo {
        private final Map<String, UserProfile> bySubject = new HashMap<>();
        public void put(UserProfile up, String subject) { bySubject.put("*::" + subject, up); }
        public void put(String realm, UserProfile up, String subject) { bySubject.put(realm + "::" + subject, up); }
        @Override
        public Optional<UserProfile> getBySubject(String realm, String subject) {
            UserProfile profile = bySubject.get(realm + "::" + subject);
            if (profile == null) {
                profile = bySubject.get("*::" + subject);
            }
            return Optional.ofNullable(profile);
        }
        @Override
        public Optional<UserProfile> getBySubject(String subject) { return Optional.ofNullable(bySubject.get("*::" + subject)); }
    }

    private static class StubUserGroupRepo extends UserGroupRepo {
        private final Map<String, List<UserGroup>> byEntityRef = new HashMap<>();
        public void put(EntityReference ref, List<UserGroup> groups) { byEntityRef.put(ref.getEntityRefName(), groups); }
        public void put(String realm, EntityReference ref, List<UserGroup> groups) { byEntityRef.put(realm + "::" + ref.getEntityRefName(), groups); }
        @Override
        public List<UserGroup> findByUserProfileRef(EntityReference userProfileRef) {
            return byEntityRef.getOrDefault(userProfileRef.getEntityRefName(), Collections.emptyList());
        }
        @Override
        public List<UserGroup> findByUserProfileRefWithIgnoreRules(String realm, EntityReference userProfileRef) {
            return byEntityRef.getOrDefault(
                    realm + "::" + userProfileRef.getEntityRefName(),
                    findByUserProfileRef(userProfileRef));
        }
    }

    private static class StubUserRealmRoleRepo extends UserRealmRoleRepo {
        @Override
        public Optional<UserRealmRole> findActiveAssignmentForRealmWithIgnoreRules(
                String userId, String realmRefName, String systemRealmId) {
            return Optional.empty();
        }
    }

    private static SecurityFilter newFilterWithRepos(StubUserProfileRepo upr, StubUserGroupRepo ugr) throws Exception {
        SecurityFilter filter = new SecurityFilter();
        setField(filter, "userProfileRepo", upr);
        setField(filter, "userGroupRepo", ugr);
        IdentityRoleResolver resolver = new IdentityRoleResolver();
        setDeclaredField(resolver, IdentityRoleResolver.class, "userProfileRepo", upr);
        setDeclaredField(resolver, IdentityRoleResolver.class, "userGroupRepo", ugr);
        setDeclaredField(resolver, IdentityRoleResolver.class, "userRealmRoleRepo", new StubUserRealmRoleRepo());
        EnvConfigUtils envConfig = new EnvConfigUtils();
        envConfig.setSystemRealm("system-com");
        setDeclaredField(resolver, IdentityRoleResolver.class, "envConfigUtils", envConfig);
        setField(filter, "identityRoleResolver", resolver);
        return filter;
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        setDeclaredField(target, SecurityFilter.class, fieldName, value);
    }

    private static void setDeclaredField(Object target, Class<?> owner, String fieldName, Object value) throws Exception {
        Field f = owner.getDeclaredField(fieldName);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static String[] invokeResolveEffectiveRoles(
            SecurityFilter filter,
            SecurityIdentity identity,
            CredentialUserIdPassword cred,
            String realm) throws Exception {
        Method m = SecurityFilter.class.getDeclaredMethod(
                "resolveEffectiveRoles", SecurityIdentity.class, CredentialUserIdPassword.class, String.class);
        m.setAccessible(true);
        return (String[]) m.invoke(filter, identity, cred, realm);
    }

    @Test
    public void testUnionOfStoredCredentialAndUserGroupRoles() throws Exception {
        // Identity roles
        Set<String> identityRoles = new HashSet<>(Arrays.asList("user", "viewer"));
        SecurityIdentity identity = identityWithRoles(identityRoles);

        // Credential with roles and subject
        String subject = "sub-123";
        CredentialUserIdPassword cred = CredentialUserIdPassword.builder()
                .userId("u1")
                .subject(subject)
                .domainContext(com.e2eq.framework.model.security.DomainContext.builder()
                        .tenantId("t1").defaultRealm("realmA").orgRefName("org1").accountId("acct1").build())
                .lastUpdate(new Date())
                .roles(new String[]{"editor", "user"}) // note: overlap with identity "user"
                .build();

        // UserProfile referenced by subject
        UserProfile userProfile = UserProfile.builder()
                .credentialUserIdPasswordRef(EntityReference.builder().entityRefName(subject).entityDisplayName("cred").build())
                .email("test@example.com")
                .build();

        // Ensure UserProfile has a refName and displayName so createEntityReference() works
        userProfile.setRefName("userProfile-" + subject);
        userProfile.setDisplayName("User Profile for " + subject);

        // UserGroups that include this profile with their roles
        UserGroup group1 = new UserGroup();
        group1.setRoles(Arrays.asList("user", "admin"));
        group1.setDataDomain(new com.e2eq.framework.model.persistent.base.DataDomain("org1", "acct1", "t1", 0, "u1"));
        UserGroup group2 = new UserGroup();
        group2.setRoles(Arrays.asList("developer"));
        group2.setDataDomain(group1.getDataDomain());

        // Stub repos wired with data
        StubUserProfileRepo upr = new StubUserProfileRepo();
        upr.put(userProfile, subject);

        StubUserGroupRepo ugr = new StubUserGroupRepo();
        ugr.put(userProfile.createEntityReference(), Arrays.asList(group1, group2));

        SecurityFilter filter = newFilterWithRepos(upr, ugr);

        String[] effective = invokeResolveEffectiveRoles(filter, identity, cred, "realmA");
        Set<String> result = new HashSet<>(Arrays.asList(effective));

        // Stored grants alone decide; the signed viewer grant must not survive revocation.
        Set<String> expected = new HashSet<>(Arrays.asList("user", "editor", "admin", "developer"));
        assertEquals(expected, result, "Effective roles should be the union without duplicates");
    }

    @Test
    public void testSystemRealmUserGroupRolesApplyWhenResolvingTenantRealm() throws Exception {
        SecurityIdentity identity = identityWithRoles(Set.of());
        String subject = "sub-central";
        CredentialUserIdPassword cred = CredentialUserIdPassword.builder()
                .userId("u-central")
                .subject(subject)
                .domainContext(com.e2eq.framework.model.security.DomainContext.builder()
                        .tenantId("tenant-a").defaultRealm("tenant-a").orgRefName("org1").accountId("acct1").build())
                .lastUpdate(new Date())
                .roles(new String[]{"user"})
                .build();

        UserProfile centralProfile = UserProfile.builder()
                .credentialUserIdPasswordRef(EntityReference.builder().entityRefName(subject).entityDisplayName("cred").build())
                .email("central@example.com")
                .build();
        centralProfile.setRefName("central-userProfile-" + subject);
        centralProfile.setDisplayName("Central User Profile for " + subject);

        UserGroup adminGroup = new UserGroup();
        adminGroup.setRoles(Arrays.asList("admin", "user"));
        // Identity-store placement is separate from the canonical tenant that owns this grant.
        adminGroup.setDataDomain(new com.e2eq.framework.model.persistent.base.DataDomain("org1", "acct1", "tenant-a", 0, "u-central"));

        StubUserProfileRepo upr = new StubUserProfileRepo();
        upr.put("system-com", centralProfile, subject);

        StubUserGroupRepo ugr = new StubUserGroupRepo();
        ugr.put("system-com", centralProfile.createEntityReference(), List.of(adminGroup));

        SecurityFilter filter = newFilterWithRepos(upr, ugr);

        String[] effective = invokeResolveEffectiveRoles(filter, identity, cred, "tenant-a");
        Set<String> result = new HashSet<>(Arrays.asList(effective));

        assertEquals(Set.of("user", "admin"), result,
                "Central system-realm user group roles should apply to tenant authorization without duplicates");
    }

    @Test
    public void testCredentialRolesSurviveRealmOverride() throws Exception {
        SecurityIdentity identity = identityWithRoles(Set.of("admin", "user"));
        CredentialUserIdPassword cred = CredentialUserIdPassword.builder()
                .userId("mingardia")
                .subject("sub-admin")
                .domainContext(com.e2eq.framework.model.security.DomainContext.builder()
                        .tenantId("quantum-auth")
                        .defaultRealm("quantum-auth")
                        .orgRefName("system")
                        .accountId("0000000001")
                        .build())
                .lastUpdate(new Date())
                .roles(new String[]{"admin", "user"})
                .build();

        SecurityFilter filter = newFilterWithRepos(new StubUserProfileRepo(), new StubUserGroupRepo());

        String[] effective = invokeResolveEffectiveRoles(filter, identity, cred, "century-logistics");
        Set<String> result = new HashSet<>(Arrays.asList(effective));

        assertEquals(Set.of("admin", "user"), result,
                "A wildcard-authorized admin must not lose flat token/credential roles when X-Realm changes the data realm");
    }

    @Test
    public void testAnonymousWhenNoRolesAnywhere() throws Exception {
        SecurityIdentity identity = identityWithRoles(Collections.emptySet());
        // No credential provided -> also exercises identity == provided but empty, and no profile/groups
        StubUserProfileRepo upr = new StubUserProfileRepo();
        StubUserGroupRepo ugr = new StubUserGroupRepo();
        SecurityFilter filter = newFilterWithRepos(upr, ugr);

        String[] effective = invokeResolveEffectiveRoles(filter, identity, null, "system-com");
        assertArrayEquals(new String[]{"ANONYMOUS"}, effective);
    }
}
