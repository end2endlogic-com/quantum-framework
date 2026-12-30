package com.e2eq.framework.security.runtime;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.security.DataDomainPolicy;
import com.e2eq.framework.model.security.DataDomainPolicyEntry;
import com.e2eq.framework.model.security.intent.PolicyIntent;
import com.e2eq.framework.model.security.page.PageIntention;
import com.e2eq.framework.model.security.page.PermissionExpr;
import com.e2eq.framework.model.securityrules.PrincipalContext;
import com.e2eq.framework.model.securityrules.ResourceContext;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.RuleIndexSnapshot;
import com.e2eq.framework.model.securityrules.SecurityCheckResponse;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Evaluates {@link PageIntention} contracts against Quantum's {@link RuleContext}, accounting for
 * Quantum's mixed-{@code DataDomain} model.
 *
 * <p>Under {@link PageIntention.DataDomainMode#ANY_ACCESSIBLE_DOMAIN} (the default for list/browse
 * pages), page entry asks: <em>"Does this principal have ALLOW on at least one accessible
 * {@code DataDomain}?"</em> It checks the principal's active {@code DataDomain}, any supplied
 * candidate {@code DataDomain}s, and every scope exported in {@link RuleIndexSnapshot}—so a user
 * who can view rows in a shared/secondary DataDomain can still enter the page even when their own
 * default DataDomain is denied. Per-row buttons inside mixed collections bind to
 * {@code row.actionList} ({@code UIActionList} from {@code repo.fillUIActions}).
 */
