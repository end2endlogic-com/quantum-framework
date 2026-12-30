package com.e2eq.framework.security.runtime;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.security.intent.PolicyIntent;
import com.e2eq.framework.model.security.intent.PolicyIntentCompiler;
import com.e2eq.framework.model.security.intent.PolicyLinter;
import com.e2eq.framework.model.security.page.PageIntention;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.SecurityCheckResponse;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Zero-infrastructure, in-memory policy & page-intention test harness backed directly by
 * Quantum's real {@link RuleContext}.
 *
 * <p>Designed for both JUnit tests and AI agent feedback loops: runs in milliseconds with no
 * MongoDB or Auth server, prints detailed rule traces on assertion failures, and supports
 * top-down UI-first testing via {@link PageIntention}.
 *
 * <pre>{@code
 * PolicyTestHarness harness = PolicyTestHarness.create()
 *     .withPage(ordersReviewPage)
 *     .withIntent(reviewerIntent);
 *
 * harness.asRole("order-reviewer").inTenant("acme")
 *     .assertCanEnterPage("orders.review")
 *     .assertCanAfford("orders.review", "approveOrder")
 *     .assertCannotAfford("orders.review", "deleteOrder")
 *     .assertAllowed("sales", "order", "APPROVE")
 *     .withFilterContaining("dataDomain.tenantId:${pTenantId}");
 * }</pre>
 */
public final class PolicyTestHarness {

    private final RuleContext ruleContext;
    private final Map<String, PageIntention> pages = new LinkedHashMap<>();
    private final List<Policy> loadedPolicies = new ArrayList<>();
    private String defaultRealm = "test-realm";
    private String defaultApplicationId = "test-app";

    private PolicyTestHarness() {
        this.ruleContext = new RuleContext();
        this.ruleContext.clear();
    }

    public static PolicyTestHarness create() {
        return new PolicyTestHarness();
    }

    public PolicyTestHarness withRealm(String realm) {
        this.defaultRealm = Objects.requireNonNull(realm, "realm");
        return this;
    }

    public PolicyTestHarness withApplicationId(String applicationId) {
        this.defaultApplicationId = Objects.requireNonNull(applicationId, "applicationId");
        return this;
    }

    public PolicyTestHarness withPage(PageIntention page) {
        Objects.requireNonNull(page, "page");
        pages.put(page.getId().toLowerCase(Locale.ROOT), page);
        return this;
    }

    public PolicyTestHarness withPages(Collection<PageIntention> pageList) {
        if (pageList != null) {
            pageList.forEach(this::withPage);
        }
        return this;
    }

    public PolicyTestHarness withPolicy(Policy policy) {
        Objects.requireNonNull(policy, "policy");
        loadedPolicies.add(policy);
        if (policy.getRules() != null) {
            for (Rule rule : policy.getRules()) {
                if (rule != null && rule.getSecurityURI() != null && rule.getSecurityURI().getHeader() != null) {
                    ruleContext.addRule(rule.getSecurityURI().getHeader(), rule);
                }
            }
        }
        return this;
    }

    public PolicyTestHarness withRule(Rule rule) {
        Objects.requireNonNull(rule, "rule");
        ruleContext.addRule(rule.getSecurityURI().getHeader(), rule);
        return this;
    }

    public PolicyTestHarness withIntent(PolicyIntent intent) {
        return withPolicy(PolicyIntentCompiler.compile(intent, pages.values()));
    }

    /**
     * Runs {@link PolicyLinter} against every loaded policy and fails immediately on any ERROR.
     */
    public PolicyTestHarness assertNoLintErrors(Map<String, ? extends Map<String, ? extends Collection<String>>> vocabulary) {
        List<PolicyLinter.LintIssue> errors = new ArrayList<>();
        for (Policy p : loadedPolicies) {
            for (PolicyLinter.LintIssue issue : PolicyLinter.lint(p, vocabulary)) {
                if (issue.severity() == PolicyLinter.Severity.ERROR) {
                    errors.add(issue);
                }
            }
        }
        if (!errors.isEmpty()) {
            StringBuilder sb = new StringBuilder("Policy lint errors detected:\n");
            for (PolicyLinter.LintIssue e : errors) {
                sb.append("  - [").append(e.code()).append("] rule=").append(e.ruleName())
                        .append(": ").append(e.message())
                        .append(" -> ").append(e.suggestion()).append('\n');
            }
            throw new AssertionError(sb.toString());
        }
        return this;
    }

