package com.e2eq.framework.mcp;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.security.page.PageIntention;
import com.e2eq.framework.model.security.page.PermissionExpr;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.SecurityContext;
import com.e2eq.framework.rest.security.PageIntentionRegistry;
import com.e2eq.framework.security.runtime.RuleContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpSecurityToolsTest {

    private ObjectMapper mapper;
    private RuleContext ruleContext;
    private PageIntentionRegistry registry;
    private McpSecurityTools tools;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();
        ruleContext = new RuleContext();
        ruleContext.clear();
        registry = new PageIntentionRegistry();

        PageIntention reviewPage = PageIntention.builder("orders.review", "/orders/review")
                .displayName("Order Review")
                .entry(PermissionExpr.allOf(
                        PermissionExpr.parse("sales/order/LIST"),
                        PermissionExpr.parse("sales/customer/VIEW")))
                .affordance("approveOrder", "sales/order/APPROVE")
                .build();
        registry.register(reviewPage);

        tools = new McpSecurityTools();
        tools.ruleContext = ruleContext;
        tools.pageIntentionRegistry = registry;
        tools.objectMapper = mapper;

        DataDomain dd = new DataDomain("acme", "a1", "acme-tenant", 0, "alice@acme.com");
        PrincipalContext pc = new PrincipalContext.Builder()
                .withDefaultRealm("test-realm")
                .withApplicationId("orders-app")
                .withDataDomain(dd)
                .withUserId("alice@acme.com")
                .withRoles(new String[]{"order-reviewer"})
                .withScope("api")
                .build();
        SecurityContext.setPrincipalContext(pc);
    }

    @AfterEach
    void tearDown() {
        SecurityContext.clear();
    }

    @Test
    void agentCanDiscoverPolyglotVocabEvaluatePageGapsCompileIntentAndVerifyAccess() throws Exception {
        String rustOpenApi = """
                {
                  "openapi": "3.1.0",
                  "paths": {
                    "/orders": {
                      "get": { "operationId": "listOrders", "x-quantum-permission": "sales/order/LIST" }
                    },
                    "/orders/{id}/approve": {
                      "post": { "operationId": "approveOrder", "x-quantum-permission": "sales/order/APPROVE" }
                    },
                    "/customers/{id}": {
                      "get": { "operationId": "viewCustomer", "x-quantum-permission": "sales/customer/VIEW" }
                    }
                  }
                }
                """;

        // 1) Agent discovers vocabulary + registered pages
        JsonNode vocabResp = mapper.readTree(tools.security_vocabulary("sales", null, rustOpenApi));
        assertEquals(2, vocabResp.path("vocabulary").path("sales").path("order").size());
        assertEquals("orders.review", vocabResp.path("pages").get(0).path("id").asText());

        // 2) Agent evaluates page before policy exists -> sees exact missing permissions + suggestedMinimalGrant
        JsonNode evalBefore = mapper.readTree(tools.security_evaluate_page("orders.review", null, true, null));
        assertFalse(evalBefore.get(0).path("accessible").asBoolean());
        assertEquals(2, evalBefore.get(0).path("missingEntryPermissions").size());
        assertFalse(evalBefore.get(0).path("suggestedMinimalGrant").isMissingNode());

        // 3) Agent dry-runs an unsaved PolicyIntent directly against security_evaluate_page without mutating live RuleContext
        String intentJson = """
                {
                  "principalId": "order-reviewer",
                  "grants": [
                    {
                      "name": "orders-review-access",
                      "tier": "APP_SPECIFIC",
                      "scope": "SAME_TENANT",
                      "pages": ["orders.review:approveOrder"]
                    }
                  ]
                }
                """;
        JsonNode dryRun = mapper.readTree(tools.security_evaluate_page("orders.review", null, true, intentJson));
        assertTrue(dryRun.get(0).path("accessible").asBoolean(), "Dry-run simulation should unlock the page");
        assertTrue(dryRun.get(0).path("affordances").path("approveOrder").path("allowed").asBoolean());

        // 4) Agent compiles the PolicyIntent and lints against the Rust OpenAPI spec
        JsonNode compiledResp = mapper.readTree(tools.security_compile_intent(intentJson, null, rustOpenApi));
        assertTrue(compiledResp.path("valid").asBoolean(), "Compiled intent must lint cleanly");

        // Load compiled rules into RuleContext
        Policy compiled = mapper.treeToValue(compiledResp.path("policy"), Policy.class);
        for (Rule r : compiled.getRules()) {
            ruleContext.addRule(r.getSecurityURI().getHeader(), r);
        }

        // 5) Agent re-evaluates page & checks action -> now ALLOWED with tenant filter
        JsonNode evalAfter = mapper.readTree(tools.security_evaluate_page("orders.review", null, true, null));
        assertTrue(evalAfter.get(0).path("accessible").asBoolean());
        assertTrue(evalAfter.get(0).path("affordances").path("approveOrder").path("allowed").asBoolean());

        JsonNode checkResp = mapper.readTree(tools.security_check("sales", "order", "APPROVE", null, null));
        assertEquals("ALLOW", checkResp.path("decision").asText());
        assertEquals(1, checkResp.path("filterConstraints").size());
    }
}
