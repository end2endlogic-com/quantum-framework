package com.e2eq.framework.security.runtime;

import com.e2eq.framework.model.security.intent.PolicyIntent;
import com.e2eq.framework.model.security.page.PageIntention;
import com.e2eq.framework.model.security.page.PermissionExpr;
import com.e2eq.framework.model.securityrules.RuleEffect;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end verification of the top-down UI-first workflow:
 * 1) Define a UI PageIntention (entry + affordances + UI-only surface) before writing any policy.
 * 2) Evaluate gaps for a role and inspect the suggestedMinimalGrant.
 * 3) Compile a PolicyIntent using named scopes, semantic priority tiers, and page bundles.
 * 4) Verify page access, affordances, tenant scoping filters, excludedFields, and tier precedence
 *    in milliseconds with zero Mongo/Auth infrastructure via PolicyTestHarness.
 */
class TopDownUiFirstPageIntentionTest {

    @Test
    void topDownUiFirstWorkflowResolvesPageGapsAndEnforcesScopedPolicyTiers() {
        // Step 1: UI-first PageIntention declaration (no raw policies yet)
        PageIntention orderReviewPage = PageIntention.builder("orders.review", "/orders/review")
                .displayName("Order Review Queue")
                .menuGroup("operations")
                .contextScope(PageIntention.ContextScope.TENANT)
                .entry(PermissionExpr.allOf(
                        PermissionExpr.parse("sales/order/LIST"),
                        PermissionExpr.parse("sales/customer/VIEW")))
                .affordance("approveOrder", "sales/order/APPROVE")
                .affordance("deleteOrder", "sales/order/DELETE")
                .affordance("diagnosticsDrawer", "ui/diagnostics/open")
                .build();

        PageIntention opsOverviewPage = PageIntention.builder("ops.overview", "/overview")
                .displayName("Operations Overview")
                .entry(PermissionExpr.anyOf(
                        PermissionExpr.parse("sales/order/LIST"),
                        PermissionExpr.parse("billing/invoice/LIST")))
                .build();

        // Step 2: Before any policy is granted, evaluating the page reports exact missing entry APIs + a suggested grant
        PolicyTestHarness emptyHarness = PolicyTestHarness.create()
                .withPages(List.of(orderReviewPage, opsOverviewPage));

        PageIntentionEvaluator.PageEvaluationResult before =
                emptyHarness.asRole("order-reviewer").inTenant("acme").evaluatePage("orders.review");
        assertFalse(before.accessible());
        assertEquals(List.of("sales/order/LIST", "sales/customer/VIEW"), before.missingEntryPermissions());
        assertNotNull(before.suggestedMinimalGrant(), "Diagnostics should propose a minimal PolicyIntent grant");

        // Step 3: Author high-level PolicyIntent using page bundle + semantic tiers + field exclusion
        PolicyIntent reviewerIntent = new PolicyIntent();
        reviewerIntent.setPrincipalId("order-reviewer");

        PolicyIntent.Grant pageGrant = new PolicyIntent.Grant();
        pageGrant.setName("reviewer-page");
        pageGrant.setTier(PolicyIntent.PolicyTier.APP_SPECIFIC);
        pageGrant.setScope(PolicyIntent.ScopePreset.SAME_TENANT);
        pageGrant.setPages(List.of("orders.review:approveOrder"));
        pageGrant.setExcludedFields(List.of("internalCost", "marginPercent"));

        PolicyIntent.Grant hardDenyDelete = new PolicyIntent.Grant();
        hardDenyDelete.setName("no-delete");
        hardDenyDelete.setTier(PolicyIntent.PolicyTier.HARD_DENY);
        hardDenyDelete.setEffect(RuleEffect.DENY);
        hardDenyDelete.setScope(PolicyIntent.ScopePreset.GLOBAL);
        hardDenyDelete.setAllow(Map.of("sales/order", List.of("DELETE")));

        reviewerIntent.setGrants(List.of(pageGrant, hardDenyDelete));

        Map<String, Map<String, List<String>>> vocab = Map.of(
                "sales", Map.of(
                        "order", List.of("LIST", "VIEW", "APPROVE", "DELETE"),
                        "customer", List.of("VIEW")));

        // Step 4: Verify everything offline with PolicyTestHarness
        PolicyTestHarness harness = PolicyTestHarness.create()
                .withPages(List.of(orderReviewPage, opsOverviewPage))
                .withIntent(reviewerIntent)
                .assertNoLintErrors(vocab);

        PolicyTestHarness.Scenario reviewer = harness.asRole("order-reviewer").inTenant("acme");
        reviewer.assertCanEnterPage("orders.review")
                .assertCanEnterPage("ops.overview") // satisfied via anyOf(sales/order/LIST)
                .assertCanAfford("orders.review", "approveOrder")
                .assertCannotAfford("orders.review", "deleteOrder")
                .assertCannotAfford("orders.review", "diagnosticsDrawer")
                .assertDenied("sales", "order", "DELETE")
                .assertAllowed("sales", "order", "APPROVE")
                .withFilterContaining("dataDomain.tenantId:${pTenantId}")
                .withExcludedField("internalCost");

        PageIntentionEvaluator.PageEvaluationResult evaluated = reviewer.evaluatePage("orders.review");
        assertTrue(evaluated.accessible());
        assertEquals("SCOPED", evaluated.decisionScope());
        assertTrue(evaluated.excludedFields().contains("internalCost"));
        assertTrue(evaluated.excludedFields().contains("marginPercent"));
    }