    public RuleContext ruleContext() {
        return ruleContext;
    }

    public Scenario asRole(String... roles) {
        return new Scenario("test-user@example.com", roles);
    }

    public Scenario asUser(String userId, String... roles) {
        return new Scenario(userId, roles);
    }

    public final class Scenario {
        private final String userId;
        private final String[] roles;
        private String realm = defaultRealm;
        private String applicationId = defaultApplicationId;
        private String orgRefName = "org-default";
        private String accountNumber = "acct-default";
        private String tenantId = "tenant-default";
        private int dataSegment = 0;
        private final List<DataDomain> candidateDataDomains = new ArrayList<>();

        private Scenario(String userId, String... roles) {
            this.userId = Objects.requireNonNull(userId, "userId");
            this.roles = roles == null ? new String[0] : roles;
        }

        public Scenario withCandidateDataDomains(DataDomain... domains) {
            if (domains != null) {
                for (DataDomain d : domains) {
                    if (d != null) this.candidateDataDomains.add(d);
                }
            }
            return this;
        }

        public Scenario inRealm(String realm) {
            this.realm = realm;
            return this;
        }

        public Scenario inApplication(String applicationId) {
            this.applicationId = applicationId;
            return this;
        }

        public Scenario inTenant(String tenantId) {
            this.tenantId = tenantId;
            return this;
        }

        public Scenario inOrg(String orgRefName) {
            this.orgRefName = orgRefName;
            return this;
        }

        public PrincipalContext principalContext() {
            DataDomain dd = new DataDomain(orgRefName, accountNumber, tenantId, dataSegment, userId);
            return new PrincipalContext.Builder()
                    .withDefaultRealm(realm)
                    .withApplicationId(applicationId)
                    .withDataDomain(dd)
                    .withUserId(userId)
                    .withRoles(roles)
                    .withScope("api")
                    .build();
        }

        public SecurityCheckResponse check(String area, String domain, String action) {
            PrincipalContext pc = principalContext();
            ResourceContext rc = new ResourceContext.Builder()
                    .withRealm(realm)
                    .withApplicationId(applicationId)
                    .withArea(area)
                    .withFunctionalDomain(domain)
                    .withAction(action)
                    .withOwnerId(userId)
                    .withDataDomain(pc.getDataDomain())
                    .build();
            return ruleContext.checkRules(pc, rc);
        }

        public ActionAssertion assertAllowed(String area, String domain, String action) {
            SecurityCheckResponse resp = check(area, domain, action);
            if (resp.getFinalEffect() != RuleEffect.ALLOW) {
                throw new AssertionError("Expected ALLOW for " + area + "/" + domain + "/" + action
                        + " as user=" + userId + " roles=" + List.of(roles) + " tenant=" + tenantId
                        + ", but got " + resp.getFinalEffect()
                        + " (winningRule=" + resp.getWinningRuleName()
                        + ", scope=" + resp.getDecisionScope() + ")");
            }
            return new ActionAssertion(this, area, domain, action, resp);
        }

        public Scenario assertDenied(String area, String domain, String action) {
            SecurityCheckResponse resp = check(area, domain, action);
            if (resp.getFinalEffect() != RuleEffect.DENY) {
                throw new AssertionError("Expected DENY for " + area + "/" + domain + "/" + action
                        + " as user=" + userId + " roles=" + List.of(roles) + " tenant=" + tenantId
                        + ", but got " + resp.getFinalEffect()
                        + " (winningRule=" + resp.getWinningRuleName() + ")");
            }
            return this;
        }

        public PageIntentionEvaluator.PageEvaluationResult evaluatePage(String pageId) {
            PageIntention page = requirePage(pageId);
            return PageIntentionEvaluator.evaluate(
                    ruleContext, principalContext(), page, candidateDataDomains, true);
        }

        public Scenario assertCanEnterPage(String pageId) {
            PageIntentionEvaluator.PageEvaluationResult res = evaluatePage(pageId);
            if (!res.accessible()) {
                throw new AssertionError("Expected page '" + pageId + "' (" + res.route()
                        + ") to be accessible for roles=" + List.of(roles)
                        + ", but entry was DENIED. Missing permissions: " + res.missingEntryPermissions());
            }
            return this;
        }

