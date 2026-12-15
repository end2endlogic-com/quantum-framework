package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.persistent.morphia.MorphiaDataStoreWrapper;
import com.e2eq.framework.model.persistent.morphia.PolicyRepo;
import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.persistent.BaseRepoTest;
import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.system.membership.RealmMembershipService;
import dev.morphia.DeleteOptions;
import dev.morphia.query.filters.Filters;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

/** Real Mongo selection and HTTP permission checks for three roles in one application policy. */
@QuarkusTest
class MultiRolePolicyLookupTest extends BaseRepoTest {
    private static final String APP = "multi-role-lookup-app";
    private static final String AREA = "MULTI_ROLE_LOOKUP";
    private static final String POLICY = "MULTI_ROLE_LOOKUP_POLICY";
    private static final String USER = "multi-role-user@test.example";
    private static final String ADMIN = "multi-role-admin@test.example";
    private static final String SUPERUSER = "multi-role-superuser@test.example";
    private static final List<String> USERS = List.of(USER, ADMIN, SUPERUSER);

    @Inject CredentialRepo credentials;
    @Inject MorphiaDataStoreWrapper stores;
    @Inject RealmMembershipService memberships;
    @Inject PolicyRepo policies;
    private String realm;
    private Field cacheField;
    private Object engine;
    private boolean originalCache;
    private Policy policy;

    @BeforeEach
    void seedOnePolicyForAllRoles() throws Exception {
        realm = testUtils.getTestRealm();
        engine = ClientProxy.unwrap(ruleContext);
        cacheField = RuleContext.class.getDeclaredField("realmCacheEnabled");
        cacheField.setAccessible(true);
        originalCache = cacheField.getBoolean(engine);
        try (var ignored = asSystem()) {
            for (String role : List.of("user", "admin", "superuser")) {
                String user = "multi-role-" + role + "@test.example";
                var credential = new CredentialUserIdPassword();
                credential.setUserId(user);
                credential.setSubject(user);
                credential.setRefName(user);
                credential.setRoles(new String[]{role});
                credential.setDataDomain(testUtils.getTestDataDomain());
                credential.setDomainContext(new DomainContext(testUtils.getTestDataDomain(), realm));
                credentials.save(testUtils.getSystemRealm(), credential);
                memberships.upsertUserRealmRole(UserRealmRole.builder()
                    .refName("multi-role-lookup:" + role).userId(user).realmRefName(realm)
                    .roles(List.of(role)).status(UserRealmRole.STATUS_ACTIVE)
                    .authorizedTenantIds(List.of(testUtils.getTestDataDomain().getTenantId()))
                    .dataDomain(testUtils.getTestDataDomain()).build());
            }
        }
        policy = new Policy();
        policy.setRefName(POLICY);
        policy.setDisplayName("Multi-role lookup fixture");
        policy.setApplicationId(APP);
        policy.setRealmRefName(realm);
        policy.setPrincipalId("*");
        policy.setDataDomain(testUtils.getSystemDataDomain());
        policy.setRules(List.of(rule("user", RuleEffect.DENY), rule("admin", RuleEffect.ALLOW),
            rule("superuser", RuleEffect.ALLOW)));
        // Fixture persistence deliberately exercises the real Morphia codec and subsequent DB query.
        try (SecurityCallScope.Scope ignored = SecurityCallScope.openIgnoringRules()) {
            stores.getDataStore(realm).save(policy);
        }
        ruleContext.reloadFromRepo(realm);
    }

    @AfterEach
    void cleanup() throws Exception {
        if (cacheField != null) cacheField.setBoolean(engine, originalCache);
        if (policy != null) {
            stores.getDataStore(realm).find(Policy.class).filter(Filters.eq("id", policy.getId())).delete();
            ruleContext.reloadFromRepo(realm);
        }
        var system = stores.getDataStore(testUtils.getSystemRealm());
        system.find(CredentialUserIdPassword.class).filter(Filters.in("userId", USERS))
            .delete(new DeleteOptions().multi(true));
        system.find(UserRealmRole.class).filter(Filters.in("userId", USERS))
            .delete(new DeleteOptions().multi(true));
    }

