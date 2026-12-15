package com.e2eq.framework.rest.filters;

import com.e2eq.framework.api.system.SystemDirectory;
import com.e2eq.framework.model.auth.AuthProviderFactory;
import com.e2eq.framework.model.auth.AuthProvider;
import io.quarkus.security.identity.SecurityIdentity;
import java.lang.reflect.Proxy;
import com.e2eq.framework.model.auth.ClaimsAuthProvider;
import com.e2eq.framework.model.auth.ProviderClaims;
import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.morphia.*;
import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.persistent.BaseRepoTest;
import com.e2eq.framework.security.principal.PrincipalContextRequest;
import com.e2eq.framework.system.membership.RealmMembershipService;
import com.e2eq.framework.util.EnvConfigUtils;
import com.e2eq.framework.util.SecurityUtils;
import dev.morphia.DeleteOptions;
import dev.morphia.query.filters.Filters;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Real Mongo authority reads at the shared switch boundary, for both base-context builders. */
@QuarkusTest
@TestProfile(XRealmMembershipRolesTest.AuthStoreProfile.class)
class XRealmMembershipRolesTest extends BaseRepoTest {
    public static class AuthStoreProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quantum.security.identity-store-realm", "${quantum.realmConfig.systemRealm}");
        }
    }
    @Inject CredentialRepo credentials;
    @Inject RealmRepo realms;
    @Inject UserRealmRoleRepo assignments;
    @Inject IdentityRoleResolver roles;
    @Inject SystemDirectory directory;
    @Inject RealmMembershipService memberships;
    @Inject EnvConfigUtils env;
    @Inject SecurityUtils security;
    @Inject MorphiaDataStoreWrapper stores;

    String user;
    String home;
    String target;
    CredentialUserIdPassword credential;

    @BeforeEach
    void fixture() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        user = "xrealm-" + run;
        home = "xr-home-" + run;
        target = "xr-target-" + run;
        try (var ignored = asSystem()) {
            for (String realmName : List.of(home, target)) {
                Realm realm = new Realm();
                realm.setRefName(realmName);
                realm.setDisplayName(realmName);
                realm.setDatabaseName(realmName);
                realm.setEmailDomain(realmName + ".example.test");
                realm.setDomainContext(new DomainContext(new DataDomain("org-" + realmName,
                        "account-" + realmName, "tenant-" + realmName, 0, user), realmName));
                realms.save(env.getSystemRealm(), realm);
            }
            credential = new CredentialUserIdPassword();
            credential.setRefName(user);
            credential.setUserId(user);
            credential.setSubject(user + "-subject");
            credential.setRoles(new String[]{"global-role"});
            credential.setRealmRegEx("*");
            credential.setDomainContext(new DomainContext(
                    new DataDomain("home-org", "home-account", "home-tenant", 0, user), home));
            credential = credentials.save(env.getSystemRealm(), credential);
            assignment(home, UserRealmRole.STATUS_ACTIVE, List.of("home-only"));
        }
    }

    void assignment(String realm, String status, List<String> granted) {
        try (var ignored = asSystem()) {
            UserRealmRole row = new UserRealmRole();
            row.setRefName(user + "-" + realm);
            row.setUserId(user);
            row.setRealmRefName(realm);
            row.setStatus(status);
            row.setRoles(granted);
            assignments.save(env.getSystemRealm(), row);
        }
    }

    @AfterEach
    void cleanup() {
        var ds = stores.getDataStore(env.getSystemRealm());
        ds.find(UserRealmRole.class).filter(Filters.eq("userId", user)).delete(new DeleteOptions().multi(true));
        ds.find(CredentialUserIdPassword.class).filter(Filters.eq("userId", user)).delete(new DeleteOptions().multi(true));
        ds.find(Realm.class).filter(Filters.in("refName", List.of(home, target))).delete(new DeleteOptions().multi(true));
    }

    SecurityFilter filter(boolean delegated) {
        SecurityFilter filter = new SecurityFilter();
        filter.trustTokenClaims = delegated;
        filter.credentialRepo = credentials;
        filter.identityRoleResolver = roles;
        filter.systemDirectory = directory;
        filter.realmMembershipService = memberships;
        filter.envConfigUtils = env;
        filter.securityUtils = security;
        filter.securityIdentity = io.quarkus.security.runtime.QuarkusSecurityIdentity.builder()
                .setPrincipal(() -> user).addRole("untrusted-role").build();
        if (delegated) {
            filter.jwt = (JsonWebToken) Proxy.newProxyInstance(JsonWebToken.class.getClassLoader(),
                    new Class<?>[]{JsonWebToken.class}, (proxy, method, args) -> {
                        if ("getClaim".equals(method.getName())) {
                            return "sub".equals(args[0]) ? credential.getSubject() : null;
                        }
                        if (method.getReturnType() == Set.class) return Set.of();
                        return null;
                    });
            ProviderClaims claims = ProviderClaims.builder(credential.getSubject())
                    .username(user).issuer("https://issuer.example.test")
                    .tokenRoles(Set.of("home-only", "untrusted-role"))
                    .putAttribute("realm", home).putAttribute("realmRegEx", "*")
                    .putAttribute("tenantId", "home-tenant").putAttribute("orgRefName", "home-org")
                    .putAttribute("accountNum", "home-account").build();
            filter.authProviderFactory = new FixtureFactory(new FixtureProvider(claims));
        }
        return filter;
    }

    @jakarta.enterprise.inject.Vetoed
    static class FixtureFactory extends AuthProviderFactory {
        private final AuthProvider provider;
        FixtureFactory(AuthProvider provider) { this.provider = provider; }
        @Override public AuthProvider getAuthProvider() { return provider; }
    }

    @jakarta.enterprise.inject.Vetoed
    static class FixtureProvider implements ClaimsAuthProvider {
        private final ProviderClaims claims;
        FixtureProvider(ProviderClaims claims) { this.claims = claims; }
        @Override public ProviderClaims validateTokenToClaims(String token) {
            assertEquals("fixture", token);
            return claims;
        }
        @Override public SecurityIdentity validateAccessToken(String token) { throw new UnsupportedOperationException(); }
        @Override public String getName() { return "fixture"; }
        @Override public LoginResponse login(String user, String password) { throw new UnsupportedOperationException(); }
        @Override public LoginResponse refreshTokens(String token) { throw new UnsupportedOperationException(); }
    }

    PrincipalContext base(SecurityFilter filter, boolean delegated) throws Exception {
        // Exercise the real credential / trusted-provider builders before the shared override.
        // The deferred switch observed in the incident arrives here with a home-realm context.
        if (!delegated) {
            return filter.resolver().resolve(PrincipalContextRequest.signedTokenClaims(credential.getSubject(),
                    new PrincipalContextRequest.SignedClaims(home, null, filter.securityIdentity,
                            false, null, null, null, false)).build()).context();
        }
        Method build = SecurityFilter.class.getDeclaredMethod("buildBaseContextWithCredentials", String.class, String.class);
        build.setAccessible(true);
        Object result = build.invoke(filter, delegated ? "Bearer fixture" : null, null);
        Field context = result.getClass().getDeclaredField("context");
        context.setAccessible(true);
        return (PrincipalContext) context.get(result);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void activeMemberTakesTargetRoles(boolean delegated) throws Exception {
        assignment(target, UserRealmRole.STATUS_ACTIVE, List.of("admin", "user", "target-user", "target-admin"));
        assertSwitch(delegated, true);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void legacyNullStatusCountsAsActive(boolean delegated) throws Exception {
        assignment(target, null, List.of("admin", "user", "target-user", "target-admin"));
        assertSwitch(delegated, true);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void nonMemberKeepsRoles(boolean delegated) throws Exception {
        assertSwitch(delegated, false);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void suspendedMemberKeepsRoles(boolean delegated) throws Exception {
        assignment(target, UserRealmRole.STATUS_SUSPENDED, List.of("must-not-grant"));
        assertSwitch(delegated, false);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void invitedMemberKeepsRoles(boolean delegated) throws Exception {
        assignment(target, UserRealmRole.STATUS_INVITED, List.of("must-not-grant"));
        assertSwitch(delegated, false);
    }

    void assertSwitch(boolean delegated, boolean member) throws Exception {
        SecurityFilter filter = filter(delegated);
        PrincipalContext before = base(filter, delegated);
        PrincipalContext after = filter.applyRealmOverride(before, target);
        assertEquals(target, after.getDefaultRealm());
        assertEquals("tenant-" + target, after.getDataDomain().getTenantId());
        assertEquals("org-" + target, after.getDataDomain().getOrgRefName());
        assertEquals("account-" + target, after.getDataDomain().getAccountNum());
        assertEquals(user, after.getDataDomain().getOwnerId());
        assertEquals(before.getDataDomain(), after.getOriginalDataDomain());
        assertTrue(after.isRealmOverrideActive());
        if (member) {
            Set<String> expected = delegated ? Set.of("admin", "user", "target-user", "target-admin")
                    : Set.of("global-role", "admin", "user", "target-user", "target-admin");
            assertEquals(expected, Set.of(after.getRoles()));
        } else {
            assertArrayEquals(before.getRoles(), after.getRoles());
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void sameRealmImpersonationAndServiceKeepRoles(boolean delegated) throws Exception {
        assignment(target, UserRealmRole.STATUS_ACTIVE, List.of("must-not-grant"));
        SecurityFilter filter = filter(delegated);
        PrincipalContext before = base(filter, delegated);
        assertSame(before, filter.applyRealmOverride(before, home));
        PrincipalContext impersonated = new PrincipalContext.Builder().withDefaultRealm(home)
                .withUserId(user).withDataDomain(before.getDataDomain()).withRoles(before.getRoles())
                .withImpersonatedByUserId("operator").build();
        assertSame(impersonated, filter.applyRealmOverride(impersonated, target));
        PrincipalContext service = new PrincipalContext.Builder().withDefaultRealm(home)
                .withUserId(user).withDataDomain(before.getDataDomain()).withRoles(before.getRoles())
                .withScope(PrincipalContext.SCOPE_SERVICE).build();
        assertArrayEquals(before.getRoles(), filter.applyRealmOverride(service, target).getRoles());
    }
}