public final class PageIntentionEvaluator {

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record ActionDecision(
            String permission,
            String effect,
            String decisionScope,
            String winningRuleName,
            Integer winningRulePriority,
            Boolean winningRuleFinal,
            List<String> filters,
            List<String> excludedFields,
            List<String> matchedDataDomains) {
        public boolean allowed() {
            return "ALLOW".equalsIgnoreCase(effect);
        }
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record AffordanceDecision(
            boolean allowed,
            String decisionScope,
            boolean rowBound,
            String rowAction,
            List<String> matchedDataDomains,
            List<String> missingPermissions) {
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record PageEvaluationResult(
            String pageId,
            String route,
            String displayName,
            String menuGroup,
            String icon,
            boolean accessible,
            String decisionScope,
            PageIntention.DataDomainMode dataDomainMode,
            List<String> matchedDataDomains,
            Map<String, AffordanceDecision> affordances,
            List<String> excludedFields,
            Map<String, List<String>> excludedFieldsByDomain,
            List<String> missingEntryPermissions,
            Map<String, ActionDecision> actionDecisions,
            PolicyIntent.Grant suggestedMinimalGrant) {
    }

    private PageIntentionEvaluator() {
    }

    public static PageEvaluationResult evaluate(
            RuleContext ruleContext,
            PrincipalContext principalContext,
            PageIntention page,
            boolean includeDiagnostics) {
        return evaluate(ruleContext, principalContext, page, List.of(), includeDiagnostics);
    }

    public static PageEvaluationResult evaluate(
            RuleContext ruleContext,
            PrincipalContext principalContext,
            PageIntention page,
            Collection<DataDomain> candidateDataDomains,
            boolean includeDiagnostics) {
        Objects.requireNonNull(ruleContext, "ruleContext");
        Objects.requireNonNull(principalContext, "principalContext");
        Objects.requireNonNull(page, "page");
        return evaluateAll(ruleContext, principalContext, List.of(page), candidateDataDomains, includeDiagnostics).get(0);
    }

    public static List<PageEvaluationResult> evaluateAll(
            RuleContext ruleContext,
            PrincipalContext principalContext,
            Collection<PageIntention> pages,
            boolean includeDiagnostics) {
        return evaluateAll(ruleContext, principalContext, pages, List.of(), includeDiagnostics);
    }

    public static List<PageEvaluationResult> evaluateAll(
            RuleContext ruleContext,
            PrincipalContext principalContext,
            Collection<PageIntention> pages,
            Collection<DataDomain> candidateDataDomains,
            boolean includeDiagnostics) {
        Objects.requireNonNull(ruleContext, "ruleContext");
        Objects.requireNonNull(principalContext, "principalContext");
        if (pages == null || pages.isEmpty()) {
            return List.of();
        }

        // Export the identity's scoped matrix once so ANY_ACCESSIBLE_DOMAIN can discover ALLOW
        // rules targeting non-default DataDomains (e.g., shared orgs or system-owned catalogs).
        RuleIndexSnapshot snapshot = exportSnapshotSafely(ruleContext, principalContext);
        List<DataDomain> effectiveCandidates = mergeCandidateDataDomains(principalContext, candidateDataDomains);

        // Separate caches by DataDomainMode so ACTIVE_DATA_DOMAIN and ANY_ACCESSIBLE_DOMAIN never collide.
        Map<String, ActionDecision> activeMemo = new LinkedHashMap<>();
        Map<String, ActionDecision> anyDomainMemo = new LinkedHashMap<>();
        List<PageEvaluationResult> results = new ArrayList<>();

        for (PageIntention page : pages) {
            if (page == null) {
                continue;
            }
            PageIntention.DataDomainMode mode = page.getDataDomainMode();
            Map<String, ActionDecision> memo =
                    mode == PageIntention.DataDomainMode.ACTIVE_DATA_DOMAIN ? activeMemo : anyDomainMemo;

            for (PermissionExpr.ActionRef ref : page.allReferencedPermissions()) {
                memo.computeIfAbsent(ref.key(), k -> checkAction(
                        ruleContext, principalContext, ref, mode, effectiveCandidates, snapshot));
            }

            boolean contextOk = matchesContextScope(page.getContextScope(), principalContext);
            PermissionExpr entry = page.getEntry();
            boolean entryAllowed = contextOk && entry != null && entry.evaluate(ref -> isAllowed(memo, ref));

            List<PermissionExpr.ActionRef> missingEntryRefs = (!contextOk || entry == null)
                    ? (entry == null ? List.of() : entry.referencedActions())
                    : entry.missingFor(ref -> isAllowed(memo, ref));

            String pageScope = computeScope(entryAllowed, entry, memo);
            List<String> pageMatchedDomains = collectMatchedDomains(entry, memo);

            Map<String, String> rowAffordances = page.getRowAffordances();
            Map<String, AffordanceDecision> affordanceResults = new LinkedHashMap<>();
            for (Map.Entry<String, PermissionExpr> aff : page.getAffordances().entrySet()) {
                PermissionExpr expr = aff.getValue();
                boolean affAllowed = contextOk && expr != null && expr.evaluate(ref -> isAllowed(memo, ref));
                List<String> affMissing = includeDiagnostics && !affAllowed && expr != null
                        ? expr.missingFor(ref -> isAllowed(memo, ref)).stream()
                                .map(PermissionExpr.ActionRef::canonicalString)
                                .toList()
                        : List.of();
                String rowAction = rowAffordances.get(aff.getKey());
                affordanceResults.put(aff.getKey(), new AffordanceDecision(
                        affAllowed,
                        computeScope(affAllowed, expr, memo),
                        rowAction != null && !rowAction.isBlank(),
                        rowAction,
                        collectMatchedDomains(expr, memo),
                        affMissing));
            }

            Set<String> excludedFields = new LinkedHashSet<>();
            Map<String, Set<String>> excludedByDomainSet = new LinkedHashMap<>();
            Map<String, ActionDecision> pageActionDecisions = includeDiagnostics ? new LinkedHashMap<>() : null;
            for (PermissionExpr.ActionRef ref : page.allReferencedPermissions()) {
                ActionDecision decision = memo.get(ref.key());
                if (decision != null) {
                    if (decision.allowed() && decision.excludedFields() != null && !decision.excludedFields().isEmpty()) {
                        excludedFields.addAll(decision.excludedFields());
                        String domainKey = ref.area() + "/" + ref.functionalDomain();
                        excludedByDomainSet.computeIfAbsent(domainKey, k -> new LinkedHashSet<>())
                                .addAll(decision.excludedFields());
                    }
                    if (includeDiagnostics) {
                        pageActionDecisions.put(ref.canonicalString(), decision);
                    }
                }
            }
            Map<String, List<String>> excludedByDomain = new LinkedHashMap<>();
            excludedByDomainSet.forEach((k, v) -> excludedByDomain.put(k, List.copyOf(v)));

            List<String> missingEntryStrings = includeDiagnostics
                    ? missingEntryRefs.stream().map(PermissionExpr.ActionRef::canonicalString).toList()
                    : List.of();

            PolicyIntent.Grant suggested = (includeDiagnostics && !entryAllowed && !missingEntryRefs.isEmpty())
                    ? buildSuggestedGrant(page, missingEntryRefs)
                    : null;

            results.add(new PageEvaluationResult(
                    page.getId(),
                    page.getRoute(),
                    page.getDisplayName(),
                    page.getMenuGroup(),
                    page.getIcon(),
                    entryAllowed,
                    pageScope,
                    mode,
                    pageMatchedDomains,
                    affordanceResults,
                    List.copyOf(excludedFields),
                    excludedByDomain,
                    missingEntryStrings,
                    pageActionDecisions,
                    suggested));
        }

        return List.copyOf(results);
    }

    private static ActionDecision checkAction(
            RuleContext ruleContext,
            PrincipalContext principalContext,
            PermissionExpr.ActionRef ref,
            PageIntention.DataDomainMode mode,
            Collection<DataDomain> candidateDataDomains,
            RuleIndexSnapshot snapshot) {

        DataDomain activeDd = principalContext.getDataDomain();
        SecurityCheckResponse activeResp = checkOnDataDomain(ruleContext, principalContext, ref, activeDd);
        String activeEffect = effectOf(activeResp);
        boolean activeAllowed = "ALLOW".equalsIgnoreCase(activeEffect);

        Set<String> matchedDomains = new LinkedHashSet<>();
        List<String> filters = new ArrayList<>();
        Set<String> excluded = new LinkedHashSet<>();

        if (activeAllowed) {
            matchedDomains.add(scopeKey(activeDd));
            collectFilters(activeResp, filters);
            if (activeResp.getExcludedFields() != null) {
                excluded.addAll(activeResp.getExcludedFields());
            }
        }

        String winningRuleName = activeResp.getWinningRuleName();
        Integer winningPriority = activeResp.getWinningRulePriority();
        Boolean winningFinal = activeResp.getWinningRuleFinal();
        boolean allowedViaAlternateDomain = false;
        boolean variedAcrossDomains = false;

        if (mode == PageIntention.DataDomainMode.ANY_ACCESSIBLE_DOMAIN) {
            // 1) Check any explicitly supplied candidate DataDomains (e.g., shared orgs / multi-tenant memberships).
            if (candidateDataDomains != null) {
                for (DataDomain candidate : candidateDataDomains) {
                    if (candidate == null) continue;
                    String candKey = scopeKey(candidate);
                    if (activeDd != null && candKey.equals(scopeKey(activeDd))) continue;
                    SecurityCheckResponse candResp = checkOnDataDomain(ruleContext, principalContext, ref, candidate);
                    boolean candAllowed = "ALLOW".equalsIgnoreCase(effectOf(candResp));
                    if (candAllowed) {
                        matchedDomains.add(candKey);
                        collectFilters(candResp, filters);
                        if (candResp.getExcludedFields() != null) {
                            excluded.addAll(candResp.getExcludedFields());
                        }
                        if (!activeAllowed) {
                            allowedViaAlternateDomain = true;
                            winningRuleName = candResp.getWinningRuleName();
                            winningPriority = candResp.getWinningRulePriority();
                            winningFinal = candResp.getWinningRuleFinal();
                        }
                    } else if (activeAllowed) {
                        variedAcrossDomains = true;
                    }
                }
            }

            // 2) Scan scopes and ALLOW rule bodies present in the identity's RuleIndexSnapshot so
            //    body-scoped rules (e.g., owner=system@system.com or org=partner-shared) are
            //    discovered automatically and verified authoritatively through RuleContext.
            if (snapshot != null && snapshot.getScopes() != null) {
                for (Map.Entry<String, RuleIndexSnapshot.ScopedMatrix> entry : snapshot.getScopes().entrySet()) {
                    String sKey = entry.getKey();
                    RuleIndexSnapshot.ScopedMatrix sm = entry.getValue();
                    if (sm == null || sm.getMatrix() == null) continue;
                    RuleIndexSnapshot.Outcome out = lookupInMatrix(sm.getMatrix(), ref.area(), ref.functionalDomain(), ref.action());
                    if (out != null && "ALLOW".equalsIgnoreCase(out.getEffect())) {
                        matchedDomains.add(sKey);
                        if (!activeAllowed) {
                            allowedViaAlternateDomain = true;
                            if (winningRuleName == null) {
                                winningRuleName = out.getRule();
                                winningPriority = out.getPriority();
                                winningFinal = out.isFinalRule();
                            }
                        }
                    }
                }
            }
            if (snapshot != null && snapshot.getRules() != null) {
                Set<String> checkedScopeKeys = new LinkedHashSet<>(matchedDomains);
                if (activeDd != null) {
                    checkedScopeKeys.add(scopeKey(activeDd));
                }
                for (RuleIndexSnapshot.RuleEntry ruleEntry : snapshot.getRules()) {
                    if (ruleEntry == null || !"ALLOW".equalsIgnoreCase(ruleEntry.getEffect())) continue;
                    DataDomain probe = probeDataDomainFromRule(ruleEntry.getUri(), ref, activeDd);
                    if (probe == null) continue;
                    String probeKey = scopeKey(probe);
                    if (!checkedScopeKeys.add(probeKey)) continue;
                    SecurityCheckResponse probeResp = checkOnDataDomain(ruleContext, principalContext, ref, probe);
                    if ("ALLOW".equalsIgnoreCase(effectOf(probeResp))) {
                        matchedDomains.add(probeKey);
                        collectFilters(probeResp, filters);
                        if (probeResp.getExcludedFields() != null) {
                            excluded.addAll(probeResp.getExcludedFields());
                        }
                        if (!activeAllowed) {
                            allowedViaAlternateDomain = true;
                            winningRuleName = probeResp.getWinningRuleName();
                            winningPriority = probeResp.getWinningRulePriority();
                            winningFinal = probeResp.getWinningRuleFinal();
                        }
                    } else if (activeAllowed) {
                        variedAcrossDomains = true;
                    }
                }
            }
        }

        boolean finalAllowed = activeAllowed || allowedViaAlternateDomain;
        String finalEffect = finalAllowed ? RuleEffect.ALLOW.name() : RuleEffect.DENY.name();
        String decisionScope;
        if (!finalAllowed) {
            decisionScope = activeResp.getDecisionScope() != null ? activeResp.getDecisionScope() : "DEFAULT";
        } else if (allowedViaAlternateDomain || variedAcrossDomains) {
            decisionScope = "MIXED_DATA_DOMAIN";
        } else if (!filters.isEmpty() || "SCOPED".equalsIgnoreCase(activeResp.getDecisionScope())) {
            decisionScope = "SCOPED";
        } else {
            decisionScope = activeResp.getDecisionScope() != null ? activeResp.getDecisionScope() : "EXACT";
        }

        return new ActionDecision(
                ref.canonicalString(),
                finalEffect,
                decisionScope,
                winningRuleName,
                winningPriority,
                winningFinal,
                List.copyOf(filters),
                List.copyOf(excluded),
                List.copyOf(matchedDomains));
    }

    private static SecurityCheckResponse checkOnDataDomain(
            RuleContext ruleContext,
            PrincipalContext principalContext,
            PermissionExpr.ActionRef ref,
            DataDomain dd) {
        PrincipalContext effectivePc = principalContext;
        if (dd != null && !dd.equals(principalContext.getDataDomain())) {
            effectivePc = new PrincipalContext.Builder()
                    .withDefaultRealm(principalContext.getDefaultRealm())
                    .withApplicationId(principalContext.getApplicationId())
                    .withDataDomain(dd)
                    .withUserId(principalContext.getUserId())
                    .withRoles(principalContext.getRoles())
                    .withScope(principalContext.getScope())
                    .withDataDomainPolicy(principalContext.getDataDomainPolicy())
                    .build();
        }
        ResourceContext rc = new ResourceContext.Builder()
                .withRealm(effectivePc.getDefaultRealm())
                .withApplicationId(effectivePc.getApplicationId())
                .withArea(ref.area())
                .withFunctionalDomain(ref.functionalDomain())
                .withAction(ref.action())
                .withOwnerId(dd != null && dd.getOwnerId() != null ? dd.getOwnerId() : effectivePc.getUserId())
                .withDataDomain(dd)
                .build();
        return ruleContext.checkRules(effectivePc, rc);
    }

    private static List<DataDomain> mergeCandidateDataDomains(
            PrincipalContext pc, Collection<DataDomain> explicitCandidates) {
        List<DataDomain> merged = new ArrayList<>();
        if (explicitCandidates != null) {
            for (DataDomain dd : explicitCandidates) {
                if (dd != null) merged.add(dd);
            }
        }
        // Harvest any DataDomains configured via PrincipalContext's DataDomainPolicy
        // (e.g., FIXED / custom-resolved DataDomain vectors for specific domains or facets).
        DataDomainPolicy ddPolicy = pc.getDataDomainPolicy();
        if (ddPolicy != null && ddPolicy.getPolicyEntries() != null) {
            for (DataDomainPolicyEntry entry : ddPolicy.getPolicyEntries().values()) {
                if (entry != null && entry.getDataDomains() != null) {
                    for (DataDomain dd : entry.getDataDomains()) {
                        if (dd != null) merged.add(dd);
                    }
                }
            }
        }
        return merged;
    }

    private static RuleIndexSnapshot exportSnapshotSafely(RuleContext ruleContext, PrincipalContext pc) {
        try {
            Set<String> identities = new LinkedHashSet<>();
            if (pc.getUserId() != null && !pc.getUserId().isBlank()) {
                identities.add(pc.getUserId());
            }
            if (pc.getRoles() != null) {
                identities.addAll(Arrays.asList(pc.getRoles()));
            }
            if (identities.isEmpty()) {
                return null;
            }
            return ruleContext.exportIndexSnapshotForIdentities(identities);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static DataDomain probeDataDomainFromRule(
            String uri, PermissionExpr.ActionRef ref, DataDomain fallback) {
        if (uri == null || uri.isBlank()) return null;
        int pipe = uri.indexOf('|');
        if (pipe <= 0 || pipe >= uri.length() - 1) return null;
        String[] header = uri.substring(0, pipe).split(":", -1);
        if (header.length < 4) return null;
        if (!matchesToken(header[1], ref.area())
                || !matchesToken(header[2], ref.functionalDomain())
                || !matchesToken(header[3], ref.action())) {
            return null;
        }
        String[] body = uri.substring(pipe + 1).split(":", -1);
        if (body.length < 6) return null;
        // body format: realm:orgRefName:accountNumber:tenantId:dataSegment:ownerId[:resourceId]
        String org = concreteOrFallback(body[1], fallback != null ? fallback.getOrgRefName() : "*");
        String acct = concreteOrFallback(body[2], fallback != null ? fallback.getAccountNum() : "*");
        String tenant = concreteOrFallback(body[3], fallback != null ? fallback.getTenantId() : "*");
        int seg = parseSegmentOrFallback(body[4], fallback != null ? fallback.getDataSegment() : 0);
        String owner = concreteOrFallback(body[5], fallback != null ? fallback.getOwnerId() : "*");
        return new DataDomain(org, acct, tenant, seg, owner);
    }

    private static boolean matchesToken(String pattern, String target) {
        if (pattern == null || pattern.isBlank() || "*".equals(pattern.trim())) return true;
        return pattern.trim().equalsIgnoreCase(target);
    }

    private static String concreteOrFallback(String token, String fallback) {
        if (token == null || token.isBlank() || "*".equals(token.trim()) || "null".equalsIgnoreCase(token.trim())) {
            return fallback;
        }
        return token.trim();
    }

    private static int parseSegmentOrFallback(String token, int fallback) {
        if (token == null || token.isBlank() || "*".equals(token.trim())) return fallback;
        try {
            return Integer.parseInt(token.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static RuleIndexSnapshot.Outcome lookupInMatrix(
            Map<String, Map<String, Map<String, RuleIndexSnapshot.Outcome>>> matrix,
            String area, String domain, String action) {
        String a = area.toLowerCase(Locale.ROOT);
        String d = domain.toLowerCase(Locale.ROOT);
        String c = action.toLowerCase(Locale.ROOT);
        String[][] tries = {
                {a, d, c}, {a, d, "*"}, {a, "*", c}, {a, "*", "*"},
                {"*", d, c}, {"*", d, "*"}, {"*", "*", c}, {"*", "*", "*"}
        };
        for (String[] t : tries) {
            Map<String, Map<String, RuleIndexSnapshot.Outcome>> dmap = findIgnoreCase(matrix, t[0]);
            if (dmap == null) continue;
            Map<String, RuleIndexSnapshot.Outcome> amap = findIgnoreCase(dmap, t[1]);
            if (amap == null) continue;
            RuleIndexSnapshot.Outcome out = findIgnoreCase(amap, t[2]);
            if (out != null) return out;
        }
        return null;
    }

    private static <V> V findIgnoreCase(Map<String, V> map, String key) {
        if (map == null || key == null) return null;
        V direct = map.get(key);
        if (direct != null) return direct;
        for (Map.Entry<String, V> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static String scopeKey(DataDomain dd) {
        if (dd == null) return "org=*|acct=*|tenant=*|seg=*|owner=*";
        return "org=" + norm(dd.getOrgRefName())
                + "|acct=" + norm(dd.getAccountNum())
                + "|tenant=" + norm(dd.getTenantId())
                + "|seg=" + dd.getDataSegment()
                + "|owner=" + norm(dd.getOwnerId());
    }

    private static String norm(String val) {
        return (val == null || val.isBlank()) ? "*" : val.trim().toLowerCase(Locale.ROOT);
    }

    private static String effectOf(SecurityCheckResponse resp) {
        if (resp == null) return RuleEffect.DENY.name();
        if (resp.getDecision() != null && !resp.getDecision().isBlank()) return resp.getDecision();
        return resp.getFinalEffect() != null ? resp.getFinalEffect().name() : RuleEffect.DENY.name();
    }

    private static void collectFilters(SecurityCheckResponse resp, List<String> out) {
        if (resp == null || resp.getFilterConstraints() == null) return;
        for (SecurityCheckResponse.RuleFilterInfo fi : resp.getFilterConstraints()) {
            if (fi == null) continue;
            if (fi.getAndFilterString() != null && !fi.getAndFilterString().isBlank() && !out.contains(fi.getAndFilterString().trim())) {
                out.add(fi.getAndFilterString().trim());
            }
            if (fi.getOrFilterString() != null && !fi.getOrFilterString().isBlank() && !out.contains(fi.getOrFilterString().trim())) {
                out.add(fi.getOrFilterString().trim());
            }
        }
    }

    private static boolean isAllowed(Map<String, ActionDecision> memo, PermissionExpr.ActionRef ref) {
        ActionDecision d = memo.get(ref.key());
        return d != null && d.allowed();
    }

    private static String computeScope(boolean allowed, PermissionExpr expr, Map<String, ActionDecision> memo) {
        if (!allowed || expr == null) {
            return "DENY";
        }
        boolean anyMixed = false;
        boolean anyScoped = false;
        for (PermissionExpr.ActionRef ref : expr.referencedActions()) {
            ActionDecision d = memo.get(ref.key());
            if (d != null && d.allowed()) {
                if ("MIXED_DATA_DOMAIN".equalsIgnoreCase(d.decisionScope())) {
                    anyMixed = true;
                } else if ("SCOPED".equalsIgnoreCase(d.decisionScope()) || (d.filters() != null && !d.filters().isEmpty())) {
                    anyScoped = true;
                }
            }
        }
        if (anyMixed) return "MIXED_DATA_DOMAIN";
        return anyScoped ? "SCOPED" : "EXACT";
    }

    private static List<String> collectMatchedDomains(PermissionExpr expr, Map<String, ActionDecision> memo) {
        if (expr == null) return List.of();
        Set<String> out = new LinkedHashSet<>();
        for (PermissionExpr.ActionRef ref : expr.referencedActions()) {
            ActionDecision d = memo.get(ref.key());
            if (d != null && d.allowed() && d.matchedDataDomains() != null) {
                out.addAll(d.matchedDataDomains());
            }
        }
        return List.copyOf(out);
    }

    private static boolean matchesContextScope(PageIntention.ContextScope scope, PrincipalContext pc) {
        if (scope == null || scope == PageIntention.ContextScope.ANY) {
            return true;
        }
        return switch (scope) {
            case TENANT -> pc.getDataDomain() != null
                    && pc.getDataDomain().getTenantId() != null
                    && !pc.getDataDomain().getTenantId().isBlank();
            case APPLICATION -> pc.getApplicationId() != null && !pc.getApplicationId().isBlank();
            case SYSTEM -> pc.getDefaultRealm() != null && !pc.getDefaultRealm().isBlank();
            case ANY -> true;
        };
    }

    private static PolicyIntent.Grant buildSuggestedGrant(
            PageIntention page, List<PermissionExpr.ActionRef> missingEntryRefs) {
        PolicyIntent.Grant grant = new PolicyIntent.Grant();
        grant.setName("unlock-" + page.getId().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-"));
        grant.setDescription("Minimal tenant-scoped grant to satisfy entry for page '" + page.getId() + "'");
        grant.setTier(PolicyIntent.PolicyTier.APP_SPECIFIC);
        grant.setEffect(RuleEffect.ALLOW);
        grant.setScope(PolicyIntent.ScopePreset.SAME_TENANT);

        Map<String, List<String>> allowMap = new LinkedHashMap<>();
        for (PermissionExpr.ActionRef ref : missingEntryRefs) {
            String key = ref.area() + "/" + ref.functionalDomain();
            allowMap.computeIfAbsent(key, k -> new ArrayList<>()).add(ref.action());
        }
        grant.setTargets(allowMap);
        return grant;
    }
}
