package com.e2eq.framework.model.security.intent;

import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * High-level, intent-based policy authoring model that compiles deterministically into standard
 * Quantum {@link Policy} / {@link com.e2eq.framework.model.security.Rule} records.
 *
 * <p>Eliminates the three biggest authoring traps of raw {@code Rule} JSON:
 * <ol>
 *   <li>Semantic {@link PolicyTier} bands replace arbitrary global integer priorities and
 *       {@code finalRule=true/false} polarity inversions.</li>
 *   <li>Named {@link ScopePreset}s replace 7-field wildcard {@code securityURI.body} boilerplate
 *       and stringly-typed {@code andFilterString} variables.</li>
 *   <li>Page bundle selectors ({@code pageId:entry}, {@code pageId:*}, {@code pageId:affordance})
 *       let developers, tenant admins, and AI agents grant access top-down from UI pages.</li>
 * </ol>
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class PolicyIntent {

    /**
     * Semantic precedence tiers compiled to deterministic {@code (priority, finalRule)} pairs.
     * Higher-precedence tiers always win cleanly.
     */
    public enum PolicyTier {
        HARD_DENY(-100, true),
        PLATFORM_OVERRIDE(-20, true),
        APP_SPECIFIC(10, true),
        TENANT_CUSTOM(50, true),
        ROLE_DEFAULT(100, false),
        FALLBACK(500, false);

        private final int priority;
        private final boolean finalRule;

        PolicyTier(int priority, boolean finalRule) {
            this.priority = priority;
            this.finalRule = finalRule;
        }

        public int priority() {
            return priority;
        }

        public boolean finalRule() {
            return finalRule;
        }
    }

    /**
     * Named tenancy/data-domain scoping presets compiled to governed {@code andFilterString}
     * expressions (keeping {@code securityURI.body} wildcarded as required by {@code RuleContext}).
     */
    public enum ScopePreset {
        OWN_RECORDS("dataDomain.ownerId:${ownerId}"),
        SAME_TENANT("dataDomain.tenantId:${pTenantId}"),
        SAME_ORG("dataDomain.orgRefName:${orgRefName}"),
        SAME_REALM("realmRefName:${defaultRealm}"),
        GLOBAL(null),
        CUSTOM(null);

        private final String filterString;

        ScopePreset(String filterString) {
            this.filterString = filterString;
        }

        public String filterString() {
            return filterString;
        }
    }

    /**
     * Common action presets expanded during compilation.
     */
    public enum ActionPreset {
        READ(List.of("LIST", "VIEW")),
        WRITE(List.of("CREATE", "UPDATE")),
        CRUD(List.of("LIST", "VIEW", "CREATE", "UPDATE", "DELETE")),
        MANAGE(List.of("*"));

        private final List<String> actions;

        ActionPreset(List<String> actions) {
            this.actions = actions;
        }

        public List<String> actions() {
            return actions;
        }
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public static class Grant {
        private String name;
        private String description;
        private PolicyTier tier = PolicyTier.APP_SPECIFIC;
        private RuleEffect effect = RuleEffect.ALLOW;
        private ScopePreset scope = ScopePreset.SAME_TENANT;
        private String customFilter;
        private List<String> excludedFields = new ArrayList<>();
        /**
         * Neutral map of {@code "area/domain"} -> list of action names or preset tokens
         * ({@code read}, {@code write}, {@code crud}, {@code manage}). Works for both ALLOW and DENY.
         * Aliases {@code allow} and {@code deny} are also accepted in JSON for readability.
         */
        @com.fasterxml.jackson.annotation.JsonAlias({"allow", "deny"})
        private Map<String, List<String>> targets = new LinkedHashMap<>();
        /**
         * Page bundle selectors expanded from registered {@code PageIntention}s:
         * <ul>
         *   <li>{@code "orders.review"} or {@code "orders.review:entry"} -> entry permissions only</li>
         *   <li>{@code "orders.review:*"} -> entry + all affordances</li>
         *   <li>{@code "orders.review:approveOrder"} -> entry + named affordance</li>
         * </ul>
         */
        private List<String> pages = new ArrayList<>();

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }

        public PolicyTier getTier() {
            return tier == null ? PolicyTier.APP_SPECIFIC : tier;
        }

        public void setTier(PolicyTier tier) {
            this.tier = tier;
        }

        public RuleEffect getEffect() {
            return effect == null ? RuleEffect.ALLOW : effect;
        }

        public void setEffect(RuleEffect effect) {
            this.effect = effect;
        }

        public ScopePreset getScope() {
            return scope == null ? ScopePreset.SAME_TENANT : scope;
        }

        public void setScope(ScopePreset scope) {
            this.scope = scope;
        }

        public String getCustomFilter() {
            return customFilter;
        }

        public void setCustomFilter(String customFilter) {
            this.customFilter = customFilter;
        }

        public List<String> getExcludedFields() {
            return excludedFields;
        }

        public void setExcludedFields(List<String> excludedFields) {
            this.excludedFields = excludedFields == null ? new ArrayList<>() : new ArrayList<>(excludedFields);
        }

        public Map<String, List<String>> getTargets() {
            return targets;
        }

        public void setTargets(Map<String, List<String>> targets) {
            this.targets = targets == null ? new LinkedHashMap<>() : new LinkedHashMap<>(targets);
        }

        /** Convenience alias for {@link #getTargets()} when authoring ALLOW grants. */
        public Map<String, List<String>> getAllow() {
            return targets;
        }

        public void setAllow(Map<String, List<String>> allow) {
            setTargets(allow);
        }

        /** Convenience alias for {@link #setTargets(Map)} when authoring DENY grants (also sets effect=DENY). */
        public void setDeny(Map<String, List<String>> deny) {
            this.effect = RuleEffect.DENY;
            setTargets(deny);
        }

        public List<String> getPages() {
            return pages;
        }

        public void setPages(List<String> pages) {
            this.pages = pages == null ? new ArrayList<>() : new ArrayList<>(pages);
        }
    }

    private String refName;
    private String displayName;
    private String description;
    private String applicationId = "*";
    private String realmRefName = "*";
    private String principalId;
    private Policy.PrincipalType principalType = Policy.PrincipalType.ROLE;
    private List<Grant> grants = new ArrayList<>();

    public String getRefName() {
        return refName;
    }

    public void setRefName(String refName) {
        this.refName = refName;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getApplicationId() {
        return applicationId;
    }

    public void setApplicationId(String applicationId) {
        this.applicationId = applicationId;
    }

    public String getRealmRefName() {
        return realmRefName;
    }

    public void setRealmRefName(String realmRefName) {
        this.realmRefName = realmRefName;
    }

    public String getPrincipalId() {
        return principalId;
    }

    public void setPrincipalId(String principalId) {
        this.principalId = principalId;
    }

    public Policy.PrincipalType getPrincipalType() {
        return principalType == null ? Policy.PrincipalType.ROLE : principalType;
    }

    public void setPrincipalType(Policy.PrincipalType principalType) {
        this.principalType = principalType;
    }

    public List<Grant> getGrants() {
        return grants;
    }

    public void setGrants(List<Grant> grants) {
        this.grants = grants == null ? new ArrayList<>() : new ArrayList<>(grants);
    }
}
