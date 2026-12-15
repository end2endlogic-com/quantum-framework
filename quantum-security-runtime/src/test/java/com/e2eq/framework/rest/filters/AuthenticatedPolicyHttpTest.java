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
class AuthenticatedPolicyHttpTest {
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

    @Test
    void authenticatedWithoutMatchingRuleIsAllowed() throws Exception {
        seed("different-action", RuleEffect.DENY, null);
        assertStatus("authenticated", true, 200);
        assertEquals(RuleEffect.ALLOW, decision.get().getFinalEffect());
        assertEquals("ALLOW", decision.get().getDecision());
        assertEquals("DEFAULT", decision.get().getDecisionScope());
        verify(rules).checkRules(any(), any(), eq(RuleEffect.ALLOW));
    }

    @Test
    void authenticatedMatchingDenyIsForbidden() throws Exception {
        seed("view", RuleEffect.DENY, null);
        assertStatus("authenticated", true, 403);
        assertEquals("DENY", decision.get().getDecision());
        assertEquals("EXACT", decision.get().getDecisionScope());
    }

    @Test
    void authenticatedMatchingAllowIsAllowed() throws Exception {
        seed("view", RuleEffect.ALLOW, null);
        assertStatus("authenticated", true, 200);
        assertEquals("ALLOW", decision.get().getDecision());
        assertEquals("EXACT", decision.get().getDecisionScope());
        assertEquals("test-policy", decision.get().getWinningRuleName());
    }

    @Test
    void authenticatedFilteredAllowRetainsScopedDecision() throws Exception {
        seed("view", RuleEffect.ALLOW, "dataDomain.tenantId:${pTenantId}");
        assertStatus("authenticated", true, 200);
        assertEquals(RuleEffect.ALLOW, decision.get().getFinalEffect());
        assertEquals("ALLOW", decision.get().getDecision());
        assertEquals("SCOPED", decision.get().getDecisionScope());
        assertTrue(decision.get().isScopedConstraintsPresent());
        assertFalse(decision.get().getScopedConstraints().isEmpty());
    }

    @Test
    void unannotatedWithoutRuleStaysForbidden() throws Exception {
        assertStatus("unannotated", true, 403);
        assertEquals("DEFAULT", decision.get().getDecisionScope());
        verify(rules).checkRules(any(), any(), eq(RuleEffect.DENY));
    }

    @Test
    void permitAllDoesNotEvaluateMatchingDeny() throws Exception {
        seed("*", RuleEffect.DENY, null);
        assertStatus("public", true, 200);
        verify(rules, never()).checkRules(any(), any(), any(RuleEffect.class));
    }

    @Test
    void unannotatedWithoutIdentityIsUnauthorizedBeforePolicy() throws Exception {
        assertStatus("unannotated", false, 401);
        verify(rules, never()).checkRules(any(), any(), any(RuleEffect.class));
    }

    @Test
    void permitAllWithoutIdentityRemainsPublic() throws Exception {
        seed("*", RuleEffect.DENY, null);
        assertStatus("public", false, 200);
        verify(rules, never()).checkRules(any(), any(), any(RuleEffect.class));
    }

    @Test
    void anonymousPermitAllWithRealmAndTenantSkipsAdmissionAndPolicy() throws Exception {
        seed("*", RuleEffect.DENY, null);
        var request = HttpRequest.newBuilder(base.resolve("authenticated-policy/public"))
                .header("X-Realm", "unregistered-realm")
                .header("X-Tenant-Id", "unadmitted-tenant").GET().build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        verify(rules, never()).checkRules(any(), any(), any(RuleEffect.class));
        verifyNoInteractions(credentials, memberships, directory);
        verify(migrations, never()).checkInitialized("unregistered-realm");
        verify(migrations).checkInitialized("test-security-lifecycle");
    }

    @Test
    void authenticatedWithoutIdentityIsUnauthorized() throws Exception {
        assertStatus("authenticated", false, 401);
    }

    @Test
    void classAuthenticatedUsesAllowDefaultAndEnforcesDeny() throws Exception {
        assertStatus("class", true, 200);
        seed("view", RuleEffect.DENY, null);
        assertStatus("class", true, 403);
    }

    @Test
    void bypassDataScopingPreservesBothExistingBypasses() throws Exception {
        seed("*", RuleEffect.DENY, null);
        assertStatus("bypass", true, 200);
        assertStatus("authenticated-bypass", true, 200);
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

    @Path("/authenticated-policy")
    @FunctionalMapping(area = "TEST", domain = "AUTHENTICATED_POLICY")
    public static class Resource {
        @GET @Path("authenticated") @Authenticated @FunctionalAction("view")
        public String authenticated() { return "ok"; }

        @GET @Path("unannotated") @FunctionalAction("view")
        public String unannotated() { return "ok"; }

        @GET @Path("public") @PermitAll @FunctionalAction("view")
        public String publicEndpoint() { return "ok"; }

        @GET @Path("bypass") @FunctionalAction(value = "view", bypassDataScoping = true)
        public String bypass() { return "ok"; }

        @GET @Path("authenticated-bypass") @Authenticated
        @FunctionalAction(value = "view", bypassDataScoping = true)
        public String authenticatedBypass() { return "ok"; }
    }

    @Path("/authenticated-policy/class")
    @Authenticated
    @FunctionalMapping(area = "TEST", domain = "AUTHENTICATED_POLICY")
    public static class ClassResource {
        @GET @FunctionalAction("view")
        public String read() { return "ok"; }
    }
}
