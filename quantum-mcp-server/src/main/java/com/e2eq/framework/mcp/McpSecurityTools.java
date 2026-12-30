package com.e2eq.framework.mcp;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.intent.OpenApiVocabularyReader;
import com.e2eq.framework.model.security.intent.PolicyIntent;
import com.e2eq.framework.model.security.intent.PolicyIntentCompiler;
import com.e2eq.framework.model.security.intent.PolicyLinter;
import com.e2eq.framework.model.security.page.PageIntention;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.SecurityCheckResponse;
import com.e2eq.framework.model.securityrules.SecurityContext;
import com.e2eq.framework.rest.security.PageIntentionRegistry;
import com.e2eq.framework.rest.security.RuntimeVocabularyDiscovery;
import com.e2eq.framework.security.runtime.PageIntentionEvaluator;
import com.e2eq.framework.security.runtime.RuleContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Native MCP tools exposing Quantum's runtime security vocabulary, permission explanation,
 * PageIntention gap analysis, PolicyIntent compiler, and static policy linter directly to AI agents.
 *
 * <p>Designed specifically for top-down UI-first workflows: an agent can discover live API
 * permissions (from Java runtime annotations or any polyglot OpenAPI spec with
 * {@code x-quantum-permission}), evaluate a {@link PageIntention}, see exact missing permissions
 * and a suggested minimal grant, compile a {@link PolicyIntent} with named scopes &amp; semantic
 * tiers, and lint the result before persisting anything.
 */
@Authenticated
public class McpSecurityTools {

    @Inject
    RuleContext ruleContext;

    @Inject
    PageIntentionRegistry pageIntentionRegistry;

    @Inject
    ObjectMapper objectMapper;

