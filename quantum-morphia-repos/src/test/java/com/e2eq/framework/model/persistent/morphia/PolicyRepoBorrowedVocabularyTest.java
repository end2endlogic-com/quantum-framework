package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.security.Application;
import com.e2eq.framework.model.security.ApplicationDeclarationValidator.Code;
import com.e2eq.framework.model.security.ApplicationRole;
import com.e2eq.framework.model.security.FunctionalAction;
import com.e2eq.framework.model.security.FunctionalDomain;
import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.security.VocabularyReference;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.SecurityURI;
import com.e2eq.framework.model.securityrules.SecurityURIBody;
import com.e2eq.framework.model.securityrules.SecurityURIHeader;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Policy admission over vocabulary an application borrows through {@code uses}: admitted only for
 * the domains and actions the owning application holds, refused with a typed code otherwise.
 */
class PolicyRepoBorrowedVocabularyTest {

    private static final String OWNER = "quantum-system";
    private static final String BORROWER = "helixor-licensing";

    @Test
    void admitsBorrowedDomainTheOwnerHolds() {
        PolicyRepo repo = repo(List.of(), ownerIntake("CREATE", "VIEW", "DECIDE"));
        Policy policy = policy("registration-review", rule("registration-review", "SECURITY", "REGISTRATION_INTAKE", "DECIDE"));

        repo.setDefaultValues(policy);
        assertNotNull(policy.getId());
    }

    @Test
    void admitsBorrowedDomainCaseInsensitively() {
        PolicyRepo repo = repo(List.of(), ownerIntake("CREATE"));
        repo.setDefaultValues(policy("registration-intake", rule("registration-intake", "security", "registration_intake", "create")));
    }

    @Test
    void refusesBorrowedActionTheOwnerDoesNotHold() {
        PolicyRepo repo = repo(List.of(), ownerIntake("CREATE", "VIEW"));
        Policy policy = policy("registration-review", rule("registration-review", "SECURITY", "REGISTRATION_INTAKE", "DECIDE"));

        PolicyAdmissionRefusedException refused = assertThrows(PolicyAdmissionRefusedException.class, () -> repo.setDefaultValues(policy));
        assertEquals(Code.POLICY_TRIPLE_UNDECLARED, refused.code());
        assertTrue(refused.getMessage().startsWith("POLICY_TRIPLE_UNDECLARED: "));
        assertTrue(refused.getMessage().contains(OWNER));
    }

    @Test
    void refusesBorrowedDomainTheOwnerDoesNotHold() {
        PolicyRepo repo = repo(List.of(), List.of());
        Policy policy = policy("registration-intake", rule("registration-intake", "SECURITY", "REGISTRATION_INTAKE", "CREATE"));

        PolicyAdmissionRefusedException refused = assertThrows(PolicyAdmissionRefusedException.class, () -> repo.setDefaultValues(policy));
        assertEquals(Code.USES_UNKNOWN, refused.code());
    }

    @Test
    void refusesDomainOfAnAreaTheApplicationDoesNotList() {
        FunctionalDomain other = domain(OWNER, "SECURITY", "IDENTITY_CONTRIBUTION", "CREATE");
        List<FunctionalDomain> ownerRows = new ArrayList<>(ownerIntake("CREATE"));
        ownerRows.add(other);
        PolicyRepo repo = repo(List.of(), ownerRows);
        Policy policy = policy("registration-intake", rule("registration-intake", "SECURITY", "IDENTITY_CONTRIBUTION", "CREATE"));

        PolicyAdmissionRefusedException refused = assertThrows(PolicyAdmissionRefusedException.class, () -> repo.setDefaultValues(policy));
        assertEquals(Code.POLICY_TRIPLE_UNDECLARED, refused.code());
    }