    @Test
    void mixedDataDomainPageIsAccessibleWhenAtLeastOneDataDomainAllowsAccess() {
        PageIntention catalogQueue = PageIntention.builder("catalog.shared", "/catalog/shared")
                .displayName("Shared Catalog")
                .dataDomainMode(PageIntention.DataDomainMode.ANY_ACCESSIBLE_DOMAIN)
                .entry("catalog/item/LIST")
                .rowAffordance("editItem", "catalog/item/UPDATE", "UPDATE")
                .build();

        PageIntention activeOnlyCreate = PageIntention.builder("catalog.create", "/catalog/new")
                .displayName("Create Catalog Item")
                .dataDomainMode(PageIntention.DataDomainMode.ACTIVE_DATA_DOMAIN)
                .entry("catalog/item/LIST")
                .build();

        // Body-scoped rule grants access ONLY on org=partner-shared (NOT on user's own org=acme)
        com.e2eq.framework.model.securityrules.SecurityURIBody sharedBody =
                new com.e2eq.framework.model.securityrules.SecurityURIBody.Builder()
                        .withRealm("*")
                        .withOrgRefName("partner-shared")
                        .withAccountNumber("*")
                        .withTenantId("*")
                        .withOwnerId("*")
                        .withDataSegment("*")
                        .withResourceId("*")
                        .build();
        com.e2eq.framework.model.security.Rule sharedOnlyRule = new com.e2eq.framework.model.security.Rule.Builder()
                .withName("allow-shared-org-list")
                .withSecurityURI(new com.e2eq.framework.model.securityrules.SecurityURI(
                        new com.e2eq.framework.model.securityrules.SecurityURIHeader("partner-viewer", "catalog", "item", "LIST"),
                        sharedBody))
                .withEffect(RuleEffect.ALLOW)
                .withPriority(10)
                .withFinalRule(true)
                .build();

        com.e2eq.framework.model.persistent.base.DataDomain sharedDd =
                new com.e2eq.framework.model.persistent.base.DataDomain("partner-shared", "acct-shared", "shared-tenant", 0, "system@shared.com");

        PolicyTestHarness harness = PolicyTestHarness.create()
                .withPages(List.of(catalogQueue, activeOnlyCreate))
                .withRule(sharedOnlyRule);

        PolicyTestHarness.Scenario user = harness.asRole("partner-viewer")
                .inOrg("acme")
                .inTenant("acme-tenant")
                .withCandidateDataDomains(sharedDd);

        // Under ANY_ACCESSIBLE_DOMAIN: user can enter page because at least 1 DataDomain allows LIST
        PageIntentionEvaluator.PageEvaluationResult queueResult = user.evaluatePage("catalog.shared");
        assertTrue(queueResult.accessible());
        assertEquals("MIXED_DATA_DOMAIN", queueResult.decisionScope());
        assertFalse(queueResult.matchedDataDomains().isEmpty());
        assertTrue(queueResult.affordances().get("editItem").rowBound());
        assertEquals("UPDATE", queueResult.affordances().get("editItem").rowAction());

        // Under ACTIVE_DATA_DOMAIN: user's own org=acme is denied, so page entry is denied
        user.assertCannotEnterPage("catalog.create");

        // Also verify PrincipalContext.dataDomainPolicy FIXED vectors are harvested automatically
        com.e2eq.framework.model.security.DataDomainPolicy ddPolicy = new com.e2eq.framework.model.security.DataDomainPolicy();
        com.e2eq.framework.model.security.DataDomainPolicyEntry ddEntry = new com.e2eq.framework.model.security.DataDomainPolicyEntry();
        ddEntry.setResolutionMode(com.e2eq.framework.model.security.DataDomainPolicyEntry.ResolutionMode.FIXED);
        ddEntry.setDataDomains(List.of(sharedDd));
        ddPolicy.setPolicyEntries(Map.of("catalog/item", ddEntry));

        com.e2eq.framework.model.securityrules.PrincipalContext pcWithPolicy =
                new com.e2eq.framework.model.securityrules.PrincipalContext.Builder()
                        .withDefaultRealm("test-realm")
                        .withApplicationId("test-app")
                        .withDataDomain(new com.e2eq.framework.model.persistent.base.DataDomain("acme", "a1", "acme-tenant", 0, "alice@acme.com"))
                        .withUserId("alice@acme.com")
                        .withRoles(new String[]{"partner-viewer"})
                        .withScope("api")
                        .withDataDomainPolicy(ddPolicy)
                        .build();

        PageIntentionEvaluator.PageEvaluationResult autoHarvested =
                PageIntentionEvaluator.evaluate(harness.ruleContext(), pcWithPolicy, catalogQueue, true);
        assertTrue(autoHarvested.accessible(), "DataDomainPolicy FIXED vectors should be discovered automatically");
        assertEquals("MIXED_DATA_DOMAIN", autoHarvested.decisionScope());
    }
}
