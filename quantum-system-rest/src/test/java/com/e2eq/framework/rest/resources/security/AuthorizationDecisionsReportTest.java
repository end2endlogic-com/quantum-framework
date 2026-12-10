package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.model.auth.AuthProvider;
import com.e2eq.framework.model.auth.AuthProviderFactory;
import com.e2eq.framework.security.runtime.RuleContext;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AuthorizationDecisionsReportTest {

    /** A RuleContext answering a fixed setting and effective place. */
    static final class Fixed extends RuleContext {
        private final AuthorizationDecisions configured;
        private final AuthorizationDecisions effective;

        Fixed(AuthorizationDecisions configured, AuthorizationDecisions effective) {
            this.configured = configured;
            this.effective = effective;
        }

        @Override
        public AuthorizationDecisions authorizationDecisions() {
            return configured;
        }

        @Override
        public AuthorizationDecisions effectiveAuthorizationDecisions() {
            return effective;
        }
    }

    private static PermissionResource.AuthorizationDecisionsReport report(RuleContext rules, AuthProvider provider) {
        PermissionResource resource = new PermissionResource();
        resource.ruleContext = rules;
        resource.authProviderFactory = new AuthProviderFactory() {
            @Override
            public AuthProvider getAuthProvider() {
                return provider;
            }
        };
        Response answer = resource.authorizationDecisions();
        assertEquals(200, answer.getStatus());
        return (PermissionResource.AuthorizationDecisionsReport) answer.getEntity();
    }

    @Test
    void aLocalApplicationSaysSoAndNamesItsSetting() {
        PermissionResource.AuthorizationDecisionsReport report = report(
                new Fixed(RuleContext.AuthorizationDecisions.LOCAL, RuleContext.AuthorizationDecisions.LOCAL), null);

        assertEquals("local", report.decisions);
        assertEquals("local", report.configured);
        assertNull(report.signInProvider);
    }

    @Test
    void theAnswerIsWhereAccessIsDecidedNotOnlyTheSetting() {
        PermissionResource.AuthorizationDecisionsReport report = report(
                new Fixed(RuleContext.AuthorizationDecisions.DELEGATED, RuleContext.AuthorizationDecisions.LOCAL), null);

        assertEquals("local", report.decisions);
        assertEquals("delegated", report.configured);
    }
}