    @Test
    void refusesBorrowedGrantToARoleTheApplicationDoesNotDeclare() {
        PolicyRepo repo = repo(List.of(), ownerIntake("CREATE"));
        Application application = repo.applicationRepo.findByRefNameWithIgnoreRules(BORROWER).orElseThrow();
        application.setRoles(List.of(role("registration-intake")));
        Policy policy = policy("foreign-admin", rule("foreign-admin", "SECURITY", "REGISTRATION_INTAKE", "CREATE"));

        PolicyAdmissionRefusedException refused = assertThrows(PolicyAdmissionRefusedException.class, () -> repo.setDefaultValues(policy));
        assertEquals(Code.POLICY_BORROWED_FOREIGN_ROLE, refused.code());

        repo.setDefaultValues(policy("registration-intake", rule("registration-intake", "SECURITY", "REGISTRATION_INTAKE", "CREATE")));
    }

    @Test
    void platformRealmRolePoliciesUseBorrowedVocabularyWithoutDeclaringReservedRoles() {
        PolicyRepo repo = repo(List.of(), ownerIntake("CREATE"));
        for (String role : List.of("admin", "user")) {
            repo.setDefaultValues(policy(role, rule(role, "SECURITY", "REGISTRATION_INTAKE", "CREATE")));
        }
    }

    @Test
    void borrowedOnlyApplicationRefusesUnlistedAndGlobalAreas() {
        PolicyRepo repo = repo(List.of(), ownerIntake("CREATE"));
        for (Rule rule : List.of(rule("registration-intake", "*", "*", "*"),
                                 rule("registration-intake", "OTHER", "*", "VIEW"))) {
            PolicyAdmissionRefusedException refused = assertThrows(PolicyAdmissionRefusedException.class,
                () -> repo.setDefaultValues(policy("registration-intake", rule)));
            assertEquals(Code.POLICY_WILDCARD_OUTSIDE_APPLICATION, refused.code());
        }
    }

    @Test
    void wildcardDomainOverBorrowedAreaIsAdmittedWithOrWithoutOwnedVocabulary() {
        for (List<FunctionalDomain> owned : List.of(List.<FunctionalDomain>of(),
                List.of(domain(BORROWER, "LICENSING", "LICENSE_REQUEST", "VIEW")))) {
            PolicyRepo repo = repo(owned, ownerIntake("CREATE"));
            repo.setDefaultValues(policy("registration-intake", rule("registration-intake", "SECURITY", "*", "*")));
        }
    }

    @Test
    void borrowedWildcardIsBoundedInCachedAndUncachedDecisions() throws Exception {
        Policy stored = policy("registration-intake", rule("registration-intake", "SECURITY", "*", "*"));
        PolicyRepo vocabulary = repo(List.of(), List.of(
            domain(OWNER, "SECURITY", "REGISTRATION_INTAKE", "CREATE"),
            domain(OWNER, "SECURITY", "SECRET", "CREATE"),
            domain("*", "SECURITY", "GLOBAL_DOMAIN", "CREATE")));
        PolicyRepo repo = new PolicyRepo() {
            @Override public List<Policy> getAllListIgnoreRules(String realm) { return List.of(stored); }
            @Override public List<Policy> getPoliciesForIdentities(String realm, java.util.Collection<String> ids) {
                return List.of(stored);
            }
        };
        repo.applicationRepo = vocabulary.applicationRepo;
        repo.functionalDomainRepo = vocabulary.functionalDomainRepo;
        assertBoundedDecisions(repo);
        assertEquals("*", stored.getRules().get(0).getSecurityURI().getHeader().getFunctionalDomain());
        assertEquals("*", stored.getRules().get(0).getSecurityURI().getHeader().getAction());
    }

