package com.e2eq.framework.security.runtime;

import com.e2eq.framework.model.auth.AuthProvider;
import com.e2eq.framework.model.auth.AuthProviderFactory;
import com.e2eq.framework.model.auth.AuthorizationProvider;
import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.securityrules.EvalMode;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.SecurityCheckResponse;
import io.quarkus.security.identity.SecurityIdentity;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuleContextAuthorizationProviderTest {

    @Test
    void configuredAuthorizationProviderOwnsTheDecision() {
        AtomicInteger calls = new AtomicInteger();
        SecurityCheckResponse expected = new SecurityCheckResponse();
        expected.setFinalEffect(RuleEffect.ALLOW);
        expected.setDecision("ALLOW");

        AuthorizationProvider provider = new StubAuthorizationProvider(calls, expected);
        RuleContext ruleContext = new RuleContext();
        ruleContext.authProviderFactory = new StubAuthProviderFactory(provider);

        DataDomain domain = new DataDomain("acme", "acme", "acme", 0, "alice@example.com");
        PrincipalContext principal = new PrincipalContext.Builder()
                .withDefaultRealm("acme")
                .withApplicationId("scheduler")
                .withDataDomain(domain)
                .withUserId("alice@example.com")
                .withRoles(new String[]{"user"})
                .withScope("AUTHENTICATED")
                .build();
        ResourceContext resource = new ResourceContext.Builder()
                .withRealm("acme")
                .withApplicationId("scheduler")
                .withArea("scheduler")
                .withFunctionalDomain("shift")
                .withAction("create")
                .withDataDomain(domain)
                .build();

        SecurityCheckResponse actual = ruleContext.checkRules(principal, resource);

        assertSame(expected, actual);
        assertEquals(1, calls.get());
    }

    @Test
    void delegatedIsTheDefault() {
        assertEquals(RuleContext.AuthorizationDecisions.DELEGATED, new RuleContext().authorizationDecisions());
    }

    @Test
    void localDecisionsNeverAskTheProvider() {
        AtomicInteger calls = new AtomicInteger();
        SecurityCheckResponse providerAnswer = new SecurityCheckResponse();
        providerAnswer.setFinalEffect(RuleEffect.ALLOW);
        providerAnswer.setDecision("ALLOW");

        RuleContext ruleContext = new RuleContext();
        ruleContext.authProviderFactory = new StubAuthProviderFactory(new StubAuthorizationProvider(calls, providerAnswer));
        ruleContext.authorizationDecisions = "local";

        SecurityCheckResponse actual = ruleContext.checkRules(principal(), resource());

        assertEquals(0, calls.get(), "a local application must not ask the provider");
        assertNotSame(providerAnswer, actual);
        // No local policy allows this, so the local answer is the default DENY.
        assertEquals(RuleEffect.DENY, actual.getFinalEffect());
    }

    @Test
    void anUnknownDecisionPlaceIsRefusedNotGuessed() {
        AtomicInteger calls = new AtomicInteger();
        RuleContext ruleContext = new RuleContext();
        ruleContext.authProviderFactory = new StubAuthProviderFactory(new StubAuthorizationProvider(calls, new SecurityCheckResponse()));
        ruleContext.authorizationDecisions = "lcoal";

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> ruleContext.checkRules(principal(), resource()));

        assertTrue(refused.getMessage().contains("'lcoal'"), refused.getMessage());
        assertEquals(0, calls.get());
    }

    @Test
    void theEffectivePlaceFollowsTheSettingWhenTheProviderCanDecide() {
        RuleContext ruleContext = new RuleContext();
        ruleContext.authProviderFactory = new StubAuthProviderFactory(
                new StubAuthorizationProvider(new AtomicInteger(), new SecurityCheckResponse()));

        assertEquals(RuleContext.AuthorizationDecisions.DELEGATED, ruleContext.effectiveAuthorizationDecisions());
        ruleContext.authorizationDecisions = "local";
        assertEquals(RuleContext.AuthorizationDecisions.LOCAL, ruleContext.effectiveAuthorizationDecisions());
    }

    @Test
    void aProviderThatCannotDecideMakesDecisionsLocalWhateverTheSetting() {
        RuleContext ruleContext = new RuleContext();
        ruleContext.authProviderFactory = new StubAuthProviderFactory(null);

        assertEquals(RuleContext.AuthorizationDecisions.DELEGATED, ruleContext.authorizationDecisions());
        assertEquals(RuleContext.AuthorizationDecisions.LOCAL, ruleContext.effectiveAuthorizationDecisions());
    }

    private static PrincipalContext principal() {
        return new PrincipalContext.Builder()
                .withDefaultRealm("acme")
                .withApplicationId("scheduler")
                .withDataDomain(new DataDomain("acme", "acme", "acme", 0, "alice@example.com"))
                .withUserId("alice@example.com")
                .withRoles(new String[]{"user"})
                .withScope("AUTHENTICATED")
                .build();
    }

    private static ResourceContext resource() {
        return new ResourceContext.Builder()
                .withRealm("acme")
                .withApplicationId("scheduler")
                .withArea("scheduler")
                .withFunctionalDomain("shift")
                .withAction("create")
                .withDataDomain(new DataDomain("acme", "acme", "acme", 0, "alice@example.com"))
                .build();
    }

    private static final class StubAuthProviderFactory extends AuthProviderFactory {
        private final AuthProvider provider;

        private StubAuthProviderFactory(AuthProvider provider) {
            this.provider = provider;
        }

        @Override
        public AuthProvider getAuthProvider() {
            return provider;
        }
    }

    private static final class StubAuthorizationProvider implements AuthorizationProvider {
        private final AtomicInteger calls;
        private final SecurityCheckResponse response;

        private StubAuthorizationProvider(AtomicInteger calls, SecurityCheckResponse response) {
            this.calls = calls;
            this.response = response;
        }

        @Override
        public SecurityCheckResponse checkRules(
                PrincipalContext principalContext,
                ResourceContext resourceContext,
                String modelClass,
                Object resourceInstance,
                RuleEffect defaultFinalEffect,
                EvalMode evalMode) {
            calls.incrementAndGet();
            return response;
        }

        @Override
        public SecurityIdentity validateAccessToken(String token) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getName() {
            return "stub-authorization";
        }

        @Override
        public LoginResponse login(String userId, String password) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LoginResponse refreshTokens(String refreshToken) {
            throw new UnsupportedOperationException();
        }
    }
}