        public Scenario assertCannotEnterPage(String pageId) {
            PageIntentionEvaluator.PageEvaluationResult res = evaluatePage(pageId);
            if (res.accessible()) {
                throw new AssertionError("Expected page '" + pageId + "' (" + res.route()
                        + ") to be DENIED for roles=" + List.of(roles) + ", but entry was ALLOWED.");
            }
            return this;
        }

        public Scenario assertCanAfford(String pageId, String affordance) {
            PageIntentionEvaluator.PageEvaluationResult res = evaluatePage(pageId);
            PageIntentionEvaluator.AffordanceDecision aff = res.affordances().get(affordance);
            if (aff == null) {
                throw new AssertionError("Page '" + pageId + "' has no affordance '" + affordance
                        + "'. Known affordances: " + res.affordances().keySet());
            }
            if (!aff.allowed()) {
                throw new AssertionError("Expected affordance '" + affordance + "' on page '" + pageId
                        + "' to be ALLOWED for roles=" + List.of(roles)
                        + ", but got DENIED. Missing: " + aff.missingPermissions());
            }
            return this;
        }

        public Scenario assertCannotAfford(String pageId, String affordance) {
            PageIntentionEvaluator.PageEvaluationResult res = evaluatePage(pageId);
            PageIntentionEvaluator.AffordanceDecision aff = res.affordances().get(affordance);
            if (aff == null) {
                throw new AssertionError("Page '" + pageId + "' has no affordance '" + affordance
                        + "'. Known affordances: " + res.affordances().keySet());
            }
            if (aff.allowed()) {
                throw new AssertionError("Expected affordance '" + affordance + "' on page '" + pageId
                        + "' to be DENIED for roles=" + List.of(roles) + ", but got ALLOWED.");
            }
            return this;
        }

        public String explain(String area, String domain, String action) {
            SecurityCheckResponse resp = check(area, domain, action);
            return String.format("%s/%s/%s -> %s (scope=%s, winningRule=%s, priority=%s, final=%s, filters=%s, excludedFields=%s)",
                    area, domain, action,
                    resp.getFinalEffect(),
                    resp.getDecisionScope(),
                    resp.getWinningRuleName(),
                    resp.getWinningRulePriority(),
                    resp.getWinningRuleFinal(),
                    resp.getFilterConstraints() == null ? 0 : resp.getFilterConstraints().size(),
                    resp.getExcludedFields());
        }

        private PageIntention requirePage(String pageId) {
            PageIntention page = pages.get(pageId.toLowerCase(Locale.ROOT));
            if (page == null) {
                throw new IllegalArgumentException("Unknown PageIntention '" + pageId + "'. Registered: " + pages.keySet());
            }
            return page;
        }
    }

    public static final class ActionAssertion {
        private final Scenario scenario;
        private final String area;
        private final String domain;
        private final String action;
        private final SecurityCheckResponse response;

        private ActionAssertion(Scenario scenario, String area, String domain, String action, SecurityCheckResponse response) {
            this.scenario = scenario;
            this.area = area;
            this.domain = domain;
            this.action = action;
            this.response = response;
        }

        public ActionAssertion withFilterContaining(String expectedSubstring) {
            List<String> allFilters = new ArrayList<>();
            if (response.getFilterConstraints() != null) {
                for (SecurityCheckResponse.RuleFilterInfo info : response.getFilterConstraints()) {
                    if (info.getAndFilterString() != null) allFilters.add(info.getAndFilterString());
                    if (info.getOrFilterString() != null) allFilters.add(info.getOrFilterString());
                }
            }
            boolean matched = allFilters.stream().anyMatch(f -> f.contains(expectedSubstring));
            if (!matched) {
                throw new AssertionError("Expected filter for " + area + "/" + domain + "/" + action
                        + " to contain '" + expectedSubstring + "', but got filters: " + allFilters);
            }
            return this;
        }

        public ActionAssertion withExcludedField(String fieldPath) {
            if (response.getExcludedFields() == null || !response.getExcludedFields().contains(fieldPath)) {
                throw new AssertionError("Expected excluded field '" + fieldPath + "' for "
                        + area + "/" + domain + "/" + action + ", but got: " + response.getExcludedFields());
            }
            return this;
        }

        public Scenario and() {
            return scenario;
        }
    }
}