    @Tool(description = "Discover the live runtime functional vocabulary (area -> functionalDomain -> actions), "
            + "REST endpoint permission bindings, and registered UI PageIntentions. "
            + "Optionally supply openApiJson from a Python/Rust/Go/Node API with x-quantum-permission extensions "
            + "to inspect a non-Java backend's vocabulary.")
    public String security_vocabulary(
            @ToolArg(description = "Optional functional area filter (case-insensitive).", required = false) String area,
            @ToolArg(description = "Optional functional domain filter (case-insensitive).", required = false) String domain,
            @ToolArg(description = "Optional OpenAPI JSON document containing x-quantum-permission / x-quantum-vocabulary.", required = false) String openApiJson) {
        try {
            Map<String, Map<String, List<String>>> vocab;
            Object endpoints;
            if (openApiJson != null && !openApiJson.isBlank()) {
                OpenApiVocabularyReader.OpenApiVocabulary parsed = OpenApiVocabularyReader.readJson(openApiJson);
                vocab = filterVocabulary(parsed.vocabulary(), area, domain);
                endpoints = parsed.endpoints();
            } else {
                RuntimeVocabularyDiscovery.DiscoveredVocabulary discovered =
                        RuntimeVocabularyDiscovery.discover(RuntimeVocabularyDiscovery.discoverCdiResourceClasses());
                vocab = filterVocabulary(discovered.vocabulary(), area, domain);
                endpoints = discovered.endpoints();
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("vocabulary", vocab);
            result.put("endpoints", endpoints);
            result.put("pages", pageIntentionRegistry == null ? List.of() : pageIntentionRegistry.all());
            return toJson(result);
        } catch (Exception e) {
            return errorJson("VocabularyDiscoveryError", e.getMessage());
        }
    }

    @Tool(description = "Check whether the authenticated principal is allowed to perform (area, functionalDomain, action), "
            + "returning the winning rule, priority, decisionScope (EXACT|SCOPED|DEFAULT), row filter constraints, and excludedFields.")
    public String security_check(
            @ToolArg(description = "Functional area (e.g. 'sales', 'system', 'integration').") String area,
            @ToolArg(description = "Functional domain (e.g. 'order', 'permission', 'query').") String functionalDomain,
            @ToolArg(description = "Functional action (e.g. 'LIST', 'VIEW', 'CREATE', 'UPDATE', 'DELETE', 'APPROVE').") String action,
            @ToolArg(description = "Optional tenantId override for DataDomain resource context.", required = false) String tenantId,
            @ToolArg(description = "Optional resource ownerId override.", required = false) String ownerId) {
        try {
            PrincipalContext pc = SecurityContext.getPrincipalContext().orElse(null);
            if (pc == null) {
                return errorJson("Unauthenticated", "PrincipalContext is not available in this MCP call.");
            }
            DataDomain baseDd = pc.getDataDomain();
            DataDomain effectiveDd = baseDd == null
                    ? new DataDomain("default", "0000000000", blankOr(tenantId, "default"), 0, blankOr(ownerId, pc.getUserId()))
                    : new DataDomain(
                            baseDd.getOrgRefName(),
                            baseDd.getAccountNum(),
                            blankOr(tenantId, baseDd.getTenantId()),
                            baseDd.getDataSegment(),
                            blankOr(ownerId, baseDd.getOwnerId()));
            ResourceContext rc = new ResourceContext.Builder()
                    .withRealm(pc.getDefaultRealm())
                    .withApplicationId(pc.getApplicationId())
                    .withArea(area)
                    .withFunctionalDomain(functionalDomain)
                    .withAction(action)
                    .withOwnerId(effectiveDd.getOwnerId())
                    .withDataDomain(effectiveDd)
                    .build();

            SecurityCheckResponse resp = ruleContext.checkRules(pc, rc);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("permission", area + "/" + functionalDomain + "/" + action);
            out.put("decision", resp.getDecision() != null ? resp.getDecision()
                    : (resp.getFinalEffect() != null ? resp.getFinalEffect().name() : RuleEffect.DENY.name()));
            out.put("decisionScope", resp.getDecisionScope());
            out.put("winningRuleName", resp.getWinningRuleName());
            out.put("winningRulePriority", resp.getWinningRulePriority());
            out.put("winningRuleFinal", resp.getWinningRuleFinal());
            out.put("filterConstraints", resp.getFilterConstraints() == null ? List.of() : resp.getFilterConstraints());
            out.put("excludedFields", resp.getExcludedFields() == null ? List.of() : resp.getExcludedFields());
            return toJson(out);
        } catch (Exception e) {
            return errorJson("SecurityCheckError", e.getMessage());
        }
    }

    @Tool(description = "Evaluate one or more UI PageIntentions for the authenticated principal—either by registered pageId "
            + "or by passing an ad-hoc PageIntention JSON (for top-down UI-first design). "
            + "Optionally supply simulateIntentJson (an unsaved PolicyIntent) to dry-run against an isolated in-memory RuleContext "
            + "without mutating live policies. Returns accessible, decisionScope (EXACT|SCOPED|MIXED_DATA_DOMAIN|DENY), "
            + "matchedDataDomains, per-affordance decisions (including rowBound/rowAction for mixed-DataDomain collections), "
            + "excludedFields, excludedFieldsByDomain, missingEntryPermissions, and suggestedMinimalGrant.")
    public String security_evaluate_page(
            @ToolArg(description = "Optional registered PageIntention id (e.g. 'orders.review'). Omit to evaluate all registered pages unless pageIntentionJson is given.", required = false) String pageId,
            @ToolArg(description = "Optional ad-hoc PageIntention JSON object to evaluate before registering it.", required = false) String pageIntentionJson,
            @ToolArg(description = "Include missingPermissions, per-action traces, and suggestedMinimalGrant (default true).", required = false, defaultValue = "true") Boolean includeDiagnostics,
            @ToolArg(description = "Optional unsaved PolicyIntent JSON to dry-run in an isolated in-memory RuleContext.", required = false) String simulateIntentJson) {
        try {
            PrincipalContext pc = SecurityContext.getPrincipalContext().orElse(null);
            if (pc == null) {
                return errorJson("Unauthenticated", "PrincipalContext is not available in this MCP call.");
            }
            boolean diag = includeDiagnostics == null || includeDiagnostics;
            List<PageIntention> targets = new ArrayList<>();
            if (pageIntentionJson != null && !pageIntentionJson.isBlank()) {
                targets.add(mapper().readValue(pageIntentionJson, PageIntention.class));
            } else if (pageId != null && !pageId.isBlank()) {
                if (pageIntentionRegistry == null) {
                    return errorJson("PageNotFound", "No PageIntentionRegistry available.");
                }
                PageIntention found = pageIntentionRegistry.findById(pageId).orElse(null);
                if (found == null) {
                    return errorJson("PageNotFound", "Unknown PageIntention id: " + pageId);
                }
                targets.add(found);
            } else if (pageIntentionRegistry != null) {
                targets.addAll(pageIntentionRegistry.all());
            }

            RuleContext evalContext = ruleContext;
            if (simulateIntentJson != null && !simulateIntentJson.isBlank()) {
                PolicyIntent simIntent = mapper().readValue(simulateIntentJson, PolicyIntent.class);
                List<PageIntention> allPages = new ArrayList<>(targets);
                if (pageIntentionRegistry != null) {
                    allPages.addAll(pageIntentionRegistry.all());
                }
                Policy compiled = PolicyIntentCompiler.compile(simIntent, allPages);
                RuleContext isolated = new RuleContext();
                isolated.clear();
                for (com.e2eq.framework.model.security.Rule r : compiled.getRules()) {
                    isolated.addRule(r.getSecurityURI().getHeader(), r);
                }
                evalContext = isolated;
            }

            List<PageIntentionEvaluator.PageEvaluationResult> results =
                    PageIntentionEvaluator.evaluateAll(evalContext, pc, targets, diag);
            return toJson(results);
        } catch (Exception e) {
            return errorJson("PageEvaluateError", e.getMessage());
        }
    }

    @Tool(description = "Compile a high-level PolicyIntent JSON (using ScopePreset, PolicyTier, action presets, and page bundles) "
            + "into standard Quantum Policy/Rule JSON and automatically lint it against the live or OpenAPI vocabulary.")
    public String security_compile_intent(
            @ToolArg(description = "PolicyIntent JSON object (principalId, grants with tier, scope, allow, and/or pages).") String intentJson,
            @ToolArg(description = "Optional JSON array of ad-hoc PageIntention definitions to resolve page bundles.", required = false) String pagesJson,
            @ToolArg(description = "Optional OpenAPI JSON document for polyglot vocabulary validation.", required = false) String openApiJson) {
        try {
            PolicyIntent intent = mapper().readValue(intentJson, PolicyIntent.class);
            List<PageIntention> pages = new ArrayList<>();
            if (pageIntentionRegistry != null) {
                pages.addAll(pageIntentionRegistry.all());
            }
            if (pagesJson != null && !pagesJson.isBlank()) {
                pages.addAll(Arrays.asList(mapper().readValue(pagesJson, PageIntention[].class)));
            }
            Policy compiled = PolicyIntentCompiler.compile(intent, pages);
            Map<String, Map<String, List<String>>> vocab = resolveVocabulary(openApiJson);
            List<PolicyLinter.LintIssue> issues = PolicyLinter.lint(compiled, vocab);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("policy", compiled);
            out.put("lintIssues", issues);
            out.put("valid", issues.stream().noneMatch(i -> i.severity() == PolicyLinter.Severity.ERROR));
            return toJson(out);
        } catch (Exception e) {
            return errorJson("IntentCompileError", e.getMessage());
        }
    }

    @Tool(description = "Lint a raw Quantum Policy JSON for common mistakes: ${...} template variables in securityURI.body, "
            + "unknown filter variables, undeclared area/domain/action triples, wildcard */*/* grants on non-platform roles, "
            + "and priority/finalRule shadowing bugs.")
    public String security_lint_policy(
            @ToolArg(description = "Quantum Policy JSON object to validate.") String policyJson,
            @ToolArg(description = "Optional OpenAPI JSON document for polyglot vocabulary validation.", required = false) String openApiJson) {
        try {
            Policy policy = mapper().readValue(policyJson, Policy.class);
            Map<String, Map<String, List<String>>> vocab = resolveVocabulary(openApiJson);
            List<PolicyLinter.LintIssue> issues = PolicyLinter.lint(policy, vocab);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("valid", issues.stream().noneMatch(i -> i.severity() == PolicyLinter.Severity.ERROR));
            out.put("issueCount", issues.size());
            out.put("issues", issues);
            return toJson(out);
        } catch (Exception e) {
            return errorJson("PolicyLintError", e.getMessage());
        }
    }

    private Map<String, Map<String, List<String>>> resolveVocabulary(String openApiJson) {
        if (openApiJson != null && !openApiJson.isBlank()) {
            return OpenApiVocabularyReader.readJson(openApiJson).vocabulary();
        }
        return RuntimeVocabularyDiscovery.discover(RuntimeVocabularyDiscovery.discoverCdiResourceClasses()).vocabulary();
    }

    private static Map<String, Map<String, List<String>>> filterVocabulary(
            Map<String, Map<String, List<String>>> vocab, String areaFilter, String domainFilter) {
        Map<String, Map<String, List<String>>> out = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, Map<String, List<String>>> areaEntry : vocab.entrySet()) {
            if (areaFilter != null && !areaFilter.isBlank()
                    && !areaEntry.getKey().equalsIgnoreCase(areaFilter.trim())) {
                continue;
            }
            Map<String, List<String>> doms = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (Map.Entry<String, List<String>> domEntry : areaEntry.getValue().entrySet()) {
                if (domainFilter != null && !domainFilter.isBlank()
                        && !domEntry.getKey().equalsIgnoreCase(domainFilter.trim())) {
                    continue;
                }
                doms.put(domEntry.getKey(), domEntry.getValue());
            }
            if (!doms.isEmpty()) {
                out.put(areaEntry.getKey(), doms);
            }
        }
        return out;
    }

    private ObjectMapper mapper() {
        return objectMapper != null ? objectMapper : new ObjectMapper();
    }

    private String toJson(Object value) throws Exception {
        return mapper().writeValueAsString(value);
    }

    private String errorJson(String code, String message) {
        try {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", code);
            err.put("message", message);
            return toJson(err);
        } catch (Exception ignored) {
            return "{\"error\":\"" + code + "\"}";
        }
    }

    private static String blankOr(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }
}