    static void assertBoundedDecisions(PolicyRepo repo) throws Exception {
        for (boolean cached : List.of(false, true)) {
            var engine = new com.e2eq.framework.security.runtime.RuleContext();
            for (var entry : java.util.Map.of("policyRepo", (Object) repo, "realmCacheEnabled", cached).entrySet()) {
                var field = engine.getClass().getDeclaredField(entry.getKey());
                field.setAccessible(true);
                field.set(engine, entry.getValue());
            }
            var principal = new com.e2eq.framework.model.securityrules.PrincipalContext.Builder()
                .withDefaultRealm("realm").withUserId("person").withRoles(new String[]{"registration-intake"})
                .withDataDomain(new com.e2eq.framework.model.persistent.base.DataDomain("org", "account", "tenant", 0, "person"))
                .build();
            for (String domain : List.of("REGISTRATION_INTAKE", "SECRET")) {
                for (String action : List.of("CREATE", "DELETE")) {
                    var resource = new com.e2eq.framework.model.securityrules.ResourceContext.Builder()
                        .withArea("SECURITY").withFunctionalDomain(domain).withAction(action).build();
                    resource.setApplicationId(BORROWER);
                    var decision = engine.checkRules(principal, resource, RuleEffect.DENY);
                    assertEquals(domain.equals("REGISTRATION_INTAKE") && action.equals("CREATE")
                        ? RuleEffect.ALLOW : RuleEffect.DENY,
                        decision.getFinalEffect(),
                        "cached=" + cached + " " + domain + "/" + action);
                    assertEquals(domain.equals("REGISTRATION_INTAKE") && action.equals("CREATE"),
                        decision.getMatchedRuleResults().stream().anyMatch(result ->
                            result.getRule().getName().equals("registration-intake-*")));
                }
            }
        }
    }

    @Test
    void expansionKeepsEachDomainsActionsAndSecurityConstraints() {
        PolicyRepo vocabulary = repo(List.of(), List.of(
            domain(OWNER, "SECURITY", "REGISTRATION_INTAKE", "CREATE"),
            domain(OWNER, "SECURITY", "AUDIT", "VIEW")));
        vocabulary.applicationRepo.findByRefNameWithIgnoreRules(BORROWER).orElseThrow()
            .getUses().get(0).setDomains(List.of("REGISTRATION_INTAKE", "AUDIT"));
        Rule original = rule("registration-intake", "SECURITY", "*", "*");
        original.setAndFilterString("dataDomain.tenantId:${pTenantId}");
        original.setFinalRule(true);
        original.setPriority(123);
        original.setExcludedFields(List.of("secret"));
        original.getSecurityURI().getBody().setRealm("realm");
        Policy stored = policy("registration-intake", original);
        PolicyRepo repo = new PolicyRepo() {
            @Override public List<Policy> getAllListIgnoreRules(String realm) { return List.of(stored); }
        };
        repo.applicationRepo = vocabulary.applicationRepo;
        repo.functionalDomainRepo = vocabulary.functionalDomainRepo;
        List<Rule> expanded = repo.getEffectiveRules("realm", List.of()).get("registration-intake");
        assertEquals(java.util.Set.of("audit/view", "registration_intake/create"), expanded.stream()
            .map(rule -> rule.getSecurityURI().getHeader().getFunctionalDomain() + "/"
                + rule.getSecurityURI().getHeader().getAction()).collect(java.util.stream.Collectors.toSet()));
        for (Rule rule : expanded) {
            assertEquals("realm", rule.getSecurityURI().getBody().getRealm());
            assertEquals(original.getAndFilterString(), rule.getAndFilterString());
            assertEquals(original.getExcludedFields(), rule.getExcludedFields());
            assertEquals(123, rule.getPriority());
            assertTrue(rule.isFinalRule());
        }
        original.getSecurityURI().getHeader().setAction("VIEW");
        assertEquals(List.of("audit"), repo.getEffectiveRules("realm", List.of()).get("registration-intake")
            .stream().map(rule -> rule.getSecurityURI().getHeader().getFunctionalDomain()).toList());
    }

