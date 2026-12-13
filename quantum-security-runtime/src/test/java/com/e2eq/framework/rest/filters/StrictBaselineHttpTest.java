package com.e2eq.framework.rest.filters;

import com.e2eq.framework.api.system.SystemDirectory;
import com.e2eq.framework.annotations.FunctionalAction;
import com.e2eq.framework.annotations.FunctionalMapping;
import com.e2eq.framework.model.auth.AuthProviderFactory;
import com.e2eq.framework.model.auth.ClaimsAuthProvider;
import com.e2eq.framework.model.auth.ProviderClaims;
import com.e2eq.framework.model.persistent.base.EntityReference;
import com.e2eq.framework.model.persistent.morphia.CredentialRepo;
import com.e2eq.framework.model.security.DomainContext;
import com.e2eq.framework.model.security.Realm;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.security.UserRealmRole;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.security.runtime.RuleContext;
import com.e2eq.framework.system.membership.RealmMembershipService;
import io.quarkus.security.Authenticated;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.jwt.auth.principal.JWTParser;
import io.smallrye.jwt.build.Jwt;
import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real HTTP/JWT/filter and in-memory RuleContext; only authority and persistence seams are mocked. */
@QuarkusTest
class StrictBaselineHttpTest {
    @InjectMock CredentialRepo credentials;
    @InjectMock AuthProviderFactory providers;
    @InjectMock SystemDirectory directory;
    @InjectMock RealmMembershipService memberships;
    @InjectMock RuleContext rules;
    @InjectMock com.e2eq.framework.model.persistent.migration.base.MigrationService migrations;
    @Inject JWTParser parser;
    @TestHTTPResource URI base;
    private Realm realm;
    private RuleContext engine;
    private final AtomicReference<SecurityCheckResponse> decision = new AtomicReference<>();

    @BeforeEach
    void prepare() throws Exception {
        engine = new RuleContext();
        engine.clear();
        decision.set(null);
        when(rules.checkRules(any(PrincipalContext.class), any(ResourceContext.class), any(RuleEffect.class)))
                .thenAnswer(call -> {
                    SecurityCheckResponse result = engine.checkRules(call.getArgument(0), call.getArgument(1),
                            (RuleEffect) call.getArgument(2));
                    decision.set(result);
                    return result;
                });
        when(credentials.findBySubject(anyString(), anyString(), anyBoolean()))
                .thenThrow(new AssertionError("Delegated mode must not read local credentials"));
        when(directory.findCredentialBySubject(anyString()))
                .thenThrow(new IllegalStateException("Remote directory does not expose credentials"));
        realm = new Realm();
        realm.setRefName("tenant-a");
        realm.setApplicationRef(EntityReference.builder().entityRefName("app-a").entityDisplayName("app-a").build());
        realm.setDomainContext(DomainContext.builder().defaultRealm("tenant-a").tenantId("t-a")
                .orgRefName("org-a").accountId("account-a").build());
        when(directory.findRealmByRefName("tenant-a")).thenReturn(Optional.of(realm));
        when(memberships.assignmentForUser(anyString(), eq("tenant-a"))).thenAnswer(call -> {
            assertFalse(io.vertx.core.Context.isOnEventLoopThread(), "Role authority lookup must run on a worker");
            var assignment = new UserRealmRole();
            assignment.setRoles(List.of("editor"));
            assignment.setAuthorizedApplications(List.of());
            return Optional.of(assignment);
        });
        var provider = mock(ClaimsAuthProvider.class);
        when(provider.validateTokenToClaims(anyString())).thenAnswer(call -> {
            var token = parser.parse(call.getArgument(0));
            return ProviderClaims.builder(token.getSubject()).issuer(token.getIssuer()).username(token.getClaim("userId"))
                    .tokenRoles(token.getGroups()).putAttribute("userId", token.getClaim("userId"))
                    .putAttribute("realm", token.getClaim("realm")).putAttribute("azp", token.getClaim("azp"))
                    .putAttribute("tenantId", "t-a").putAttribute("orgRefName", "org-a")
                    .putAttribute("accountNum", "account-a").build();
        });
        when(providers.getAuthProvider()).thenReturn(provider);
    }

