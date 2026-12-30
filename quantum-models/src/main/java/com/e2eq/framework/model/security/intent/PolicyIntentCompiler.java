package com.e2eq.framework.model.security.intent;

import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.security.page.PageIntention;
import com.e2eq.framework.model.security.page.PermissionExpr;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.SecurityURI;
import com.e2eq.framework.model.securityrules.SecurityURIBody;
import com.e2eq.framework.model.securityrules.SecurityURIHeader;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Compiles high-level {@link PolicyIntent} declarations into standard Quantum {@link Policy}
 * objects with deterministic {@link Rule}s.
 */
public final class PolicyIntentCompiler {

    private PolicyIntentCompiler() {
    }

    public static Policy compile(PolicyIntent intent) {
        return compile(intent, List.of());
    }

    public static Policy compile(PolicyIntent intent, Collection<PageIntention> registeredPages) {
        Objects.requireNonNull(intent, "intent");
        if (intent.getPrincipalId() == null || intent.getPrincipalId().isBlank()) {
            throw new IllegalArgumentException("PolicyIntent principalId is required");
        }
        String principalId = intent.getPrincipalId().trim();
        String refName = (intent.getRefName() != null && !intent.getRefName().isBlank())
                ? intent.getRefName().trim()
                : defaultRefName(principalId);

        Map<String, PageIntention> pagesById = new LinkedHashMap<>();
        if (registeredPages != null) {
            for (PageIntention page : registeredPages) {
                if (page != null && page.getId() != null) {
                    pagesById.put(page.getId().trim().toLowerCase(Locale.ROOT), page);
                }
            }
        }

        Policy policy = new Policy();
        policy.setRefName(refName);
        policy.setDisplayName(intent.getDisplayName() != null ? intent.getDisplayName() : refName);
        policy.setDescription(intent.getDescription());
        policy.setApplicationId(blankOrDefault(intent.getApplicationId(), "*"));
        policy.setRealmRefName(blankOrDefault(intent.getRealmRefName(), "*"));
        policy.setPrincipalId(principalId);
        policy.setPrincipalType(intent.getPrincipalType());

        List<Rule> rules = new ArrayList<>();
        int grantIdx = 0;
        for (PolicyIntent.Grant grant : intent.getGrants()) {
            if (grant == null) {
                continue;
            }
            grantIdx++;
            String filterString = resolveFilterString(grant);
            PolicyIntent.PolicyTier tier = grant.getTier();
            RuleEffect effect = grant.getEffect();
            if (tier == PolicyIntent.PolicyTier.HARD_DENY) {
                effect = RuleEffect.DENY;
            }

            Set<PermissionExpr.ActionRef> targets = new LinkedHashSet<>();

            // 1) Expand direct area/domain -> actions or presets
            if (grant.getTargets() != null) {
                for (Map.Entry<String, List<String>> entry : grant.getTargets().entrySet()) {
                    String[] areaDomain = splitAreaDomain(entry.getKey());
                    List<String> rawActions = entry.getValue();
                    if (rawActions == null || rawActions.isEmpty()) {
                        throw new IllegalArgumentException(
                                "Grant for '" + entry.getKey() + "' must specify at least one action or preset");
                    }
                    for (String token : rawActions) {
                        for (String expanded : expandActionToken(token)) {
                            targets.add(new PermissionExpr.ActionRef(areaDomain[0], areaDomain[1], expanded));
                        }
                    }
                }
            }

            // 2) Expand page bundle selectors against registered PageIntentions
            if (grant.getPages() != null) {
                for (String selector : grant.getPages()) {
                    if (selector == null || selector.isBlank()) {
                        continue;
                    }
                    targets.addAll(expandPageSelector(selector.trim(), pagesById, effect));
                }
            }

            if (targets.isEmpty()) {
                throw new IllegalArgumentException(
                        "Grant #" + grantIdx + " in policy '" + refName + "' produced no target permissions");
            }

            String baseName = (grant.getName() != null && !grant.getName().isBlank())
                    ? grant.getName().trim()
                    : (principalId + "-grant-" + grantIdx);

            for (PermissionExpr.ActionRef target : targets) {
                SecurityURI uri = new SecurityURI(
                        new SecurityURIHeader(principalId, target.area(), target.functionalDomain(), target.action()),
                        wildcardBody());
                Rule.Builder rb = new Rule.Builder()
                        .withName(baseName + ":" + target.area().toLowerCase(Locale.ROOT)
                                + ":" + target.functionalDomain().toLowerCase(Locale.ROOT)
                                + ":" + target.action().toLowerCase(Locale.ROOT))
                        .withDescription(grant.getDescription())
                        .withSecurityURI(uri)
                        .withEffect(effect)
                        .withPriority(tier.priority())
                        .withFinalRule(tier.finalRule());
                if (filterString != null && !filterString.isBlank()) {
                    rb.withAndFilterString(filterString);
                }
                if (grant.getExcludedFields() != null && !grant.getExcludedFields().isEmpty()) {
                    rb.withExcludedFields(new ArrayList<>(grant.getExcludedFields()));
                }
                rules.add(rb.build());
            }
        }

        policy.setRules(rules);
        return policy;
    }

