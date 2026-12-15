package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.Application;
import com.e2eq.framework.model.security.ApplicationAccessException;
import com.e2eq.framework.model.security.ApplicationRole;
import com.e2eq.framework.model.security.ApplicationTenancy;
import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.security.UserRealmRole;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.SecurityCallScope;
import com.e2eq.framework.model.securityrules.SecurityURI;
import com.e2eq.framework.model.securityrules.SecurityURIBody;
import com.e2eq.framework.model.securityrules.SecurityURIHeader;
import com.e2eq.framework.service.access.AccessInviteService;
import jakarta.enterprise.inject.Vetoed;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ApplicationRoleUseTest {

    static final String APP = "doc-audit";

    @Test
    void anApplicationDeclaringNoRolesStillShowsTheRolesItsRecordsUse() {
        Application app = application(List.of(), List.of("docaudit-D1"));
        UserRealmRole alice = assignment("alice", "docaudit-D1", "auditor", "user");
        UserRealmRole bob = assignment("bob", "docaudit-D1", "user");
        Map<String, List<String>> credentials = Map.of("alice", List.of("user", "*"), "bob", List.of("admin"));
        List<Policy> stored = List.of(
                policy("DOCAUDIT_AUDITOR", "auditor", APP, "docaudit-D1"),
                policy("PLATFORM_SYSTEM_ROLE_FULL", "system", "*", null),
                policy("OTHER_APP", "clerk", "other-app", "docaudit-D1"),
                policy("OTHER_REALM", "reviewer", APP, "elsewhere-D1"));
        List<Policy> defaults = List.of(policy("defaultUserPolicy", "user", null, null));

        ApplicationRoleUse.Response answer = ApplicationRoleUse.of(app, List.of(alice, bob), credentials, stored, defaults);

        assertEquals(Set.of("docaudit-D1"), answer.realms);
        Map<String, ApplicationRoleUse.RoleUse> roles = byName(answer);
        assertEquals(Set.of("admin", "auditor", "system", "user"), roles.keySet(), "never * and never another application's or realm's roles");
        assertFalse(roles.get("auditor").declared);
        assertEquals(Set.of("ASSIGNMENT", "POLICY"), roles.get("auditor").sources);
        assertEquals(1, roles.get("auditor").holders);
        assertEquals("APPLICATION", roles.get("auditor").policies.get(0).scope);
        assertEquals(2, roles.get("user").holders, "alice by assignment and credential, bob by assignment");
        assertEquals("DEFAULT", roles.get("user").policies.get(0).scope);
        assertEquals(Set.of("CREDENTIAL"), roles.get("admin").sources);
        assertEquals(0, roles.get("system").holders);
        assertEquals("ALL_APPLICATIONS", roles.get("system").policies.get(0).scope);
    }

    @Test
    void onlyActiveAssignmentsGiveRoles() {
        UserRealmRole invited = assignment("carol", "docaudit-D1", "auditor");
        invited.setStatus(UserRealmRole.STATUS_INVITED);
        UserRealmRole suspended = assignment("dan", "docaudit-D1", "auditor");
        suspended.setStatus(UserRealmRole.STATUS_SUSPENDED);
        UserRealmRole active = assignment("erin", "docaudit-D1", "user");
        active.setStatus(UserRealmRole.STATUS_ACTIVE);
        UserRealmRole legacy = assignment("finn", "docaudit-D1", "user");
        assertEquals(List.of(active, legacy), ApplicationRoleUse.active(List.of(invited, suspended, active, legacy)));
    }

    @Test
    void policiesMatchTheApplicationAndRealmWithoutCase() {
        Application app = application(List.of(), List.of("docaudit-D1"));
        ApplicationRoleUse.Response answer = ApplicationRoleUse.of(app, List.of(), Map.of(),
                List.of(policy("SHOUTED", "auditor", "DOC-AUDIT", "DOCAUDIT-D1")), List.of());
        ApplicationRoleUse.RoleUse auditor = byName(answer).get("auditor");
        assertNotNull(auditor, "the rule engine matches this policy, so the answer lists it");
        assertEquals("APPLICATION", auditor.policies.get(0).scope);
    }

    @Test
    void declaredRolesAreMarkedEvenWhenNobodyHoldsThem() {
        ApplicationRole reviewer = new ApplicationRole();
        reviewer.setName("reviewer");
        ApplicationRoleUse.Response answer = ApplicationRoleUse.of(application(List.of(reviewer), List.of()),
                List.of(), Map.of(), List.of(), List.of());
        ApplicationRoleUse.RoleUse role = byName(answer).get("reviewer");
        assertTrue(role.declared);
        assertEquals(Set.of("DECLARED"), role.sources);
        assertEquals(0, role.holders);
    }

    @Test
    void userPrincipalPoliciesNameNoRoles() {
        Policy personal = policy("ALICE_ONLY", "alice", APP, null);
        personal.setPrincipalType(Policy.PrincipalType.USER);
        assertTrue(ApplicationRoleUse.of(application(List.of(), List.of()), List.of(), Map.of(), List.of(personal), List.of())
                .roles.isEmpty());
    }

    @Vetoed
    static class NoPlatformRoles extends AccessInviteService {
        @Override
        public boolean callerIsSystemPrincipal() { return false; }

        @Override
        public Set<String> platformRoles(PrincipalContext caller) {
            return Set.of();
        }
    }

    @Test
    void onlyAPlatformInspectorMayAskAndIsRefusedBeforeAnyLookup() {
        PermissionResource resource = new PermissionResource();
        resource.accessInviteService = new NoPlatformRoles();
        var caller = new PrincipalContext.Builder().withUserId("alice").withDefaultRealm("own")
                .withScope("AUTHENTICATED").withRoles(new String[]{"admin"})
                .withDataDomain(new DataDomain("org", "acct", "tenant", 0, "alice")).build();
        SecurityCallScope.runWithContexts(caller, new ResourceContext.Builder().withRealm("own")
                .withArea("system").withFunctionalDomain("permission").withAction("roles").build(), () -> {
            ApplicationAccessException refused = assertThrows(ApplicationAccessException.class,
                    () -> resource.applicationRoles(APP));
            assertEquals(ApplicationAccessException.Code.PERMISSION_INSPECTION_FORBIDDEN, refused.code());
            return null;
        });
    }

    @Test
    void theAnswerHasContractNamesNotBareClassNames() {
        assertEquals("ApplicationRoleUse", schemaName(ApplicationRoleUse.Response.class));
        assertEquals("ApplicationRoleInUse", schemaName(ApplicationRoleUse.RoleUse.class));
        assertEquals("ApplicationRolePolicy", schemaName(ApplicationRoleUse.PolicyUse.class));
    }

    private static String schemaName(Class<?> type) {
        var schema = type.getAnnotation(org.eclipse.microprofile.openapi.annotations.media.Schema.class);
        return schema == null ? null : schema.name();
    }

    private static Map<String, ApplicationRoleUse.RoleUse> byName(ApplicationRoleUse.Response answer) {
        return answer.roles.stream().collect(java.util.stream.Collectors.toMap(role -> role.name, role -> role));
    }

    private static Application application(List<ApplicationRole> roles, List<String> realms) {
        Application app = new Application();
        app.setRefName(APP);
        app.setRoles(roles);
        ApplicationTenancy tenancy = new ApplicationTenancy();
        tenancy.setPlacement("REALMS");
        tenancy.setRealms(realms);
        app.setTenancy(tenancy);
        return app;
    }

    private static UserRealmRole assignment(String userId, String realm, String... roles) {
        UserRealmRole assignment = new UserRealmRole();
        assignment.setUserId(userId);
        assignment.setRealmRefName(realm);
        assignment.setRoles(List.of(roles));
        assignment.setAuthorizedApplications(List.of(APP));
        return assignment;
    }

    private static Policy policy(String refName, String role, String applicationId, String realm) {
        SecurityURIHeader header = new SecurityURIHeader.Builder()
                .withIdentity(role).withArea("*").withFunctionalDomain("*").withAction("*").build();
        SecurityURIBody body = new SecurityURIBody.Builder()
                .withRealm("*").withOrgRefName("*").withAccountNumber("*").withTenantId("*")
                .withOwnerId("*").withDataSegment("*").build();
        Policy policy = new Policy();
        policy.setRefName(refName);
        policy.setPrincipalId(role);
        policy.setPrincipalType(Policy.PrincipalType.ROLE);
        policy.setApplicationId(applicationId);
        policy.setRealmRefName(realm);
        policy.setRules(List.of(new Rule.Builder().withName(refName + "-rule")
                .withSecurityURI(new SecurityURI(header, body)).withEffect(RuleEffect.ALLOW).withPriority(10).build()));
        return policy;
    }
}
