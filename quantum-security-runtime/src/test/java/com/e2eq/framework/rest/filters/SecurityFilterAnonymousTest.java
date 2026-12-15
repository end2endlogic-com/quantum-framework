package com.e2eq.framework.rest.filters;

import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.security.runtime.RuleContext;
import io.quarkus.security.UnauthorizedException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.PermitAll;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Exercise the actual filter without a server or database. */
class SecurityFilterAnonymousTest {
    public static class Routes {
        public void protectedRoute() {}
        @PermitAll public void publicRoute() {}
    }

    static class Filter extends SecurityFilter {
        boolean resolved;
        boolean useRealPrincipalResolution;
        @Override public ResourceContext determineResourceContext(ContainerRequestContext request) {
            resolved = true;
            return new ResourceContext.Builder().withArea("test").withFunctionalDomain("record")
                    .withAction("view").build();
        }
        @Override protected PrincipalContext determinePrincipalContext(ContainerRequestContext request) {
            if (useRealPrincipalResolution) return super.determinePrincipalContext(request);
            return new PrincipalContext.Builder().withUserId("caller").withDefaultRealm("test")
                    .withRoles(new String[]{"user"}).withScope("AUTHENTICATED")
                    .withDataDomain(new com.e2eq.framework.model.persistent.base.DataDomain(
                            "org", "account", "tenant", 0, "caller")).build();
        }
    }

    @AfterEach void clear() { SecurityContext.clear(); RuleContext.clearRequestCache(); }

    private Filter filter(String method, boolean anonymous) throws Exception {
        Filter filter = new Filter();
        filter.resourceInfo = mock(ResourceInfo.class);
        when(filter.resourceInfo.getResourceClass()).thenReturn((Class) Routes.class);
        when(filter.resourceInfo.getResourceMethod()).thenReturn(Routes.class.getMethod(method));
        filter.securityIdentity = mock(SecurityIdentity.class);
        when(filter.securityIdentity.isAnonymous()).thenReturn(anonymous);
        filter.ruleContext = mock(RuleContext.class);
        filter.enforcePreAuth = true;
        return filter;
    }

    private ContainerRequestContext request() {
        var request = mock(ContainerRequestContext.class);
        var uri = mock(UriInfo.class);
        when(request.getUriInfo()).thenReturn(uri);
        when(uri.getPath()).thenReturn("test/record");
        return request;
    }

    @Test void anonymousIsRejectedBeforeContextResolutionOrPolicy() throws Exception {
        Filter filter = filter("protectedRoute", true);
        assertThrows(UnauthorizedException.class, () -> filter.filter(request()));
        assertFalse(filter.resolved);
        verifyNoInteractions(filter.ruleContext);
    }

    @Test void permitAllRemainsAnonymousAndSkipsPolicy() throws Exception {
        Filter filter = filter("publicRoute", true);
        filter.filter(request());
        assertTrue(filter.resolved);
        verifyNoInteractions(filter.ruleContext);
    }

    @Test void anonymousPermitAllWithRealmDoesNotRunAuthenticatedAdmission() throws Exception {
        Filter filter = filter("publicRoute", true);
        filter.useRealPrincipalResolution = true;
        filter.systemDirectory = mock(com.e2eq.framework.api.system.SystemDirectory.class);
        filter.envConfigUtils = mock(com.e2eq.framework.util.EnvConfigUtils.class);
        filter.securityUtils = mock(com.e2eq.framework.util.SecurityUtils.class);
        when(filter.envConfigUtils.getAnonymousUserId()).thenReturn("anonymous");
        when(filter.envConfigUtils.getSystemRealm()).thenReturn("system");
        when(filter.securityUtils.getSystemDataDomain()).thenReturn(
                new com.e2eq.framework.model.persistent.base.DataDomain("org", "account", "system", 0, "system"));
        var request = request();
        when(request.getHeaderString("X-Realm")).thenReturn("realm-a");
        when(request.getHeaderString("X-Tenant-Id")).thenReturn("unadmitted-tenant");
        filter.filter(request);
        verifyNoInteractions(filter.systemDirectory);
        assertEquals("anonymous", SecurityContext.getPrincipalContext().orElseThrow().getUserId());
        assertEquals("realm-a", SecurityContext.getPrincipalContext().orElseThrow().getDefaultRealm());
        verifyNoInteractions(filter.ruleContext);
        verify(request, never()).abortWith(any());
    }

    @Test void authenticatedDenialStillUsesDenyDefaultAndReturnsForbidden() throws Exception {
        Filter filter = filter("protectedRoute", false);
        var denied = mock(SecurityCheckResponse.class);
        when(denied.getFinalEffect()).thenReturn(RuleEffect.DENY);
        when(filter.ruleContext.checkRules(any(), any(), eq(RuleEffect.DENY))).thenReturn(denied);
        var request = request();
        filter.filter(request);
        verify(filter.ruleContext).checkRules(any(), any(), eq(RuleEffect.DENY));
        verify(request).abortWith(argThat(response -> response.getStatus() == 403));
    }
}