    private static String resolveFilterString(PolicyIntent.Grant grant) {
        PolicyIntent.ScopePreset scope = grant.getScope();
        if (scope == PolicyIntent.ScopePreset.CUSTOM) {
            if (grant.getCustomFilter() == null || grant.getCustomFilter().isBlank()) {
                throw new IllegalArgumentException("ScopePreset.CUSTOM requires a non-blank customFilter");
            }
            return grant.getCustomFilter().trim();
        }
        String presetFilter = scope.filterString();
        if (grant.getCustomFilter() != null && !grant.getCustomFilter().isBlank()) {
            if (presetFilter == null) {
                return grant.getCustomFilter().trim();
            }
            return "(" + presetFilter + ") && (" + grant.getCustomFilter().trim() + ")";
        }
        return presetFilter;
    }

    private static List<String> expandActionToken(String token) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("Action token must not be blank");
        }
        String trimmed = token.trim();
        return switch (trimmed.toLowerCase(Locale.ROOT)) {
            case "read" -> PolicyIntent.ActionPreset.READ.actions();
            case "write" -> PolicyIntent.ActionPreset.WRITE.actions();
            case "crud" -> PolicyIntent.ActionPreset.CRUD.actions();
            case "manage" -> PolicyIntent.ActionPreset.MANAGE.actions();
            default -> List.of(trimmed);
        };
    }

    private static List<PermissionExpr.ActionRef> expandPageSelector(
            String selector, Map<String, PageIntention> pagesById, RuleEffect effect) {
        String pageId;
        String mode = "entry";
        int colon = selector.indexOf(':');
        if (colon >= 0) {
            pageId = selector.substring(0, colon).trim();
            mode = selector.substring(colon + 1).trim();
        } else {
            pageId = selector;
        }
        PageIntention page = pagesById.get(pageId.toLowerCase(Locale.ROOT));
        if (page == null) {
            throw new IllegalArgumentException("Unknown PageIntention '" + pageId + "' referenced in grant selector '"
                    + selector + "'. Known pages: " + pagesById.keySet());
        }
        Set<PermissionExpr.ActionRef> refs = new LinkedHashSet<>();
        if ("*".equals(mode) || "all".equalsIgnoreCase(mode)) {
            refs.addAll(page.allReferencedPermissions());
        } else if (mode.isEmpty() || "entry".equalsIgnoreCase(mode)) {
            if (page.getEntry() != null) {
                refs.addAll(page.getEntry().referencedActions());
            }
        } else {
            PermissionExpr aff = page.getAffordances().get(mode);
            if (aff == null) {
                throw new IllegalArgumentException("Unknown affordance '" + mode + "' on PageIntention '"
                        + pageId + "'. Known affordances: " + page.getAffordances().keySet());
            }
            // On ALLOW, granting a page affordance includes entry so the user can reach the control.
            // On DENY, only deny the named affordance so denying e.g. 'orders.review:deleteOrder'
            // does NOT accidentally deny entering the page itself.
            if (effect != RuleEffect.DENY && page.getEntry() != null) {
                refs.addAll(page.getEntry().referencedActions());
            }
            refs.addAll(aff.referencedActions());
        }
        return List.copyOf(refs);
    }

    private static String[] splitAreaDomain(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("area/domain key must not be blank");
        }
        String[] parts = key.trim().split("/");
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            throw new IllegalArgumentException(
                    "Grant target must have form 'area/domain', got: " + key);
        }
        return new String[]{parts[0].trim(), parts[1].trim()};
    }

    private static SecurityURIBody wildcardBody() {
        return new SecurityURIBody.Builder()
                .withRealm("*")
                .withOrgRefName("*")
                .withAccountNumber("*")
                .withTenantId("*")
                .withOwnerId("*")
                .withDataSegment("*")
                .withResourceId("*")
                .build();
    }

    private static String defaultRefName(String principalId) {
        String sanitized = principalId.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
        if (sanitized.isEmpty() || !Character.isLetter(sanitized.charAt(0))) {
            sanitized = "POLICY_" + sanitized;
        }
        return sanitized + "_INTENT";
    }

    private static String blankOrDefault(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }
}
