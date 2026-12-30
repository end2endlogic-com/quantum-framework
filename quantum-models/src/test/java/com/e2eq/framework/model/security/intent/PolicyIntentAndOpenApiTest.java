package com.e2eq.framework.model.security.intent;

import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.security.page.PageIntention;
import com.e2eq.framework.model.security.page.PermissionExpr;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.SecurityURI;
import com.e2eq.framework.model.securityrules.SecurityURIBody;
import com.e2eq.framework.model.securityrules.SecurityURIHeader;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PolicyIntentAndOpenApiTest {

    @Test
    void compilesPageBundleIntentAndLintsCleanlyAgainstPolyglotPythonFastApiOpenApi() {
        // Simulate a Python FastAPI service emitting x-quantum-permission on its OpenAPI routes.
        String pythonOpenApi = """
                {
                  "openapi": "3.1.0",
                  "paths": {
                    "/api/orders": {
                      "get": {
                        "operationId": "list_orders",
                        "x-quantum-permission": { "area": "sales", "functionalDomain": "order", "action": "LIST" }
                      }
                    },
                    "/api/orders/{id}/approve": {
                      "post": {
                        "operationId": "approve_order",
                        "x-quantum-permission": "sales/order/APPROVE"
                      }
                    },
                    "/api/customers/{id}": {
                      "get": {
                        "operationId": "get_customer",
                        "x-quantum-permission": { "area": "sales", "domain": "customer", "action": "VIEW" }
                      }
                    }
                  }
                }
                """;

        OpenApiVocabularyReader.OpenApiVocabulary openApiVocab = OpenApiVocabularyReader.readJson(pythonOpenApi);
        assertEquals(List.of("APPROVE", "LIST"), openApiVocab.vocabulary().get("sales").get("order"));
        assertEquals(List.of("VIEW"), openApiVocab.vocabulary().get("sales").get("customer"));
        assertEquals(3, openApiVocab.endpoints().size());

        PageIntention reviewPage = PageIntention.builder("orders.review", "/orders/review")
                .displayName("Order Review")
                .entry(PermissionExpr.allOf(
                        PermissionExpr.parse("sales/order/LIST"),
                        PermissionExpr.parse("sales/customer/VIEW")))
                .affordance("approveOrder", "sales/order/APPROVE")
                .build();

        PolicyIntent intent = new PolicyIntent();
        intent.setPrincipalId("order-reviewer");
        PolicyIntent.Grant grant = new PolicyIntent.Grant();
        grant.setName("review-orders");
        grant.setTier(PolicyIntent.PolicyTier.APP_SPECIFIC);
        grant.setScope(PolicyIntent.ScopePreset.SAME_TENANT);
        grant.setPages(List.of("orders.review:approveOrder"));
        intent.setGrants(List.of(grant));

        Policy compiled = PolicyIntentCompiler.compile(intent, List.of(reviewPage));
        assertEquals("ORDER_REVIEWER_INTENT", compiled.getRefName());
        assertEquals(3, compiled.getRules().size());
        assertTrue(compiled.getRules().stream().allMatch(r ->
                "dataDomain.tenantId:${pTenantId}".equals(r.getAndFilterString())
                        && r.getPriority() == PolicyIntent.PolicyTier.APP_SPECIFIC.priority()
                        && r.isFinalRule()));

        List<PolicyLinter.LintIssue> issues = PolicyLinter.lint(compiled, openApiVocab.vocabulary());
        assertTrue(issues.isEmpty(), "Expected zero lint issues, got: " + issues);
    }

    @Test
    void linterCatchesBodyTemplateVariablesUnknownVocabularyAndPriorityOverwrites() {
        Policy broken = new Policy();
        broken.setRefName("BROKEN_POLICY");
        broken.setPrincipalId("reviewer");

        // Bug 1: ${pTenantId} mistakenly placed in securityURI.body instead of andFilterString
        SecurityURIBody badBody = new SecurityURIBody.Builder()
                .withRealm("*").withOrgRefName("*").withAccountNumber("*")
                .withTenantId("${pTenantId}").withOwnerId("*").withDataSegment("*").withResourceId("*")
                .build();
        Rule badBodyRule = new Rule.Builder()
                .withName("bad-body")
                .withSecurityURI(new SecurityURI(new SecurityURIHeader("reviewer", "sales", "order", "NONEXISTENT"), badBody))
                .withEffect(RuleEffect.ALLOW)
                .withPriority(10)
                .withFinalRule(false)
                .withAndFilterString("dataDomain.tenantId:${typoVar}")
                .build();

        // Bug 2: conflicting non-final rule overwritten by higher priority number on same header
        SecurityURIBody wildBody = new SecurityURIBody.Builder()
                .withRealm("*").withOrgRefName("*").withAccountNumber("*")
                .withTenantId("*").withOwnerId("*").withDataSegment("*").withResourceId("*")
                .build();
        Rule laterOverwrite = new Rule.Builder()
                .withName("later-deny")
                .withSecurityURI(new SecurityURI(new SecurityURIHeader("reviewer", "sales", "order", "NONEXISTENT"), wildBody))
                .withEffect(RuleEffect.DENY)
                .withPriority(20)
                .withFinalRule(false)
                .build();

        broken.setRules(List.of(badBodyRule, laterOverwrite));

        Map<String, Map<String, List<String>>> vocab = Map.of("sales", Map.of("order", List.of("LIST", "VIEW")));
        List<PolicyLinter.LintIssue> issues = PolicyLinter.lint(broken, vocab);

        assertTrue(issues.stream().anyMatch(i -> "BODY_TEMPLATE_VARIABLE".equals(i.code())));
        assertTrue(issues.stream().anyMatch(i -> "UNKNOWN_ACTION".equals(i.code())));
        assertTrue(issues.stream().anyMatch(i -> "UNKNOWN_FILTER_VARIABLE".equals(i.code())));
        assertTrue(issues.stream().anyMatch(i -> "NON_FINAL_PRIORITY_OVERWRITE".equals(i.code())));
        assertFalse(issues.isEmpty());
    }

    @Test
    void permissionExprSupportsStringShorthandAndDenyPageAffordanceDoesNotDenyEntry() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        String pageJson = """
                {
                  "id": "invoices.approval",
                  "route": "/invoices/approval",
                  "entry": { "allOf": ["billing/invoice/LIST", { "area": "billing", "domain": "vendor", "action": "VIEW" }] },
                  "affordances": {
                    "approveInvoice": "billing/invoice/APPROVE",
                    "deleteInvoice": "billing/invoice/DELETE"
                  }
                }
                """;
        PageIntention page = mapper.readValue(pageJson, PageIntention.class);
        assertEquals(2, page.getEntry().referencedActions().size());
        assertEquals("billing/invoice/DELETE", page.getAffordances().get("deleteInvoice").toActionRef().canonicalString());

        // Denying a page affordance must ONLY emit DENY for that affordance, NOT entry
        PolicyIntent intent = new PolicyIntent();
        intent.setPrincipalId("invoice-approver");
        PolicyIntent.Grant denyDelete = new PolicyIntent.Grant();
        denyDelete.setTier(PolicyIntent.PolicyTier.HARD_DENY);
        denyDelete.setEffect(RuleEffect.DENY);
        denyDelete.setScope(PolicyIntent.ScopePreset.GLOBAL);
        denyDelete.setPages(List.of("invoices.approval:deleteInvoice"));
        intent.setGrants(List.of(denyDelete));

        Policy compiled = PolicyIntentCompiler.compile(intent, List.of(page));
        assertEquals(1, compiled.getRules().size());
        assertEquals("delete", compiled.getRules().get(0).getSecurityURI().getHeader().getAction());
    }
}