    @Test
    @TestSecurity(user = USER, roles = "user")
    void userGetsItsDenyFromOnePolicyWithBothCacheModes() throws Exception {
        assertLookupAndEndpoint(USER, "user", RuleEffect.DENY);
    }

    @Test
    @TestSecurity(user = ADMIN, roles = "admin")
    void adminGetsItsRuleFromOnePolicyWithBothCacheModes() throws Exception {
        assertLookupAndEndpoint(ADMIN, "admin", RuleEffect.ALLOW);
    }

    @Test
    @TestSecurity(user = SUPERUSER, roles = "superuser")
    void superuserGetsItsRuleFromOnePolicyWithBothCacheModes() throws Exception {
        assertLookupAndEndpoint(SUPERUSER, "superuser", RuleEffect.ALLOW);
    }

    private void assertLookupAndEndpoint(String user, String role, RuleEffect effect) throws Exception {
        for (boolean cached : List.of(false, true)) {
            cacheField.setBoolean(engine, cached);
            ruleContext.reloadFromRepo(realm);
            try (var ignored = asSystem()) {
                assertEquals(List.of(POLICY), policies.getPoliciesForIdentities(realm, List.of(role)).stream()
                    .filter(p -> APP.equals(p.getApplicationId())).map(Policy::getRefName).toList());
                var selected = policies.getEffectiveRulesForIdentities(realm, List.of(), List.of(role), APP, realm, false);
                var all = policies.getEffectiveRules(realm, List.of(), APP, realm, false);
                assertEquals(Set.of(role), selected.keySet(), "only the caller's rule is selected");
                // The full load also carries the realm's other in-scope rules (e.g. the anonymous seed rule).
                assertTrue(all.keySet().containsAll(Set.of("user", "admin", "superuser")), all.keySet().toString());
                assertEquals(all.get(role), selected.get(role));
                assertEquals(List.of("multi-role-" + role), selected.get(role).stream().map(Rule::getName).toList());
                assertEquals(effect, selected.get(role).get(0).getEffect());
            }
            var principal = new PrincipalContext.Builder().withUserId(user).withRoles(new String[]{role})
                .withDefaultRealm(realm).withApplicationId(APP).withDataDomain(testUtils.getTestDataDomain()).withScope("AUTHENTICATED").build();
            var resource = new ResourceContext.Builder().withRealm(realm).withApplicationId(APP)
                .withArea(AREA).withFunctionalDomain("DOCUMENT").withAction("VIEW").build();
            var decision = ruleContext.checkRules(principal, resource, RuleEffect.DENY);
            assertEquals(effect, decision.getFinalEffect(), "cache=" + cached);
            assertTrue(decision.getMatchedRuleResults().stream()
                .anyMatch(result -> ("multi-role-" + role).equals(result.getRule().getName())));

            var response = given().contentType("application/json").body(Map.of(
                "identity", user, "realm", realm, "applicationId", APP,
                "area", AREA, "functionalDomain", "DOCUMENT", "action", "VIEW"))
                .post("/system/permissions/check");
            assertEquals(200, response.statusCode(), response.asString());
            assertEquals(effect.name(), response.jsonPath().getString("finalEffect"), "cache=" + cached);
            assertTrue(response.jsonPath().getList("matchedRuleResults.rule.name", String.class)
                .contains("multi-role-" + role), response.asString());
        }
    }

    private Rule rule(String role, RuleEffect effect) {
        // Ahead of the built-ins (system-default-admin is priority 0 and final), as realm access is (-3..-1).
        return new Rule.Builder().withName("multi-role-" + role).withPriority(-10).withFinalRule(true)
            .withSecurityURI(new SecurityURI(new SecurityURIHeader(role, AREA, "*", "*"), new SecurityURIBody()))
            .withEffect(effect).build();
    }
}
