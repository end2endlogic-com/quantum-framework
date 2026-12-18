package com.e2eq.framework.rest.filters;

import com.e2eq.framework.rest.models.RestError;
import com.e2eq.framework.system.realm.RealmApplicationGuard;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;

/**
 * Refuses every API request while this application is configured with another application's realm
 * ({@link RealmApplicationGuard#refuses()}): 503 with {@link RealmApplicationGuard#MISMATCH_CODE}, naming the realm
 * and both applications, so the caller sees a configuration error and not an authorization one.
 *
 * <p>Runs before authentication: nothing about the caller changes the answer. A CORS preflight passes so that a
 * browser is shown the refusal itself.</p>
 */
@Provider
@PreMatching
@Priority(Priorities.AUTHENTICATION - 100)
public class RealmApplicationGuardFilter implements ContainerRequestFilter {

    @Inject
    Instance<RealmApplicationGuard> guards;

    @Override
    public void filter(ContainerRequestContext request) {
        if (guards == null || !guards.isResolvable() || HttpMethod.OPTIONS.equals(request.getMethod())) {
            return;
        }
        RealmApplicationGuard guard = guards.get();
        if (!guard.refuses()) {
            return;
        }
        RealmApplicationGuard.Verdict verdict = guard.verdict();
        request.abortWith(Response.status(Response.Status.SERVICE_UNAVAILABLE)
                .type(MediaType.APPLICATION_JSON)
                .entity(RestError.builder()
                        .status(Response.Status.SERVICE_UNAVAILABLE.getStatusCode())
                        .errorCode(RealmApplicationGuard.MISMATCH_CODE)
                        .statusMessage(verdict.message())
                        .build())
                .build());
    }
}
