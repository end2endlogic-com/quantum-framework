package com.e2eq.framework.rest.services;

import com.e2eq.framework.model.auth.AuthProvider;
import io.quarkus.security.identity.SecurityIdentity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The issued sign-in link boundary is opt-in per provider and never runs without a subject. */
class AuthLoginServiceIssuedLinkTest {

    @Test
    void aProviderThatDoesNotOptInRefusesIssuedLinks() {
        AuthProvider provider = new AuthProvider() {
            @Override public SecurityIdentity validateAccessToken(String token) { return null; }
            @Override public String getName() { return "test"; }
            @Override public LoginResponse login(String userId, String password) { return null; }
            @Override public LoginResponse refreshTokens(String refreshToken) { return null; }
        };
        assertThrows(UnsupportedOperationException.class,
                () -> provider.loginWithIssuedSignInLink("subject", "app", null));
    }

    @Test
    void aBlankSubjectIsRefusedBeforeAnyProviderIsAsked() {
        AuthLoginService service = new AuthLoginService();
        for (String subject : new String[]{null, "", "  "}) {
            SecurityException refused = assertThrows(SecurityException.class,
                    () -> service.loginWithIssuedSignInLink(subject, "app", "custom", null));
            assertEquals("LINK_SUBJECT_REQUIRED", refused.getMessage());
        }
    }
}