    @Test
    void ownedVocabularyDoesNotPermitGlobalOrUnlistedAreaWildcards() {
        PolicyRepo repo = repo(List.of(domain(BORROWER, "LICENSING", "LICENSE_REQUEST", "VIEW")), ownerIntake("CREATE"));
        for (String area : List.of("*", "OTHER")) {
            assertEquals(Code.POLICY_WILDCARD_OUTSIDE_APPLICATION, assertThrows(PolicyAdmissionRefusedException.class,
                () -> repo.setDefaultValues(policy("registration-intake", rule("registration-intake", area, "*", "*")))).code());
        }
        repo.applicationRepo.findByRefNameWithIgnoreRules(BORROWER).orElseThrow().setUses(List.of());
        assertEquals(Code.POLICY_WILDCARD_OUTSIDE_APPLICATION, assertThrows(PolicyAdmissionRefusedException.class,
            () -> repo.setDefaultValues(policy("registration-intake", rule("registration-intake", "SECURITY", "*", "*")))).code());
    }

    @Test
    void borrowedWildcardRetainsRoleAdmission() {
        PolicyRepo repo = repo(List.of(), ownerIntake("CREATE"));
        repo.applicationRepo.findByRefNameWithIgnoreRules(BORROWER).orElseThrow().setRoles(List.of(role("registration-intake")));
        assertEquals(Code.POLICY_BORROWED_FOREIGN_ROLE, assertThrows(PolicyAdmissionRefusedException.class,
            () -> repo.setDefaultValues(policy("foreign-role", rule("foreign-role", "SECURITY", "*", "*")))).code());
    }

    @Test
    void borrowedReferenceTheOwnerDoesNotHoldIsNoVocabulary() {
        // Even a wildcard rule is refused before the wildcard shortcut: nothing is held to lend.
        PolicyRepo repo = repo(List.of(), List.of());
        PolicyAdmissionRefusedException refused = assertThrows(PolicyAdmissionRefusedException.class,
            () -> repo.setDefaultValues(policy("registration-intake", rule("registration-intake", "SECURITY", "*", "*"))));
        assertEquals(Code.USES_UNKNOWN, refused.code());
    }

    @Test
    void directUserPolicyDoesNotRequireADeclaredRole() {
        PolicyRepo repo = repo(List.of(), ownerIntake("CREATE"));
        Application application = repo.applicationRepo.findByRefNameWithIgnoreRules(BORROWER).orElseThrow();
        application.setRoles(List.of(role("registration-intake")));
        Policy asUser = policy("userT1", rule("userT1", "SECURITY", "REGISTRATION_INTAKE", "CREATE"));
        asUser.setPrincipalType(Policy.PrincipalType.USER);

        repo.setDefaultValues(asUser);
        asUser.setPrincipalType(Policy.PrincipalType.ROLE);
        assertEquals(Code.POLICY_BORROWED_FOREIGN_ROLE, assertThrows(PolicyAdmissionRefusedException.class,
            () -> repo.setDefaultValues(asUser)).code());
        asUser.setPrincipalType(null);
        assertEquals(Code.POLICY_BORROWED_FOREIGN_ROLE, assertThrows(PolicyAdmissionRefusedException.class,
            () -> repo.setDefaultValues(asUser)).code());
        asUser.setPrincipalType(Policy.PrincipalType.USER);
        asUser.setRules(List.of(rule("userT1", "SECURITY", "REGISTRATION_INTAKE", "DELETE")));
        assertEquals(Code.POLICY_TRIPLE_UNDECLARED, assertThrows(PolicyAdmissionRefusedException.class,
            () -> repo.setDefaultValues(asUser)).code());
    }

