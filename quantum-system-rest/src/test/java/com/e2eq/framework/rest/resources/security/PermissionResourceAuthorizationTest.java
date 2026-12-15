package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.SecurityCallScope;
import com.e2eq.framework.service.access.AccessInviteService;
import jakarta.enterprise.inject.Vetoed;
import com.e2eq.framework.model.security.ApplicationAccessException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Unwired lookup dependencies deliberately fail if a refusal ever reaches target resolution. */
class PermissionResourceAuthorizationTest {
    @Vetoed
    static class NoAdministrativeAuthority extends AccessInviteService {
        @Override
        public boolean policyAllowsPermissionInspection(String realm, String user, String tenant) {
            return false;
        }

        @Override
        public boolean callerIsSystemPrincipal() { return false; }

        @Override
        public java.util.Set<String> platformRoles(PrincipalContext caller) {
            return java.util.Set.of();
        }
    }

    @Test
    void refusesEveryInspectionBeforeAnyTargetLookup() {
        PermissionResource resource = new PermissionResource();
        resource.accessInviteService = new NoAdministrativeAuthority();
        var caller = new PrincipalContext.Builder().withUserId("alice").withDefaultRealm("own")
                .withScope("AUTHENTICATED").withRoles(new String[]{"user"})
                .withDataDomain(new DataDomain("org", "acct", "tenant", 0, "alice")).build();
        SecurityCallScope.runWithContexts(caller, new ResourceContext.Builder().withRealm("own")
                .withArea("system").withFunctionalDomain("permission").withAction("check").build(), () -> {
            for (String target : List.of("bob", "nonexistent")) {
                var provenance = new PermissionResource.RoleProvenanceRequest();
                provenance.userId = target;
                provenance.realm = "own";
                refused(() -> resource.roleProvenance(provenance));
                var check = new PermissionResource.CheckRequest();
                check.identity = target;
                check.realm = "own";
                refused(() -> resource.check(check));
                refused(() -> resource.checkWithIndex(check));
                var evaluate = new PermissionResource.EvaluateRequest();
                evaluate.identity = target;
                evaluate.realm = "own";
                refused(() -> resource.evaluateFunctionalAccess(true, evaluate));
            }
            return null;
        });
    }

    @Test
    void authCheckUsesRealmOwnerAndCannotInspectSelfInAnotherTenant() {
        PermissionResource resource = new PermissionResource();
        resource.identityStoreRealm = java.util.Optional.of("auth");
        resource.accessInviteService = new NoAdministrativeAuthority() {
            @Override public String policyApplicationId(String realm) { assertEquals("own", realm); return "own-app"; }
            @Override public com.e2eq.framework.model.securityrules.SecurityCheckResponse checkManagementPermission(
                    PrincipalContext principal, ResourceContext target, java.util.Map<String, Object> request) {
                assertEquals("own-app", principal.getApplicationId());
                assertEquals("T1", principal.getDataDomain().getTenantId());
                assertArrayEquals(new String[]{"user"}, principal.getRoles());
                assertEquals(java.util.List.of("T2"), request.get("authorizedTenantIds"));
                var result = new com.e2eq.framework.model.securityrules.SecurityCheckResponse(principal, target);
                result.setFinalEffect(com.e2eq.framework.model.securityrules.RuleEffect.DENY);
                return result;
            }
        };
        var domain = new DataDomain("org", "acct", "T1", 0, "alice");
        resource.securityUtils = new com.e2eq.framework.util.SecurityUtils() {
            @Override public DataDomain getDefaultDataDomain() { return domain; }
        };
        resource.identityRoleResolver = new com.e2eq.framework.model.persistent.morphia.IdentityRoleResolver() {
            @Override public java.util.Map<String, java.util.EnumSet<com.e2eq.framework.model.auth.RoleSource>> resolveRoleSources(
                    String identity, String realm, String application, io.quarkus.security.identity.SecurityIdentity security) {
                assertEquals("own-app", application);
                return new java.util.LinkedHashMap<>(java.util.Map.of("user",
                    java.util.EnumSet.of(com.e2eq.framework.model.auth.RoleSource.REALM)));
            }
        };
        resource.ruleContext = new com.e2eq.framework.security.runtime.RuleContext() {
            @Override public com.e2eq.framework.model.securityrules.SecurityCheckResponse checkRules(
                    PrincipalContext principal, ResourceContext target,
                    Class<? extends com.e2eq.framework.model.persistent.base.UnversionedBaseModel> model,
                    Object row, com.e2eq.framework.model.securityrules.RuleEffect effect,
                    com.e2eq.framework.model.securityrules.EvalMode mode) {
                assertEquals("own-app", principal.getApplicationId());
                assertEquals("own-app", target.getApplicationId());
                assertEquals("T1", principal.getDataDomain().getTenantId());
                return new com.e2eq.framework.model.securityrules.SecurityCheckResponse(principal, target);
            }
        };
        var caller = new PrincipalContext.Builder().withUserId("alice").withDefaultRealm("own")
            .withApplicationId("caller-app").withScope("AUTHENTICATED").withRoles(new String[]{"user"}).withDataDomain(domain).build();
        var check = new PermissionResource.CheckRequest();
        check.identity = "alice"; check.realm = "own"; check.applicationId = "unrelated-app"; check.tenantId = "T1";
        SecurityCallScope.runWithContexts(caller, new ResourceContext.Builder().withRealm("own").withApplicationId("caller-app")
                .withArea("system").withFunctionalDomain("permission").withAction("check").build(), () -> {
            assertEquals(200, resource.check(check).getStatus());
            check.area = "SECURITY"; check.functionalDomain = "USER_REALM_ROLE"; check.action = "VIEW";
            check.resource = java.util.Map.of("authorizedTenantIds", java.util.List.of("T2"));
            var decision = (com.e2eq.framework.model.securityrules.SecurityCheckResponse) resource.check(check).getEntity();
            assertEquals(com.e2eq.framework.model.securityrules.RuleEffect.DENY, decision.getFinalEffect());
            assertSame(caller, com.e2eq.framework.model.securityrules.SecurityContext.getPrincipalContext().orElseThrow());
            check.tenantId = "T2";
            refused(() -> resource.check(check));
            return null;
        });

    }

    private void refused(org.junit.jupiter.api.function.Executable call) {
        ApplicationAccessException exception = assertThrows(ApplicationAccessException.class, call);
        assertEquals(403, exception.code().httpStatus());
        assertEquals(ApplicationAccessException.Code.PERMISSION_INSPECTION_FORBIDDEN, exception.code());
        assertEquals("PERMISSION_INSPECTION_FORBIDDEN: You may not inspect permissions for the requested scope.",
                exception.publicMessage());
    }
}
