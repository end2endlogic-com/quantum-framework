package com.e2eq.framework.rest.filters;

import com.e2eq.framework.rest.models.RestError;
import com.e2eq.framework.system.realm.RealmApplicationGuard;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RealmApplicationGuardFilterTest {

    @SuppressWarnings("unchecked")
    private static RealmApplicationGuardFilter filter(boolean refuses) {
        RealmApplicationGuard guard = mock(RealmApplicationGuard.class);
        when(guard.refuses()).thenReturn(refuses);
        when(guard.verdict()).thenReturn(new RealmApplicationGuard.Verdict(
                refuses ? RealmApplicationGuard.State.MISMATCH : RealmApplicationGuard.State.OWNED,
                "helixor-code-D1", "doc-audit", refuses ? "helixor-code" : null, null));
        Instance<RealmApplicationGuard> guards = mock(Instance.class);
        when(guards.isResolvable()).thenReturn(true);
        when(guards.get()).thenReturn(guard);
        RealmApplicationGuardFilter f = new RealmApplicationGuardFilter();
        f.guards = guards;
        return f;
    }

    private static ContainerRequestContext request(String method) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getMethod()).thenReturn(method);
        return request;
    }

    @Test
    void everyRequestIsRefusedWithTheMismatchWhileTheRealmIsAnotherApplications() {
        for (String method : new String[] {"GET", "POST", "PUT", "DELETE"}) {
            ContainerRequestContext request = request(method);
            filter(true).filter(request);
            ArgumentCaptor<Response> response = ArgumentCaptor.forClass(Response.class);
            verify(request).abortWith(response.capture());
            assertEquals(503, response.getValue().getStatus());
            RestError error = (RestError) response.getValue().getEntity();
            assertEquals(RealmApplicationGuard.MISMATCH_CODE, error.getErrorCode());
            assertTrue(error.getStatusMessage().contains("helixor-code, not doc-audit"), error.getStatusMessage());
        }
    }

    @Test
    void aPreflightAndAnOwnedRealmPass() {
        ContainerRequestContext preflight = request("OPTIONS");
        filter(true).filter(preflight);
        verify(preflight, never()).abortWith(any());
        ContainerRequestContext get = request("GET");
        filter(false).filter(get);
        verify(get, never()).abortWith(any());
    }

    /**
     * The refusal is the answer a misconfigured application gives, so it runs before the filters that could answer
     * first: pre-matching like the principal refusals, and ahead of them.
     */
    @Test
    void itRunsBeforeThePrincipalRefusals() {
        assertTrue(RealmApplicationGuardFilter.class.isAnnotationPresent(jakarta.ws.rs.container.PreMatching.class));
        int own = RealmApplicationGuardFilter.class.getAnnotation(jakarta.annotation.Priority.class).value();
        for (Class<?> later : new Class<?>[] {RemotePrincipalRefusalFilter.class, IdentityOnlyAccessRefusalFilter.class}) {
            assertTrue(later.isAnnotationPresent(jakarta.ws.rs.container.PreMatching.class));
            assertTrue(own < later.getAnnotation(jakarta.annotation.Priority.class).value(), later.getSimpleName());
        }
    }
}
