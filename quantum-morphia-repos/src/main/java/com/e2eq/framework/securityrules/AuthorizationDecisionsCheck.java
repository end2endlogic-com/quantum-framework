package com.e2eq.framework.security.runtime;

import io.quarkus.logging.Log;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Reads {@code quantum.authorization.decisions} when the application starts, so a misspelled
 * value stops startup instead of surfacing on the first permission check. Kept apart from
 * {@link RuleContext} so checking the setting does not hydrate policies early.
 */
@Startup
@ApplicationScoped
public class AuthorizationDecisionsCheck {

    @ConfigProperty(name = "quantum.authorization.decisions", defaultValue = "delegated")
    String authorizationDecisions;

    @PostConstruct
    void check() {
        RuleContext.AuthorizationDecisions decisions = RuleContext.AuthorizationDecisions.parse(authorizationDecisions);
        Log.infof("Access decisions are %s (quantum.authorization.decisions)",
                decisions.name().toLowerCase(java.util.Locale.ROOT));
    }
}
