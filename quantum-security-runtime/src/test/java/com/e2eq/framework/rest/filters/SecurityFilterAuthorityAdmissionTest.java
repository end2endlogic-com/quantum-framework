package com.e2eq.framework.rest.filters;

import com.e2eq.framework.annotations.DelegatedDecisionOperation;
import com.e2eq.framework.annotations.FunctionalMapping;
import com.e2eq.framework.model.persistent.morphia.ReceivingApplication;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.container.ResourceInfo;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Auth requires an application on every policy check, and {@code @Authenticated} endpoints are
 * checked. A service token names no application, and a decision's principal is the application
 * the decision is about. Those checks run as Auth's own application. The contexts the operation
 * reads are not rewritten.
 */
class SecurityFilterAuthorityAdmissionTest {
    private static final String AUTH = "quantum-auth";

    @Test
    void aServiceTokenOnAnIdentityOperationIsCheckedAsAuthItself() throws Exception {
        SecurityFilter filter = authority(IdentityResource.class, "current");
        PrincipalContext principal = principal(null);
        ResourceContext resource = resource(null);

        SecurityFilter.Admission admission = filter.contextsForAdmission(principal, resource);

        assertNull(principal.getApplicationId(), "the operation still sees the unresolved service token");
        assertEquals(AUTH, admission.principal().getApplicationId());
        assertEquals(AUTH, admission.resource().getApplicationId());
        assertEquals("svc-1", admission.principal().getUserId());
    }

    @Test
    void aDecisionPrincipalForAnotherApplicationIsCheckedAsAuthItself() throws Exception {
        SecurityFilter filter = authority(DecisionResource.class, "filter");
        PrincipalContext principal = principal("helixor-code");
        ResourceContext resource = resource("quantum-auth");

        SecurityFilter.Admission admission = filter.contextsForAdmission(principal, resource);

        assertEquals("helixor-code", principal.getApplicationId());
        assertEquals(AUTH, admission.principal().getApplicationId());
        assertEquals(AUTH, admission.resource().getApplicationId());
    }

    @Test
    void anIdentityOperationWhoseApplicationsAlreadyAgreeIsLeftAlone() throws Exception {
        SecurityFilter filter = authority(IdentityResource.class, "current");
        PrincipalContext principal = principal("helixor-code");
        ResourceContext resource = resource("Helixor-Code");

        SecurityFilter.Admission admission = filter.contextsForAdmission(principal, resource);

        assertSame(principal, admission.principal());
        assertSame(resource, admission.resource());
    }

    @Test
    void aMismatchOnAuthsOwnDataOperationIsLeftForTheScopeCheck() throws Exception {
        SecurityFilter filter = authority(CatalogResource.class, "list");
        PrincipalContext principal = principal("helixor-code");
        ResourceContext resource = resource("other-app");

        SecurityFilter.Admission admission = filter.contextsForAdmission(principal, resource);

        assertSame(principal, admission.principal());
        assertSame(resource, admission.resource());
    }

    @Test
    void aReceiverThatIsNotTheIdentityAuthorityDoesNotRetarget() throws Exception {
        SecurityFilter filter = authority(IdentityResource.class, "current");
        filter.identityAuthority = false;
        PrincipalContext principal = principal(null);
        ResourceContext resource = resource(null);

        SecurityFilter.Admission admission = filter.contextsForAdmission(principal, resource);

        assertSame(principal, admission.principal());
        assertSame(resource, admission.resource());
    }

    private static SecurityFilter authority(Class<?> resource, String method) throws Exception {
        SecurityFilter filter = new SecurityFilter();
        filter.identityAuthority = true;
        filter.sessionApplicationId = java.util.Optional.empty();
        ReceivingApplication receiving = mock(ReceivingApplication.class);
        when(receiving.applicationId()).thenReturn(null);
        when(receiving.identityAuthorityApplicationId()).thenReturn(AUTH);
        @SuppressWarnings("unchecked")
        Instance<ReceivingApplication> bean = mock(Instance.class);
        when(bean.isResolvable()).thenReturn(true);
        when(bean.get()).thenReturn(receiving);
        filter.receivingApplication = bean;
        ResourceInfo info = mock(ResourceInfo.class);
        when(info.getResourceClass()).thenReturn((Class) resource);
        when(info.getResourceMethod()).thenReturn(method(resource, method));
        filter.resourceInfo = info;
        return filter;
    }

    private static Method method(Class<?> type, String name) throws Exception {
        return type.getDeclaredMethod(name);
    }

    private static PrincipalContext principal(String applicationId) {
        PrincipalContext context = new PrincipalContext.Builder()
                .withDefaultRealm("acme")
                .withUserId("svc-1")
                .withRoles(new String[0])
                .withScope("SERVICE")
                .build();
        context.setApplicationId(applicationId);
        return context;
    }

    private static ResourceContext resource(String applicationId) {
        return new ResourceContext.Builder()
                .withApplicationId(applicationId)
                .withArea("security")
                .withFunctionalDomain("identity")
                .withAction("view")
                .build();
    }

    @FunctionalMapping(area = "security", domain = "identity")
    static class IdentityResource {
        void current() {}
    }

    @FunctionalMapping(area = "system", domain = "permission")
    static class DecisionResource {
        @DelegatedDecisionOperation
        void filter() {}
    }

    @FunctionalMapping(area = "security", domain = "application")
    static class CatalogResource {
        void list() {}
    }
}