    private void baseline(RuleEffect effect) throws Exception {
        var policy = new com.e2eq.framework.model.security.Policy();
        policy.setRefName("http-baseline"); policy.setApplicationId("app-a"); policy.setRealmRefName("*");
        policy.setKind(com.e2eq.framework.model.security.PolicyKind.BASELINE);
        var b = new com.e2eq.framework.model.security.PolicyBaseline(); b.setEffect(effect);
        b.setScope("dataDomain.tenantId:${pTenantId}"); policy.setBaseline(b);
        var repo = new com.e2eq.framework.model.persistent.morphia.PolicyRepo() {
            @Override public List<com.e2eq.framework.model.security.Policy> getAllListIgnoreRules(String realm) {
                return effect == null ? List.of() : List.of(policy);
            }
            @Override public List<com.e2eq.framework.model.security.Policy> getPoliciesForIdentities(String realm, java.util.Collection<String> ids) {
                return List.of();
            }
        };
        var reporter = new com.e2eq.framework.security.runtime.PolicyBaselineReporter();
        set(reporter, "enforcement", com.e2eq.framework.security.runtime.PolicyBaselineReporter.Enforcement.STRICT);
        set(engine, "baselineReporter", reporter); set(engine, "policyRepo", repo);
        set(engine, "baselineApplicationId", Optional.of("app-a"));
        engine.invalidateAllCaches();
    }
    private static void set(Object target, String field, Object value) throws Exception {
        var f = target.getClass().getDeclaredField(field); f.setAccessible(true); f.set(target, value);
    }
    @Test void denyBaselineRefusesBothEndpointDefaultsAndPermissionCheckAgrees() throws Exception {
        baseline(RuleEffect.DENY);
        for (String endpoint : List.of("authenticated", "unannotated", "class")) {
            assertStatus(endpoint, true, 403);
            var http = decision.get();
            assertEquals(SecurityCheckResponse.DecidedBy.BASELINE, http.getDecidedBy());
            assertEquals("http-baseline", http.getBaselineRef());
            assertEquals(http.getFinalEffect(), engine.checkRules(http.getPrincipalContext(), http.getResourceContext()).getFinalEffect());
        }
    }
    @Test void allowBaselineAllowsBothEndpointsAndCarriesScope() throws Exception {
        baseline(RuleEffect.ALLOW);
        for (String endpoint : List.of("authenticated", "unannotated")) {
            assertStatus(endpoint, true, 200);
            assertEquals("SCOPED", decision.get().getDecisionScope());
            assertEquals("dataDomain.tenantId:${pTenantId}", decision.get().getFilterConstraints().get(0).getAndFilterString());
        }
    }
    @Test void missingBaselineRefusesWithReason() throws Exception {
        baseline(null); assertStatus("authenticated", true, 403);
        assertEquals("NO_BASELINE", decision.get().getReason());
    }
    @Test void matchingRulesStillDecide() throws Exception {
        baseline(RuleEffect.DENY); seed("view", RuleEffect.ALLOW, null);
        assertStatus("authenticated", true, 200);
        assertEquals(SecurityCheckResponse.DecidedBy.RULE, decision.get().getDecidedBy());
        baseline(RuleEffect.ALLOW); engine.clear(); seed("view", RuleEffect.DENY, null);
        assertStatus("authenticated", true, 403);
    }
    @Test void explicitBypassesRemainUnchanged() throws Exception {
        baseline(RuleEffect.DENY);
        for (String endpoint : List.of("public", "bypass", "authenticated-bypass")) assertStatus(endpoint, true, 200);
        verify(rules, never()).checkRules(any(), any(), any(RuleEffect.class));
    }

    private void seed(String action, RuleEffect effect, String filter) {
        var header = new SecurityURIHeader.Builder().withIdentity("editor")
                // Wildcard-action fixtures also match PermitAll's anonymous resource context.
                .withArea("*".equals(action) ? "*" : "TEST")
                .withFunctionalDomain("*".equals(action) ? "*" : "AUTHENTICATED_POLICY")
                .withAction(action).build();
        var body = new SecurityURIBody.Builder().withRealm("*").withOrgRefName("*")
                .withAccountNumber("*").withTenantId("*").withDataSegment("*")
                .withOwnerId("*").withResourceId("*").build();
        var rule = new Rule.Builder().withName("test-policy").withSecurityURI(new SecurityURI(header, body))
                .withEffect(effect).withAndFilterString(filter).withPriority(10).withFinalRule(true).build();
        engine.addRule(header, rule);
    }

    private void assertStatus(String path, boolean signedIn, int expected) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve("authenticated-policy/" + path));
        if (signedIn) {
            String token = Jwt.issuer("https://lifecycle.invalid").subject("alice").upn("alice")
                    .groups(Set.of("issuer-only")).claim("userId", "alice").claim("realm", "tenant-a")
                    .claim("azp", "source-app").expiresIn(60).sign();
            request.header("Authorization", "Bearer " + token);
        }
        var response = HttpClient.newHttpClient().send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response.body());
    }

}