    @Test
    void ownedDomainWinsOverABorrowedReferenceOfTheSameKey() {
        // dev/prod still hold licensing 1.1.0's owned REGISTRATION_INTAKE row; it is judged as owned.
        PolicyRepo repo = repo(List.of(domain(BORROWER, "SECURITY", "REGISTRATION_INTAKE", "CREATE", "VIEW", "DECIDE")), List.of());
        repo.setDefaultValues(policy("registration-review", rule("registration-review", "SECURITY", "REGISTRATION_INTAKE", "DECIDE")));
    }

    @Test
    void ownVocabularyStillRefusesUnknownActionsWithTheirCode() {
        PolicyRepo repo = repo(List.of(domain(BORROWER, "LICENSING", "LICENSE_REQUEST", "VIEW")), List.of());
        Policy policy = policy("registration-intake", rule("registration-intake", "LICENSING", "LICENSE_REQUEST", "DELETE"));

        PolicyAdmissionRefusedException refused = assertThrows(PolicyAdmissionRefusedException.class, () -> repo.setDefaultValues(policy));
        assertEquals(Code.POLICY_TRIPLE_UNDECLARED, refused.code());
    }

    private static List<FunctionalDomain> ownerIntake(String... actions) {
        return List.of(domain(OWNER, "SECURITY", "REGISTRATION_INTAKE", actions));
    }

    static PolicyRepo repo(List<FunctionalDomain> borrowerRows, List<FunctionalDomain> ownerRows) {
        Application application = new Application();
        application.setRefName(BORROWER);
        VocabularyReference use = new VocabularyReference();
        use.setApplication(OWNER);
        use.setArea("SECURITY");
        use.setDomains(List.of("REGISTRATION_INTAKE"));
        application.setUses(List.of(use));

        PolicyRepo repo = new PolicyRepo();
        repo.policyAdmissionEnabled = true;
        repo.applicationRepo = new ApplicationRepo() {
            @Override
            public Optional<Application> findByRefNameWithIgnoreRules(String refName) {
                return BORROWER.equals(refName) ? Optional.of(application) : Optional.empty();
            }
        };
        repo.functionalDomainRepo = new FunctionalDomainRepo() {
            @Override
            public List<FunctionalDomain> findForApplicationWithIgnoreRules(String applicationId) {
                // As the real repo does, '*'-tagged rows come back for every application.
                List<FunctionalDomain> out = new ArrayList<>();
                List<FunctionalDomain> all = new ArrayList<>(borrowerRows);
                all.addAll(ownerRows);
                for (FunctionalDomain row : all) {
                    if ("*".equals(row.getApplicationId()) || row.getApplicationId().equalsIgnoreCase(applicationId)) {
                        out.add(row);
                    }
                }
                return out;
            }
        };
        return repo;
    }

    static FunctionalDomain domain(String applicationId, String area, String refName, String... actions) {
        FunctionalDomain domain = new FunctionalDomain();
        domain.setApplicationId(applicationId);
        domain.setArea(area);
        domain.setRefName(refName);
        List<FunctionalAction> rows = new ArrayList<>();
        for (String name : actions) {
            FunctionalAction action = new FunctionalAction();
            action.setRefName(name);
            rows.add(action);
        }
        domain.setFunctionalActions(rows);
        return domain;
    }

    private static ApplicationRole role(String name) {
        ApplicationRole role = new ApplicationRole();
        role.setName(name);
        return role;
    }

    static Policy policy(String principal, Rule rule) {
        Policy policy = new Policy();
        policy.setApplicationId(BORROWER);
        policy.setRealmRefName("*");
        policy.setPrincipalId(principal);
        policy.setPrincipalType(Policy.PrincipalType.ROLE);
        policy.setRules(List.of(rule));
        return policy;
    }

    static Rule rule(String identity, String area, String domain, String action) {
        SecurityURIHeader header = new SecurityURIHeader(identity, area, domain, action);
        return new Rule.Builder()
            .withName(identity + "-" + action)
            .withSecurityURI(new SecurityURI(header, new SecurityURIBody()))
            .withEffect(RuleEffect.ALLOW)
            .build();
    }
}
