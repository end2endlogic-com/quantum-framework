package com.e2eq.framework.security.runtime;

import com.e2eq.framework.model.persistent.base.UnversionedBaseModel;
import com.e2eq.framework.model.persistent.morphia.MorphiaUtils;
import com.e2eq.framework.model.persistent.morphia.PolicyRepo;
import com.e2eq.framework.model.auth.AuthProvider;
import com.e2eq.framework.model.auth.AuthProviderFactory;
import com.e2eq.framework.model.auth.AuthorizationProvider;
import com.e2eq.framework.model.security.DataDomainResolver;
import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.securityrules.*;
import com.e2eq.framework.util.EnvConfigUtils;
import com.e2eq.framework.util.IOCase;
import com.e2eq.framework.util.SecurityUtils;
import com.e2eq.framework.util.WildCardMatcher;
import com.google.common.collect.Ordering;
import dev.morphia.query.filters.Filter;
import dev.morphia.query.filters.Filters;
import io.quarkus.logging.Log;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;

import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.enterprise.inject.Instance;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.apache.commons.lang3.StringUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.Value;


import java.util.*;


@ApplicationScoped
public class RuleContext {

    // Thread-local to propagate EvalMode into the core rule evaluation loop without changing broad method signatures
    private static final ThreadLocal<com.e2eq.framework.model.securityrules.EvalMode> TL_EVAL_MODE = new ThreadLocal<>();

    private static com.e2eq.framework.model.securityrules.EvalMode getEvalModeForThread() {
        com.e2eq.framework.model.securityrules.EvalMode m = TL_EVAL_MODE.get();
        return (m != null) ? m : com.e2eq.framework.model.securityrules.EvalMode.LEGACY;
    }

    private static void setEvalModeForThread(com.e2eq.framework.model.securityrules.EvalMode m) {
        if (m == null) TL_EVAL_MODE.remove(); else TL_EVAL_MODE.set(m);
    }

    private static void clearEvalModeForThread() {
        TL_EVAL_MODE.remove();
    }

    @Inject
    Instance<AccessListResolver> resolvers;

    @Inject
    Instance<DataDomainResolver> dataDomainResolvers;

    /**
     * Fired for every registered rule so ontology-aware observers can
     * validate the vocabulary its scripts/filters reference (fail fast on
     * unknown predicates). Null when RuleContext is constructed outside CDI.
     */
    @Inject
    jakarta.enterprise.event.Event<com.e2eq.framework.model.securityrules.RuleVocabularyCheck> ruleVocabularyCheckEvent;

    /**
     * True only while the {@code @PostConstruct} bootstrap is hydrating the default
     * system rules. During that window the vocabulary-check event must not be fired:
     * its observer (PolicyVocabularyGuard) performs realm-scoped registry/repo lookups
     * that call back into this bean's proxy ({@link #getRealmId()}), re-entering its own
     * construction and overflowing the stack. The system rules added at bootstrap carry
     * no scripts/filters, so there is no ontology vocabulary to validate anyway.
     */
    private volatile boolean bootstrapping = false;
     @Inject
     SecurityUtils securityUtils;

     @Inject
     EnvConfigUtils envConfigUtils;

     @Inject
     PolicyRepo policyRepo;

     @Inject
     AuthProviderFactory authProviderFactory;

    /**
     * This holds ONLY the default system rules, indexed by identity.
     * Using ConcurrentHashMap for thread-safe access during concurrent requests.
     */
    private final java.util.concurrent.ConcurrentHashMap<String, List<Rule>> defaultSystemRules = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Rules that modules registered through {@link #addRule} (their access-policy beans do this once,
     * at startup). They live only in memory, so a reload must put them back; without this a single
     * policy save or delete silently dropped every one of them until the process restarted.
     */
    private final java.util.concurrent.CopyOnWriteArrayList<Map.Entry<String, Rule>> contributedRules =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /** True on the thread that is rebuilding the built-in system rules, which are never "contributed". */
    private final ThreadLocal<Boolean> loadingSystemRules = ThreadLocal.withInitial(() -> Boolean.FALSE);

    // Optional compiled discrimination index (off by default)
    // When enabled, uses RuleIndex trie for faster rule lookups
    // When disabled, uses cachedEffectiveRules map for simple list-based lookups
    @ConfigProperty(name = "quantum.security.rules.index.enabled", defaultValue = "false")
    boolean indexEnabled;

    // Maximum number of realms to cache (applies to both index and rules cache)
    @ConfigProperty(name = "quantum.security.rules.index.maxRealms", defaultValue = "10")
    int indexMaxRealms;

    // Enable/disable per-realm caching of effective rules
    // When disabled, queries only fetch policies matching the user's identities (userId + roles)
    // This reduces memory usage but increases database queries
    @ConfigProperty(name = "quantum.security.rules.realmCache.enabled", defaultValue = "false")
    boolean realmCacheEnabled;

    // Per-realm compiled indexes - used when indexEnabled=true
    private final java.util.concurrent.ConcurrentHashMap<String, RuleIndex> compiledIndexes = new java.util.concurrent.ConcurrentHashMap<>();

    // Per-realm effective rules cache - used when indexEnabled=false (legacy path)
    // This prevents hitting the database on every request
    private final java.util.concurrent.ConcurrentHashMap<String, Map<String, List<Rule>>> cachedEffectiveRules = new java.util.concurrent.ConcurrentHashMap<>();

    // Per-realm locks for cache building - prevents multiple threads from building same realm's cache
    private final java.util.concurrent.ConcurrentHashMap<String, Object> realmBuildLocks = new java.util.concurrent.ConcurrentHashMap<>();

    // Track access order for LRU eviction - protected by evictionLock
    private final java.util.LinkedHashMap<String, Boolean> realmAccessOrder = new java.util.LinkedHashMap<>(16, 0.75f, true);
    private final Object evictionLock = new Object();

    // Legacy single-index fields kept for backward compatibility
    @Deprecated
    private volatile RuleIndex compiledIndex;
    @Deprecated
    private volatile String compiledIndexRealm;

    @ConfigProperty(name = "quantum.realmConfig.defaultRealm", defaultValue = "system-com")
    protected String defaultRealm;

    /**
     * Optional central datastore realm for policy documents. When blank, embedded
     * mode retains the historical behavior of reading policy from the request realm.
     */
    @ConfigProperty(name = "quantum.security.policy-store-realm")
    Optional<String> policyStoreRealm = Optional.empty();

    @ConfigProperty(name = "quantum.security.session.application-id")
    Optional<String> baselineApplicationId = Optional.empty();

    private record BaselineKey(String store, String application, String realm) {}
    private record Baseline(String ref, RuleEffect effect, String scope) {}
    private final java.util.concurrent.ConcurrentHashMap<BaselineKey, Optional<Baseline>> baselines = new java.util.concurrent.ConcurrentHashMap<>();

    private String baselineApplication(PrincipalContext principal) {
        String app = normalizeScope(principal.getApplicationId());
        return app != null ? app : baselineApplicationId.filter(s -> !s.isBlank()).orElse(null);
    }

    private Optional<Baseline> baseline(PrincipalContext principal, ResourceContext resource) {
        String realm = getRealmId(principal, resource);
        BaselineKey key = new BaselineKey(policyDatastoreRealm(realm), baselineApplication(principal), realm);
        return baselines.computeIfAbsent(key, k -> com.e2eq.framework.model.security.BaselineResolver
            .resolve(policyRepo.getAllListIgnoreRules(k.store()), k.application(), k.realm())
            .filter(p -> p.getBaseline() != null && p.getBaseline().getEffect() != null
                && (p.getBaseline().getEffect() != RuleEffect.ALLOW
                    || (p.getBaseline().getScope() != null && !p.getBaseline().getScope().isBlank())))
            .map(p -> new Baseline(p.getRefName(), p.getBaseline().getEffect(), p.getBaseline().getScope())));
    }

    private final Set<Rule> builtInSystemIdentityRules = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private boolean systemRuleDecided(SecurityCheckResponse response) {
        return response.getMatchedRuleResults().stream().anyMatch(rr ->
            rr.getDeterminedEffect() != RuleDeterminedEffect.NOT_APPLICABLE
                && builtInSystemIdentityRules.contains(rr.getRule()));
    }

    private SecurityCheckResponse missingBaseline(PrincipalContext principal, ResourceContext resource) {
        SecurityCheckResponse response = new SecurityCheckResponse(principal, resource);
        response.setFinalEffect(RuleEffect.DENY);
        response.setDecision("DENY");
        response.setDecidedBy(SecurityCheckResponse.DecidedBy.BASELINE);
        response.setDecisionScope("DEFAULT");
        response.setReason("NO_BASELINE");
        return response;
    }

    void validateBaselineStartup() {
        if (baselineApplicationId.filter(s -> !s.isBlank()).isEmpty()) {
            throw new IllegalStateException("Strict baseline enforcement requires quantum.security.session.application-id");
        }
        var policies = policyRepo.getAllListIgnoreRules(policyDatastoreRealm(defaultRealm));
        var findings = baselineReporter.report(() -> policies);
        boolean missing = com.e2eq.framework.model.security.BaselineResolver
            .resolve(policies, baselineApplicationId.get(), defaultRealm).isEmpty();
        if (missing || findings.stream().anyMatch(f -> f.level() == com.e2eq.framework.model.security.PolicyFinding.Level.ERROR)) {
            throw new IllegalStateException("Strict baseline startup refused: " + (missing ? "NO_BASELINE for "
                + baselineApplicationId.get() + " in " + defaultRealm + "; " : "") + findings);
        }
    }

    /** Fail closed when application-scoped policy evaluation has no application id. */
    @ConfigProperty(name = "quantum.security.policy-scope.require-application", defaultValue = "false")
    boolean requireApplicationScope;

    // Scripting controls (sandbox & timeout)
    @ConfigProperty(name = "quantum.security.scripting.enabled", defaultValue = "true")
    boolean scriptingEnabled;

    @ConfigProperty(name = "quantum.security.scripting.timeout.millis", defaultValue = "250")
    long scriptingTimeoutMillis;

    @ConfigProperty(name = "quantum.security.scripting.allowAllAccess", defaultValue = "false")
    boolean scriptingAllowAllAccess;

    // Enable/disable per-request memoization of permission checks
    @ConfigProperty(name = "quantum.security.rules.requestCache.enabled", defaultValue = "true")
    boolean requestCacheEnabled;

    /**
     * Where this application's access decisions are made when its sign-in provider can also
     * decide (an {@link AuthorizationProvider}, such as Quantum Auth in remote mode):
     * <ul>
     *   <li>{@code delegated} (default): ask that provider, as before;</li>
     *   <li>{@code local}: decide here, from this application's own policies, while sign-in and
     *       role resolution still go through the provider.</li>
     * </ul>
     * A provider that cannot decide is unaffected: decisions are local either way. Any other value
     * stops startup; there is no fallback from one model to the other.
     */
    @ConfigProperty(name = "quantum.authorization.decisions", defaultValue = "delegated")
    String authorizationDecisions = "delegated";

    /** The two places an access decision can be made; see {@code quantum.authorization.decisions}. */
    public enum AuthorizationDecisions {
        DELEGATED, LOCAL;

        /** The configured value, or IllegalStateException naming the bad value. */
        public static AuthorizationDecisions parse(String configured) {
            String value = configured == null ? "" : configured.trim();
            if ("delegated".equalsIgnoreCase(value)) return DELEGATED;
            if ("local".equalsIgnoreCase(value)) return LOCAL;
            throw new IllegalStateException("quantum.authorization.decisions must be 'delegated' or 'local', not '"
                    + configured + "'");
        }
    }

    /** The configured decision place, or IllegalStateException naming the bad value. */
    public AuthorizationDecisions authorizationDecisions() {
        return AuthorizationDecisions.parse(authorizationDecisions);
    }

    /**
     * The provider that decides this application's access, or null when it decides locally: the
     * sign-in provider, when that provider can decide and the setting is {@code delegated}.
     */
    public AuthorizationProvider decidingProvider() {
        AuthorizationDecisions configured = authorizationDecisions();
        AuthProvider selected = authProviderFactory == null ? null : authProviderFactory.getAuthProvider();
        return selected instanceof AuthorizationProvider provider && configured == AuthorizationDecisions.DELEGATED
                ? provider
                : null;
    }

    /** Where access is actually decided as this application runs: the setting, as the sign-in provider allows. */
    public AuthorizationDecisions effectiveAuthorizationDecisions() {
        return decidingProvider() == null ? AuthorizationDecisions.LOCAL : AuthorizationDecisions.DELEGATED;
    }

    // Policy for handling rules with filters when no concrete resource is provided on single-resource checks
    // Values: DEFER (legacy-compatible, default), CONSERVATIVE_NA (strict)
    @ConfigProperty(name = "security.rules.noResourceFilterPolicy", defaultValue = "DEFER")
    String noResourceFilterPolicy;

    public static void initRequestCacheIfAbsent() {
        RuleContextRequestCache.initIfAbsent();
    }

    public static void clearRequestCache() {
        RuleContextRequestCache.clear();
    }

    private static boolean shouldSkipRequestCache() {
        return RuleContextRequestCache.shouldSkip();
    }

    private String buildPermissionCacheKey(
            com.e2eq.framework.model.securityrules.PrincipalContext pctx,
            com.e2eq.framework.model.securityrules.ResourceContext rctx,
            com.e2eq.framework.model.securityrules.RuleEffect defaultEffect) {
        return RuleContextRequestCache.buildPermissionCacheKey(pctx, rctx, defaultEffect)
                + "|" + policyVersion
                + "|" + getEvalModeForThread().name();
    }

    private String resolveApplicationId(PrincipalContext principalContext, ResourceContext resourceContext) {
        String principalApplication = normalizeScope(principalContext == null ? null : principalContext.getApplicationId());
        String resourceApplication = normalizeScope(resourceContext == null ? null : resourceContext.getApplicationId());
        if (principalApplication != null && resourceApplication != null
                && !principalApplication.equals(resourceApplication)) {
            throw new com.e2eq.framework.model.security.ApplicationAccessException(
                    com.e2eq.framework.model.security.ApplicationAccessException.Code.APPLICATION_SCOPE_MISMATCH,
                    "Principal and resource application scopes do not match: "
                            + principalApplication + " != " + resourceApplication);
        }
        String applicationId = resourceApplication != null ? resourceApplication : principalApplication;
        if (requireApplicationScope && applicationId == null) {
            throw new com.e2eq.framework.model.security.ApplicationAccessException(
                    com.e2eq.framework.model.security.ApplicationAccessException.Code.APPLICATION_SCOPE_REQUIRED,
                    "Application-scoped authorization requires an applicationId");
        }
        return applicationId;
    }

    private String policyDatastoreRealm(String requestRealm) {
        return policyStoreRealm
                .filter(value -> !value.isBlank())
                .map(String::trim)
                .orElse(requestRealm);
    }

    private String policyScopeKey(String requestRealm, String applicationId) {
        return policyDatastoreRealm(requestRealm) + "|"
                + (applicationId == null ? "<legacy>" : applicationId) + "|"
                + requestRealm;
    }

    private static String normalizeScope(String value) {
        return value == null || value.isBlank() ? null : value.trim().toLowerCase(java.util.Locale.ROOT);
    }


    /**
     * Field-level policy (deny-wins): the union of {@code Rule.excludedFields}
     * across every matched, applicable ALLOW rule for this principal/resource.
     * Mirrors {@link #getFilters} — row filters scope WHICH documents a
     * principal sees; this scopes WHICH FIELDS of those documents. Enforced at
     * the datastore (Mongo projection on reads, strip on writes) so excluded
     * data never leaves the database. Empty set = no field restriction.
     */
    public java.util.Set<String> getExcludedFieldPaths(
            @Valid @NotNull(message = "Principal Context can not be null") PrincipalContext pcontext,
            @Valid @NotNull(message = "Resource Context can not be null") ResourceContext rcontext) {
        SecurityCheckResponse response = this.checkRules(pcontext, rcontext);
        if (response == null || response.getExcludedFields() == null) {
            return new java.util.LinkedHashSet<>();
        }
        return response.getExcludedFields().stream()
                .filter(path -> path != null && !path.isBlank())
                .map(String::trim)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
    }

    private static List<String> collectExcludedFieldPaths(SecurityCheckResponse response) {
        java.util.LinkedHashSet<String> excluded = new java.util.LinkedHashSet<>();
        if (response == null || response.getFinalEffect() != RuleEffect.ALLOW
                || response.getMatchedRuleResults() == null) {
            return new ArrayList<>();
        }
        for (RuleResult result : response.getMatchedRuleResults()) {
            if (result == null || result.getRule() == null) {
                continue;
            }
            if (result.getDeterminedEffect() == RuleDeterminedEffect.NOT_APPLICABLE) {
                continue;
            }
            Rule rule = result.getRule();
            // Field exclusions are a restriction attached to an ALLOW grant. A matched DENY
            // rule must never contribute projection metadata to a separately winning ALLOW
            // decision; doing so would make the effective field contract depend on losing rules.
            if (rule.getEffect() != RuleEffect.ALLOW) {
                continue;
            }
            if (rule.getExcludedFields() == null || rule.getExcludedFields().isEmpty()) {
                continue;
            }
            for (String path : rule.getExcludedFields()) {
                if (path != null && !path.isBlank()) {
                    excluded.add(path.trim());
                }
            }
        }
        return new ArrayList<>(excluded);
    }

    private List<SecurityCheckResponse.RuleFilterInfo> collectMatchedAllowFilterRules(SecurityCheckResponse response) {
        LinkedHashMap<String, SecurityCheckResponse.RuleFilterInfo> infos = new LinkedHashMap<>();
        if (response == null || response.getMatchedRuleResults() == null) {
            return new ArrayList<>();
        }
        for (RuleResult result : response.getMatchedRuleResults()) {
            if (result == null || result.getRule() == null) {
                continue;
            }
            if (result.getDeterminedEffect() == RuleDeterminedEffect.NOT_APPLICABLE) {
                continue;
            }
            Rule rule = result.getRule();
            if (rule.getEffect() != RuleEffect.ALLOW) {
                continue;
            }
            if (StringUtils.isBlank(rule.getAndFilterString()) && StringUtils.isBlank(rule.getOrFilterString())) {
                continue;
            }
            String key = (rule.getName() != null && !rule.getName().isBlank())
                    ? rule.getName()
                    : rule.getSecurityURI().uriString();
            infos.putIfAbsent(key, new SecurityCheckResponse.RuleFilterInfo(
                    rule.getName(),
                    rule.getAndFilterString(),
                    rule.getOrFilterString(),
                    rule.getJoinOp() != null ? rule.getJoinOp().name() : "AND"
            ));
        }
        return new ArrayList<>(infos.values());
    }

    private void surfaceScopedFilterConstraints(SecurityCheckResponse response) {
        if (response == null) {
            return;
        }
        List<SecurityCheckResponse.RuleFilterInfo> matchedFilters = collectMatchedAllowFilterRules(response);
        if (matchedFilters.isEmpty()) {
            return;
        }

        LinkedHashMap<String, SecurityCheckResponse.RuleFilterInfo> merged = new LinkedHashMap<>();
        if (response.getFinalEffect() == RuleEffect.ALLOW && response.getFilterConstraints() != null) {
            for (SecurityCheckResponse.RuleFilterInfo info : response.getFilterConstraints()) {
                if (info == null) {
                    continue;
                }
                String key = (info.getRuleName() != null && !info.getRuleName().isBlank())
                        ? info.getRuleName()
                        : String.valueOf(info.getAndFilterString()) + "|" + String.valueOf(info.getOrFilterString());
                merged.putIfAbsent(key, info);
            }
        }
        for (SecurityCheckResponse.RuleFilterInfo info : matchedFilters) {
            String key = (info.getRuleName() != null && !info.getRuleName().isBlank())
                    ? info.getRuleName()
                    : String.valueOf(info.getAndFilterString()) + "|" + String.valueOf(info.getOrFilterString());
            merged.putIfAbsent(key, info);
        }

        response.setFilterConstraintsPresent(true);
        response.getFilterConstraints().clear();
        response.getFilterConstraints().addAll(merged.values());
        response.setDecisionScope("SCOPED");
        response.setScopedConstraintsPresent(true);
        response.getScopedConstraints().clear();
        for (SecurityCheckResponse.RuleFilterInfo info : response.getFilterConstraints()) {
            String joinOp = info.getJoinOp();
            if (StringUtils.isNotBlank(info.getAndFilterString())) {
                response.getScopedConstraints().add(new SecurityCheckResponse.ScopedConstraint(
                        "FILTER", info.getAndFilterString(), joinOp));
            }
            if (StringUtils.isNotBlank(info.getOrFilterString())) {
                response.getScopedConstraints().add(new SecurityCheckResponse.ScopedConstraint(
                        "FILTER", info.getOrFilterString(), joinOp));
            }
        }
        if ((response.getDecision() == null || response.getDecision().isBlank()) && response.getFinalEffect() != null) {
            response.setDecision(response.getFinalEffect().name());
        }
    }

    public RuleContext(SecurityUtils securityUtils, EnvConfigUtils envConfigUtils) {
        this.securityUtils = securityUtils;
        this.envConfigUtils = envConfigUtils;
    }

    public RuleContext() {
        // load rules
        //TODO: Need to understand how to determine tenant, account etc on initialization
        Log.debug("Creating ruleContext");
    }

    private String getNoResourceFilterPolicy() {
        try {
            return (noResourceFilterPolicy != null && !noResourceFilterPolicy.isBlank())
                    ? noResourceFilterPolicy
                    : "DEFER";
        } catch (Throwable t) {
            return "DEFER";
        }
    }


    public String getDefaultRealm() {
        return defaultRealm;
    }

    /**
     * Export a snapshot of the current rule index and rule set for client-side evaluation.
     * When the index is disabled or unavailable, enabled=false will be set and version=0.
     */
    public com.e2eq.framework.model.securityrules.RuleIndexSnapshot exportIndexSnapshot() {
        // Full snapshot of all identities
        return exportIndexSnapshotForIdentities(this.defaultSystemRules.keySet());
    }

    /**
     * Export a snapshot of the current rule index, limited to the provided identities.
     * Identities are keys in the in-memory rules map (userId or role names).
     */
    public com.e2eq.framework.model.securityrules.RuleIndexSnapshot exportIndexSnapshotForIdentities(java.util.Collection<String> identities) {
        com.e2eq.framework.model.securityrules.RuleIndexSnapshot snap = new com.e2eq.framework.model.securityrules.RuleIndexSnapshot();
        boolean enabled = indexEnabled && compiledIndex != null;
        snap.setEnabled(enabled);
        snap.setVersion(enabled ? compiledIndex.getVersion() : 0L);
        snap.setPolicyVersion(getPolicyVersion());
        if (identities != null) {
            for (String id : identities) {
                java.util.List<Rule> list = defaultSystemRules.get(id);
                if (list == null) continue;
                for (Rule r : list) {
                    snap.getRules().add(com.e2eq.framework.model.securityrules.RuleIndexSnapshot.fromRule(r));
                }
            }
        }
        // Provide overall stable ordering by priority then name to help clients
        snap.getRules().sort((a, b) -> {
            int c = Integer.compare(a.getPriority(), b.getPriority());
            if (c != 0) return c;
            String an = a.getName() == null ? "" : a.getName();
            String bn = b.getName() == null ? "" : b.getName();
            return an.compareToIgnoreCase(bn);
        });
        return snap;
    }



    @Inject
    PolicyBaselineReporter baselineReporter;

    /**
     * this is called only by Quarkus upon startup if you create a rule context outside of injection
     * this will not be called
     */
    @PostConstruct
    public void ensureDefaultRules() {
        bootstrapping = true;
        try {
            reloadFromRepo(defaultRealm);
        } catch (Exception e) {
            if (baselineReporter != null && baselineReporter.strict()) throw new IllegalStateException("Strict policy hydration failed", e);
            // Fallback to system rules only if repo hydration fails
            Log.warn("Policy hydration failed during startup; using system rules only", e);
            if (securityUtils != null && (defaultSystemRules.isEmpty() || rulesForIdentity(securityUtils.getSystemSecurityHeader().getIdentity()).isEmpty())) {
                loadSystemRules();
            }
        } finally {
            bootstrapping = false;
        }
        if (baselineReporter != null && baselineReporter.strict()) {
            validateBaselineStartup();
        } else if (baselineReporter != null && baselineReporter.enabled()) {
            baselineReporter.report(() -> policyRepo.getAllListIgnoreRules(policyDatastoreRealm(defaultRealm)));
        }
    }

    /**
     * Returns the default system rules as Policy objects for API exposure.
     */
    public List<com.e2eq.framework.model.security.Policy> getDefaultSystemPolicies() {
        List<com.e2eq.framework.model.security.Policy> policies = new ArrayList<>();

        // Ensure default system rules are initialized
        if (defaultSystemRules.isEmpty() && securityUtils != null) {
            loadSystemRules();
        }

        // Extract system rules grouped by identity
        for (Map.Entry<String, List<Rule>> entry : defaultSystemRules.entrySet()) {
            String identity = entry.getKey();
            List<Rule> ruleList = entry.getValue();

            com.e2eq.framework.model.security.Policy policy = new com.e2eq.framework.model.security.Policy();
            policy.setPrincipalId(identity);
            policy.setRefName("system-default-" + identity);
            policy.setDisplayName("System Default: " + identity);
            policy.setDescription("Default system rules for " + identity);
            policy.setApplicationId("*");
            policy.setRealmRefName("*");
            policy.setPrincipalType("system".equals(identity) ?
                com.e2eq.framework.model.security.Policy.PrincipalType.USER :
                com.e2eq.framework.model.security.Policy.PrincipalType.ROLE);
            policy.setRules(new ArrayList<>(ruleList));
            policy.setPolicySource("SYSTEM_DEFAULT");
            if (securityUtils != null) {
                policy.setDataDomain(securityUtils.getSystemDataDomain());
            }

            policies.add(policy);
        }

        return policies;
    }

    /**
     * Adds in the system rules regardless of any configuration that may be present and later added in
     */
    /** Rebuilds the built-in system rules without recording them as module contributions. */
    private void loadSystemRules() {
        loadingSystemRules.set(Boolean.TRUE);
        try {
            addSystemRules();
            if (baselineReporter != null && baselineReporter.strict()) {
                builtInSystemIdentityRules.clear();
                builtInSystemIdentityRules.addAll(rulesForIdentity("system").orElse(List.of()));
                if (securityUtils != null) builtInSystemIdentityRules.addAll(
                    rulesForIdentity(securityUtils.getSystemSecurityHeader().getIdentity()).orElse(List.of()));
            }
        } finally {
            loadingSystemRules.remove();
        }
    }

    protected void addSystemRules() {
        // add default rules for the system USERID
        // first explicitly add the "root" for the configured system USERID only no role
        // to operate with in the security area
        SecurityURI suri = new SecurityURI(securityUtils.getSystemSecurityHeader(),
           securityUtils.getSystemSecurityBody());

        Rule systemRule = new Rule.Builder()
                .withName("SysAnyActionSecurity")
                .withDescription("System can take any action with in security")
                .withSecurityURI(suri)
                .withEffect(RuleEffect.ALLOW)
                .withPriority(0)
                .withFinalRule(true).build();

        this.addRule(securityUtils.getSystemSecurityHeader(), systemRule);

        // ----------------------------
        // Now lets add a system role that can be assigned to other ids to in effect act as root.

        SecurityURIHeader header = securityUtils.getSystemSecurityHeader().clone();
        header.setIdentity("system");
        suri = new SecurityURI(header, securityUtils.getSystemSecurityBody());

        Rule systemRoleRule = new Rule.Builder()
                .withName("SysRoleAnyActionSecurity")
                .withDescription("system role can take any action with in security")
                .withSecurityURI(suri)
                .withEffect(RuleEffect.ALLOW)
                .withPriority(-100)
                .withFinalRule(true).build();
        this.addRule(header, systemRoleRule);

        SecurityURIHeader migrationHeader = new SecurityURIHeader.Builder()
                .withIdentity("system")
                .withArea("migration")
                .withFunctionalDomain("*")
                .withAction("*")
                .build();
        SecurityURIBody migrationBody = new SecurityURIBody.Builder()
                .withOrgRefName("*")
                .withAccountNumber("*")
                .withRealm("*")
                .withTenantId("*")
                .withOwnerId("*")
                .withDataSegment("*")
                .build();
        SecurityURI migrationUri = new SecurityURI(migrationHeader, migrationBody);

        Rule systemMigrationRule = new Rule.Builder()
                .withName("SysRoleAnyActionMigration")
                .withDescription("system role can administer database migrations during realm bootstrap")
                .withSecurityURI(migrationUri)
                .withEffect(RuleEffect.ALLOW)
                .withPriority(-100)
                .withFinalRule(true)
                .build();
        this.addRule(migrationHeader, systemMigrationRule);

        // /admin/seeds admits only the system role (#250); without this rule its policy
        // check had no grant for any caller once admin's wildcard no longer reached it.
        SecurityURIHeader seedHeader = new SecurityURIHeader.Builder()
                .withIdentity("system")
                .withArea("seed")
                .withFunctionalDomain("*")
                .withAction("*")
                .build();
        SecurityURI seedUri = new SecurityURI(seedHeader, migrationBody);

        Rule systemSeedRule = new Rule.Builder()
                .withName("SysRoleAnyActionSeed")
                .withDescription("system role can administer seed packs during realm provisioning")
                .withSecurityURI(seedUri)
                .withEffect(RuleEffect.ALLOW)
                .withPriority(-100)
                .withFinalRule(true)
                .build();
        this.addRule(seedHeader, systemSeedRule);

        //-----------------------
       // Now lets add a tenant admin id

       SecurityURIBody body = new SecurityURIBody.Builder()
                                 .withOrgRefName("*")       // any organization
                                 .withAccountNumber("*")    // any account
                                 .withRealm("*")            // within just the b2bi realm
                                 .withTenantId("*")         // any tenant
                                 .withOwnerId("*")          // any owner
                                 .withDataSegment("*")      // any datasegement
                                 .build();

       // The seed-independent issuance floor precedes the tenant wildcard (0).
       // Superuser realm policy (-3) and system (-100) retain their authority.
       addIssuanceDeny(body, "admin", "ISSUE_DELEGATING", -2);
       // External membership must not inherit issuance through any other role.
       addIssuanceDeny(body, "external", "ISSUE_APPLICATION", -101);
       addIssuanceDeny(body, "external", "ISSUE_DELEGATING", -101);

       // **** Tenant Admin ***
        header = new SecurityURIHeader.Builder()
                .withIdentity("admin")         // with the role "admin"
                .withArea("*")                 // any area
                .withFunctionalDomain("*") // any domain
                .withAction("*")               // any action
                .build();

       // Create the URI that represents this "rule" where by
       // for any one with the role "user", we want to consider this rule base for
       // all resources in the b2bi realm
       SecurityURI uri = new SecurityURI(header, body);

        // Now add one for a tenant level admin
        uri = new SecurityURI(header, body);
        Rule.Builder tenantAdminbuilder = new Rule.Builder()
                .withName("tenant admin can administer the tenant records")
                .withSecurityURI(uri)
                .withAndFilterString("dataDomain.tenantId:${pTenantId}")
                .withEffect(RuleEffect.ALLOW)
                .withPriority(0)
                .withFinalRule(true);
       Rule r = tenantAdminbuilder.build();
       this.addRule(header, r);

       addUserChangesOwnPasswordRule(body);

       addAnonymousApplicationRegistrationRule("view");
       addAnonymousApplicationRegistrationRule("create");
       addAnonymousAuthenticationRule();
       addApplicationServiceInstallRule("install");
       addApplicationServiceInstallRule("uninstall");
       addTenantInviteIdentityRule();

    }

    private void addIssuanceDeny(SecurityURIBody body, String role, String action, int priority) {
        SecurityURIHeader header = new SecurityURIHeader.Builder().withIdentity(role)
                .withArea("SECURITY").withFunctionalDomain("CREDENTIAL_USERID_PASSWORD").withAction(action).build();
        addRule(header, new Rule.Builder().withName("Built-in " + role + " denies " + action)
                .withSecurityURI(new SecurityURI(header, body)).withEffect(RuleEffect.DENY)
                .withPriority(priority).withFinalRule(true).build());
    }

    /**
     * A person with the {@code user} role may change their own password and nobody else's. This is the
     * self-service part of the built-in user defaults removed in 00af31e7, scoped to the one action:
     * the credential must be the caller's own ({@code userId:${principalId}}). The endpoint also refuses
     * a non-admin naming another userId.
     */
    private void addUserChangesOwnPasswordRule(SecurityURIBody body) {
        SecurityURIHeader header = new SecurityURIHeader.Builder()
                .withIdentity("user")
                .withArea("security")
                .withFunctionalDomain("credential_userid_password")
                .withAction(USER_CHANGE_PASSWORD_ACTION)
                .build();
        Rule rule = new Rule.Builder()
                .withName("user can change their own password")
                .withDescription("A user may change the password of their own credential only.")
                .withSecurityURI(new SecurityURI(header, body))
                .withAndFilterString("userId:${principalId}")
                .withEffect(RuleEffect.ALLOW)
                .withPriority(0)
                .withFinalRule(true)
                .build();
        this.addRule(header, rule);
    }

    /** The action {@code POST /user/credentials/changePassword} is decided as. */
    public static final String USER_CHANGE_PASSWORD_ACTION = "changePassword";

    /** The role a tenant's invite identity holds (see TenantInviteIdentities in quantum-system-management). */
    public static final String TENANT_INVITE_ROLE = "tenant-invite";
    /** The one resource a tenant invite identity acts on: creating a credential. */
    public static final String TENANT_INVITE_AREA = "SECURITY";
    public static final String TENANT_INVITE_FUNCTIONAL_DOMAIN = "CREDENTIAL_USERID_PASSWORD";
    public static final String TENANT_INVITE_ACTION = "create";
    /** Priority of the invite grant, in the module band (100–499) that realm policies can preempt. */
    public static final int TENANT_INVITE_RULE_PRIORITY = 100;

    /**
     * A tenant's invite identity may create credentials in its own tenant, and nothing else. It is the
     * principal a tenant's new users are created as, so a record left with a blank data domain lands
     * in the tenant (not in the system domain). Only a service identity qualifies; a person holding
     * the role does not.
     */
    private void addTenantInviteIdentityRule() {
        SecurityURIHeader header = new SecurityURIHeader.Builder()
                .withIdentity(TENANT_INVITE_ROLE)
                .withArea(TENANT_INVITE_AREA)
                .withFunctionalDomain(TENANT_INVITE_FUNCTIONAL_DOMAIN)
                .withAction(TENANT_INVITE_ACTION)
                .build();

        SecurityURIBody body = new SecurityURIBody.Builder()
                .withRealm("*")
                .withOrgRefName("*")
                .withAccountNumber("*")
                .withTenantId("*")
                .withOwnerId("*")
                .withDataSegment("*")
                .build();

        Rule rule = new Rule.Builder()
                .withName("Tenant invite identity can create its tenant's users")
                .withDescription("A tenant's invite identity may create credentials in its own tenant only.")
                .withSecurityURI(new SecurityURI(header, body))
                .withPreconditionScript(SERVICE_IDENTITY_PRECONDITION)
                .withAndFilterString("dataDomain.tenantId:${pTenantId}")
                .withEffect(RuleEffect.ALLOW)
                // A domain-specific priority, not a system one: a realm policy that restricts
                // credential creation at a lower (earlier) priority still wins over this grant.
                .withPriority(TENANT_INVITE_RULE_PRIORITY)
                .withFinalRule(true)
                .build();
        this.addRule(header, rule);
    }

    /**
     * The precondition of {@link #addApplicationServiceInstallRule}: the principal is a service identity.
     * {@code pctx} is the principal binding in both scripting modes.
     */
    public static final String SERVICE_IDENTITY_PRECONDITION =
            "pctx.scope === '" + com.e2eq.framework.model.securityrules.PrincipalContext.SCOPE_SERVICE + "'";

    /**
     * Admits an application's own service identity ({@code system} role, principal scope
     * {@link com.e2eq.framework.model.securityrules.PrincipalContext#SCOPE_SERVICE}) to the
     * install and uninstall endpoints of {@code SECURITY/APPLICATION_INSTALL}. The rule only lets
     * the request reach {@code ApplicationAccessService}, which then allows exactly an install of
     * the caller's own application ({@code azp}) into a realm that application declares, and
     * refuses everything else with a typed code. A user principal holding the {@code system} role
     * is not a service identity, so the precondition leaves the rule not applicable for it.
     */
    private void addApplicationServiceInstallRule(String action) {
        SecurityURIHeader header = new SecurityURIHeader.Builder()
                .withIdentity("system")
                .withArea("SECURITY")
                .withFunctionalDomain("APPLICATION_INSTALL")
                .withAction(action)
                .build();

        SecurityURIBody body = new SecurityURIBody.Builder()
                .withRealm("*")
                .withOrgRefName("*")
                .withAccountNumber("*")
                .withTenantId("*")
                .withOwnerId("*")
                .withDataSegment("*")
                .build();

        Rule rule = new Rule.Builder()
                .withName("Application service identity can " + action + " its own application")
                .withDescription("An application's service identity may call " + action + "; ApplicationAccessService "
                        + "allows only its own application (azp) in a realm that application declares.")
                .withSecurityURI(new SecurityURI(header, body))
                .withPreconditionScript(SERVICE_IDENTITY_PRECONDITION)
                .withEffect(RuleEffect.ALLOW)
                .withPriority(0)
                .withFinalRule(true)
                .build();
        this.addRule(header, rule);
    }

    private void addAnonymousAuthenticationRule() {
        SecurityURIHeader header = new SecurityURIHeader.Builder()
                .withIdentity("ANONYMOUS")
                .withArea("SECURITY")
                .withFunctionalDomain("CREDENTIAL_USERID_PASSWORD")
                .withAction("authenticate")
                .build();

        SecurityURIBody body = new SecurityURIBody.Builder()
                .withRealm("*")
                .withOrgRefName("*")
                .withAccountNumber("*")
                .withTenantId("*")
                .withOwnerId("*")
                .withDataSegment("*")
                .build();

        Rule rule = new Rule.Builder()
                .withName("Anonymous can authenticate credentials")
                .withDescription("Public login endpoints may resolve credentials only inside the explicit authentication action.")
                .withSecurityURI(new SecurityURI(header, body))
                .withEffect(RuleEffect.ALLOW)
                .withPriority(0)
                .withFinalRule(true)
                .build();
        this.addRule(header, rule);
    }

    private void addAnonymousApplicationRegistrationRule(String action) {
        SecurityURIHeader header = new SecurityURIHeader.Builder()
                .withIdentity("ANONYMOUS")
                .withArea("SECURITY")
                .withFunctionalDomain("APPLICATION_REGISTRATION")
                .withAction(action)
                .build();

        SecurityURIBody body = new SecurityURIBody.Builder()
                .withRealm("*")
                .withOrgRefName("*")
                .withAccountNumber("*")
                .withTenantId("*")
                .withOwnerId("*")
                .withDataSegment("*")
                .build();

        Rule rule = new Rule.Builder()
                .withName("Anonymous can " + action + " registration requests")
                .withDescription("Public registration endpoints may access application-registration records through an explicit anonymous policy.")
                .withSecurityURI(new SecurityURI(header, body))
                .withEffect(RuleEffect.ALLOW)
                .withPriority(0)
                .withFinalRule(true)
                .build();
        this.addRule(header, rule);
    }

    /**
     * Clears the default system rule base and all caches (indexes and effective rules).
     * Thread-safe: uses atomic clear operations.
     */
    public void clear() {
        defaultSystemRules.clear();
        contributedRules.clear();
        builtInSystemIdentityRules.clear();
        // Clear all per-realm caches
        compiledIndexes.clear();
        baselines.clear();
        cachedEffectiveRules.clear();
        realmBuildLocks.clear();
        synchronized (evictionLock) {
            realmAccessOrder.clear();
        }
        // Legacy fields
        compiledIndex = null;
        compiledIndexRealm = null;
        clearRequestCache();
    }

    /**
     * Clears the cache for a specific realm only (both index and effective rules).
     * Other realm caches remain. Thread-safe.
     */
    public void clearCacheForRealm(String realm) {
        if (realm != null) {
            baselines.keySet().removeIf(k -> realm.equals(k.store()) || realm.equals(k.realm()));
            java.util.function.Predicate<String> matchesRealm = key -> key.equals(realm)
                    || key.startsWith(realm + "|")
                    || key.endsWith("|" + realm);
            compiledIndexes.keySet().removeIf(matchesRealm);
            cachedEffectiveRules.keySet().removeIf(matchesRealm);
            realmBuildLocks.keySet().removeIf(matchesRealm);
            synchronized (evictionLock) {
                realmAccessOrder.keySet().removeIf(matchesRealm);
            }
            // Also clear legacy single-index if it matches
            if (compiledIndexRealm != null && matchesRealm.test(compiledIndexRealm)) {
                compiledIndex = null;
                compiledIndexRealm = null;
            }
        }
        clearRequestCache();
    }

    /**
     * @deprecated Use {@link #clearCacheForRealm(String)} instead
     */
    @Deprecated
    public void clearIndexForRealm(String realm) {
        clearCacheForRealm(realm);
    }

    private volatile long policyVersion = 0L;

    public long getPolicyVersion() { return policyVersion; }

    /**
     * Reloads the default system rules and invalidates the cache for the specified realm.
     *
     * Note: Default system rules are shared across all realms, but database policies are
     * realm-specific. When a policy changes in a specific realm, we only need to invalidate
     * that realm's cache since other realms' database policies haven't changed.
     *
     * Thread-safe: Uses synchronized to ensure atomic reload of system rules.
     */
    public synchronized void reloadFromRepo(@NotNull String realm) {
        // Reset and reload default system rules only (these are shared across realms)
        // ConcurrentHashMap.clear() is atomic, safe for concurrent readers
        defaultSystemRules.clear();
        loadSystemRules();
        // Put back what modules registered at startup; the built-in rules alone are not the full set.
        for (Map.Entry<String, Rule> contributed : contributedRules) {
            defaultSystemRules.computeIfAbsent(contributed.getKey(), identity -> new ArrayList<>())
                    .add(contributed.getValue());
        }

        // Invalidate ONLY the specified realm's cache since only that realm's
        // database policies may have changed. Other realms keep their cache.
        clearCacheForRealm(realm);

        policyVersion = System.nanoTime();
        Log.infof("RuleContext: reloaded default system rules, invalidated cache for realm %s", realm);

        // Don't proactively rebuild - let it rebuild lazily on next request for this realm
        // This avoids unnecessary work if no requests come for this realm
    }

    /**
     * Invalidates ALL cached data (indexes and effective rules) across all realms.
     * Use this when a change affects all realms (e.g., system-wide policy update).
     */
    public void invalidateAllCaches() {
        compiledIndexes.clear();
        baselines.clear();
        cachedEffectiveRules.clear();
        realmBuildLocks.clear();
        synchronized (evictionLock) {
            realmAccessOrder.clear();
        }
        compiledIndex = null;
        compiledIndexRealm = null;
        policyVersion = System.nanoTime();
        clearRequestCache();
        Log.info("RuleContext: invalidated all caches");
    }

    /**
     * @deprecated Use {@link #invalidateAllCaches()} instead
     */
    @Deprecated
    public void invalidateAllIndexes() {
        invalidateAllCaches();
    }

    /**
     * Rebuilds the compiled rule index from all effective rules (system defaults + database policies).
     * Stores the index in a per-realm cache with LRU eviction when maxRealms is exceeded.
     *
     * Thread-safe: Uses per-realm locking so different realms can build concurrently,
     * but multiple threads requesting the same realm will wait for the first to complete.
     *
     * @param realm the realm to load database policies from
     * @return the built RuleIndex, or null if building failed
     */
    public RuleIndex rebuildIndex(@NotNull String realm) {
        return rebuildIndex(realm, null);
    }

    private RuleIndex rebuildIndex(String realm, String applicationId) {
        if (!indexEnabled) {
            Log.debug("RuleContext: index rebuild skipped - indexEnabled is false");
            return null;
        }

        // Get or create a lock object for this specific realm
        // This allows different realms to build indexes concurrently
        String scopeKey = policyScopeKey(realm, applicationId);
        Object realmLock = realmBuildLocks.computeIfAbsent(scopeKey, k -> new Object());

        synchronized (realmLock) {
            // Double-check: another thread may have built the index while we were waiting
            RuleIndex existingIndex = compiledIndexes.get(scopeKey);
            if (existingIndex != null) {
                Log.debugf("RuleContext: index for realm %s was built by another thread", realm);
                return existingIndex;
            }

            try {
                // Collect all rules from effective rules (defaults + database policies)
                Map<String, List<Rule>> effectiveRules;
                if (policyRepo != null) {
                    List<Policy> defaults = getDefaultSystemPolicies();
                    effectiveRules = policyRepo.getEffectiveRules(
                            policyDatastoreRealm(realm), defaults, applicationId, realm, !requireApplicationScope);
                } else {
                    effectiveRules = new HashMap<>(defaultSystemRules);
                }

                // Flatten all rules into a single collection for indexing
                List<Rule> allRules = new ArrayList<>();
                for (List<Rule> ruleList : effectiveRules.values()) {
                    if (ruleList != null) {
                        allRules.addAll(ruleList);
                    }
                }

                // Build the index (this is the expensive operation)
                RuleIndex newIndex = RuleIndex.build(allRules);

                // Store in per-realm cache (atomic put)
                compiledIndexes.put(scopeKey, newIndex);

                // Update LRU tracking and handle eviction
                synchronized (evictionLock) {
                    // LinkedHashMap with accessOrder=true automatically moves accessed entries to end
                    realmAccessOrder.put(scopeKey, Boolean.TRUE);

                    // Evict oldest entries if we exceed maxRealms
                    if (realmAccessOrder.size() > indexMaxRealms) {
                        Iterator<String> it = realmAccessOrder.keySet().iterator();
                        while (it.hasNext() && realmAccessOrder.size() > indexMaxRealms) {
                            String oldestRealm = it.next();
                            if (!oldestRealm.equals(scopeKey)) {
                                it.remove();
                                compiledIndexes.remove(oldestRealm);
                                realmBuildLocks.remove(oldestRealm);
                                Log.debugf("RuleContext: evicted index for realm %s (LRU)", oldestRealm);
                            }
                        }
                    }
                }

                // Update legacy single-index fields for backward compatibility
                compiledIndex = newIndex;
                compiledIndexRealm = scopeKey;

                Log.infof("RuleContext: rebuilt compiled index with %d rules for realm %s (cached realms: %d)",
                    allRules.size(), realm, compiledIndexes.size());
                return newIndex;
            } catch (Exception e) {
                Log.warnf(e, "RuleContext: failed to rebuild index for realm %s; index will remain null", realm);
                compiledIndexes.remove(scopeKey);
                synchronized (evictionLock) {
                    realmAccessOrder.remove(scopeKey);
                }
                compiledIndex = null;
                compiledIndexRealm = null;
                return null;
            }
        }
    }

    /**
     * Adds a rule to the default system rule base
     *
     * @param key  the header that will be used to match against and determine if the rule is applicable or not
     * @param rule the rule itself
     */
    public void addRule(@NotNull @Valid SecurityURIHeader key, @Valid @NotNull Rule rule) {
        fireVocabularyCheck(key, rule);
        // Store rules by identity in default system rules
        List<Rule> list = defaultSystemRules.get(key.getIdentity());

        if (list == null) {
            list = new ArrayList<Rule>();
            defaultSystemRules.put(key.getIdentity(), list);
        }

        list.add(rule);
        if (!loadingSystemRules.get()) {
            contributedRules.add(Map.entry(key.getIdentity(), rule));
        }

    }

    /**
     * Synchronously notifies vocabulary observers (ontology policy bridge);
     * an observer exception propagates and rejects the rule registration.
     */
    private void fireVocabularyCheck(SecurityURIHeader key, Rule rule) {
        if (ruleVocabularyCheckEvent == null) {
            return; // constructed outside CDI (tests)
        }
        if (bootstrapping) {
            // @PostConstruct hydration of system rules: firing here would re-enter
            // this bean's construction via the observer's realm-scoped lookups (see
            // the bootstrapping field). System rules carry no vocabulary to validate.
            return;
        }
        List<String> sources = new ArrayList<>(4);
        if (rule.getPreconditionScript() != null) sources.add(rule.getPreconditionScript());
        if (rule.getPostconditionScript() != null) sources.add(rule.getPostconditionScript());
        if (rule.getAndFilterString() != null) sources.add(rule.getAndFilterString());
        if (rule.getOrFilterString() != null) sources.add(rule.getOrFilterString());
        ruleVocabularyCheckEvent.fire(
                new com.e2eq.framework.model.securityrules.RuleVocabularyCheck(
                        rule.getName(), sources, key.getArea(), key.getFunctionalDomain(), key.getAction()));
    }

    /**
     * Returns all the rules for a given identity from the provided rules map
     *
     * @param identity the identity to get the rules for
     * @param rulesMap the map of rules to search in
     * @return an optional list of rules
     */
    public Optional<List<Rule>> rulesForIdentity(@NotNull String identity, Map<String, List<Rule>> rulesMap) {
        List<Rule> ruleList = rulesMap.get(identity.toLowerCase(java.util.Locale.ROOT));
        if (ruleList == null) {
            return Optional.empty();
        }
        return Optional.of(ruleList);
    }

    /**
     * Returns all the rules for a given identity from default system rules only
     *
     * @param identity the identity to get the rules for
     * @return an optional list of rules
     */
    public Optional<List<Rule>> rulesForIdentity(@NotNull String identity) {
        List<Rule> ruleList = defaultSystemRules.get(identity.toLowerCase(java.util.Locale.ROOT));
        if (ruleList == null) {
            return Optional.empty();
        }
        return Optional.of(ruleList);
    }

    /**
     * This will execute a script with a given principal and resource context, it will return true or false
     * based upon the evaluation of the script.  The script is assumed to return a boolean value
     *
     * @param pcontext the principal context
     * @param rcontext the resource context
     * @return true or false based upon the evaluation of the script
     */
    @Inject
    LabelService labelService;

    public boolean runScript(PrincipalContext pcontext, ResourceContext rcontext, String script) {
        return new RuleScriptExecutor(labelService).runScript(scriptingTimeoutMillis, pcontext, rcontext, script);
    }

    /**
     * Create a new Header from the given identity and resource context
     *
     * @param identity the identity to use for the identity in the header
     * @param rcontext the values of area, functional domain, and action to be added to header
     * @return the newly created header
     */
    public SecurityURIHeader createHeaderFor(String identity, ResourceContext rcontext) {
        // Add principal rules
        return new SecurityURIHeader.Builder()
                .withIdentity(identity)
                .withArea(rcontext.getArea())
                .withFunctionalDomain(rcontext.getFunctionalDomain())
                .withAction(rcontext.getAction())
                .build();
    }




    List<Rule> getApplicableRulesForPrincipalAndAssociatedRoles(PrincipalContext pcontext, ResourceContext rcontext) {
        // Determine the request realm
        String requestRealm = pcontext != null && pcontext.getDefaultRealm() != null
            ? pcontext.getDefaultRealm()
            : defaultRealm;
        String applicationId = resolveApplicationId(pcontext, rcontext);
        String scopeKey = policyScopeKey(requestRealm, applicationId);

        // If the compiled index is enabled, try to use per-realm cached index
        if (indexEnabled) {
            // Check per-realm cache first (atomic get from ConcurrentHashMap)
            RuleIndex realmIndex = compiledIndexes.get(scopeKey);

            if (realmIndex == null) {
                // No cached index for this realm - rebuild it
                // rebuildIndex handles its own locking per-realm
                Log.debugf("RuleContext: no cached index for realm=%s, building...", requestRealm);
                realmIndex = rebuildIndex(requestRealm, applicationId);
            } else {
                // Update LRU tracking for cache hit (lightweight operation)
                synchronized (evictionLock) {
                    // LinkedHashMap with accessOrder=true moves entry to end on access
                    realmAccessOrder.get(scopeKey);
                }
            }

            if (realmIndex != null) {
                Log.debugf("RuleContext: using cached index for realm=%s", requestRealm);
                try {
                    return realmIndex.getApplicableRules(pcontext, rcontext);
                } catch (Throwable t) {
                    Log.warn("RuleContext: compiled index lookup failed; falling back to list scan", t);
                }
            }
        }

        // Legacy/fallback behavior: get fresh effective rules and gather by identity/roles
        Map<String, List<Rule>> effectiveRules = getEffectiveRulesForRequest(pcontext, rcontext);

        // Legacy behavior: gather rules by identity and roles, then sort by priority
        List<Rule> applicableRules = new ArrayList<Rule>();
        // get the header for this pcontext and rcontext we are going to be comparing.
        SecurityURIHeader h = createHeaderFor(pcontext.getUserId(), rcontext);

        // find the rules that match this header
        Optional<List<Rule>> identityRules = rulesForIdentity(h.getIdentity(), effectiveRules);

        if (identityRules.isPresent()) {
            applicableRules.addAll(identityRules.get());
        }

        // Add role rules
        for (String role : pcontext.getRoles()) {
            identityRules = rulesForIdentity(role, effectiveRules);
            if (identityRules.isPresent()) {
                applicableRules.addAll(identityRules.get());
            }
        }

        if (!applicableRules.isEmpty()) {
            // order the rules by priority if there are more than one.
            if (applicableRules.size() > 1) {
                Ordering<Rule> orderingByPriority = new Ordering<Rule>() {
                    @Override
                    public int compare(Rule r1, Rule r2) {
                        return r1.getPriority() - r2.getPriority();
                    }
                };
                applicableRules.sort(orderingByPriority);
            }
        }
        return applicableRules;
    }

    /**
     * Builds the set of effective identities for a principal.
     * This includes the userId and all roles (from token, credential, UserGroup).
     * Used to filter database queries for policies.
     *
     * Wildcard matching for area/domain/action in the SecurityURI is handled at rule
     * evaluation time via WildCardMatcher, not at the database query level.
     *
     * @param pcontext the principal context
     * @return set of identities to query for
     */
    private java.util.Set<String> buildEffectiveIdentities(PrincipalContext pcontext) {
        java.util.Set<String> identities = new java.util.HashSet<>();
        if (pcontext != null) {
            if (pcontext.getUserId() != null && !pcontext.getUserId().isBlank()) {
                identities.add(pcontext.getUserId().toLowerCase(java.util.Locale.ROOT));
            }
            if (pcontext.getRoles() != null) {
                for (String role : pcontext.getRoles()) {
                    if (role != null && !role.isBlank()) {
                        identities.add(role.toLowerCase(java.util.Locale.ROOT));
                    }
                }
            }
        }
        return identities;
    }

    /**
     * Gets effective rules for the current request, using cached data when available.
     * This method is used by the legacy (non-index) path and caches results per-realm
     * to avoid hitting the database on every request.
     *
     * When realmCacheEnabled=false, queries only fetch policies matching the user's
     * effective identities (userId + roles), reducing memory usage and database load.
     *
     * Thread-safe: Uses per-realm locking for cache building.
     */
    private Map<String, List<Rule>> getEffectiveRulesForRequest(PrincipalContext pcontext, ResourceContext rcontext) {
        // In test contexts without CDI, fall back to in-memory rules only
        if (policyRepo == null) {
            return new HashMap<>(defaultSystemRules);
        }

        String realm = pcontext != null && pcontext.getDefaultRealm() != null
            ? pcontext.getDefaultRealm()
            : defaultRealm;
        String applicationId = resolveApplicationId(pcontext, rcontext);
        String scopeKey = policyScopeKey(realm, applicationId);

        // If realm caching is disabled, fetch only rules matching this user's identities
        if (!realmCacheEnabled) {
            java.util.Set<String> identities = buildEffectiveIdentities(pcontext);
            List<Policy> defaults = getDefaultSystemPolicies();
            if (Log.isDebugEnabled()) {
                Log.debugf("RuleContext: realm cache disabled, fetching rules for userId=%s, roles=%s, identities=%s in realm=%s",
                    pcontext != null ? pcontext.getUserId() : "null",
                    pcontext != null ? java.util.Arrays.toString(pcontext.getRoles()) : "null",
                    identities, realm);
            }
            Map<String, List<Rule>> result = policyRepo.getEffectiveRulesForIdentities(
                    policyDatastoreRealm(realm), defaults, identities,
                    applicationId, realm, !requireApplicationScope);
            if (Log.isDebugEnabled()) {
                Log.debugf("RuleContext: getEffectiveRulesForIdentities returned %d identity->rules mappings: %s",
                    result.size(), result.keySet());
            }
            return result;
        }

        // Check cache first
        Map<String, List<Rule>> cached = cachedEffectiveRules.get(scopeKey);
        if (cached != null) {
            // Update LRU tracking for cache hit
            synchronized (evictionLock) {
                realmAccessOrder.get(scopeKey);
            }
            return cached;
        }

        // Cache miss - need to build. Use per-realm lock to prevent duplicate work
        Object realmLock = realmBuildLocks.computeIfAbsent(scopeKey, k -> new Object());

        synchronized (realmLock) {
            // Double-check after acquiring lock
            cached = cachedEffectiveRules.get(scopeKey);
            if (cached != null) {
                return cached;
            }

            // Fetch from database
            List<Policy> defaults = getDefaultSystemPolicies();
            Map<String, List<Rule>> effectiveRules = policyRepo.getEffectiveRules(
                    policyDatastoreRealm(realm), defaults, applicationId, realm, !requireApplicationScope);

            // Store in cache
            cachedEffectiveRules.put(scopeKey, effectiveRules);

            // Update LRU tracking and handle eviction
            synchronized (evictionLock) {
                realmAccessOrder.put(scopeKey, Boolean.TRUE);

                // Evict oldest entries if we exceed maxRealms
                if (realmAccessOrder.size() > indexMaxRealms) {
                    Iterator<String> it = realmAccessOrder.keySet().iterator();
                    while (it.hasNext() && realmAccessOrder.size() > indexMaxRealms) {
                        String oldestRealm = it.next();
                        if (!oldestRealm.equals(scopeKey)) {
                            it.remove();
                            cachedEffectiveRules.remove(oldestRealm);
                            compiledIndexes.remove(oldestRealm);
                            realmBuildLocks.remove(oldestRealm);
                            Log.debugf("RuleContext: evicted cache for realm %s (LRU)", oldestRealm);
                        }
                    }
                }
            }

            Log.debugf("RuleContext: cached effective rules for realm %s", realm);
            return effectiveRules;
        }
    }


    /**
     * This will check the rules for the given principal and resource context, it assumes a DENY final effect.
     *
     * @param pcontext the principal context
     * @param rcontext the resource context
     * @return
     */
    public SecurityCheckResponse checkRules( PrincipalContext pcontext,  ResourceContext rcontext) {
       Objects.requireNonNull(pcontext, "pcontext is required to be non null ");
       Objects.requireNonNull(rcontext, "rcontext is required to be non null ");
        return checkRules(pcontext, rcontext, null, null, RuleEffect.DENY);
    }

    /**
     * @param pcontext the context that represents the main user making the request
     * @param rcontext the resource that the user wants to take an action on
     * @param defaultFinalEffect the default effect that we start out with.  This typically can start out with DENY and then rules add
     *                           permissions, but sometimes we want to assume ALLOW and just remove permissions. This parameter determines
     *                           this default behavior.
     * @return
     */
    public SecurityCheckResponse checkRules(@Valid @NotNull PrincipalContext pcontext, @Valid @NotNull ResourceContext rcontext, @NotNull RuleEffect defaultFinalEffect) {
        return checkRules(pcontext, rcontext, null, null, defaultFinalEffect);
    }

    /**
     * New overload that allows in-memory filter applicability evaluation for a concrete resource instance.
     * Existing signatures delegate to this with nulls to preserve behavior when modelClass/resource are not supplied.
     */
    public SecurityCheckResponse checkRules(
            @Valid @NotNull PrincipalContext pcontext,
            @Valid @NotNull ResourceContext rcontext,
            Class<? extends UnversionedBaseModel> modelClass,
            Object resourceInstance,
            @NotNull RuleEffect defaultFinalEffect) {

        boolean baselineEnabled = baselineReporter != null && baselineReporter.enabled();
        boolean strictBaseline = baselineEnabled && baselineReporter.strict();
        Optional<Baseline> resolvedBaseline = Optional.empty();
        if (baselineEnabled) {
            try {
                resolvedBaseline = baseline(pcontext, rcontext);
            } catch (RuntimeException failure) {
                if (strictBaseline) throw failure;
                Log.warn("Policy baseline reporting failed; decision remains unchanged", failure);
            }
        }
        RuleEffect initialEffect = strictBaseline ? resolvedBaseline.map(Baseline::effect).orElse(RuleEffect.DENY) : defaultFinalEffect;
        AuthorizationProvider authorizationProvider = decidingProvider();
        if (authorizationProvider != null) {
            if (strictBaseline && resolvedBaseline.isEmpty()) return missingBaseline(pcontext, rcontext);
            SecurityCheckResponse delegated = authorizationProvider.checkRules(
                    pcontext,
                    rcontext,
                    modelClass == null ? null : modelClass.getName(),
                    resourceInstance,
                    initialEffect,
                    getEvalModeForThread());
            if (delegated == null) {
                throw new IllegalStateException(
                        "Authorization provider returned no decision: " + authorizationProvider.getName());
            }
            finishBaseline(delegated, pcontext, rcontext, resolvedBaseline, baselineEnabled, strictBaseline, defaultFinalEffect);
            return delegated;
        }

        // Request-scope memoization: return cached result if enabled and present
        if (requestCacheEnabled && !shouldSkipRequestCache()) {
            try {
                initRequestCacheIfAbsent();
                String key = buildPermissionCacheKey(pcontext, rcontext, defaultFinalEffect);
                SecurityCheckResponse cached = RuleContextRequestCache.get(key);
                if (cached != null) {
                    if (Log.isDebugEnabled()) {
                        Log.debugf("RuleContext.checkRules cache hit for user=%s area=%s domain=%s action=%s",
                                pcontext != null ? pcontext.getUserId() : "<anon>",
                                rcontext != null ? rcontext.getArea() : "<area>",
                                rcontext != null ? rcontext.getFunctionalDomain() : "<domain>",
                                rcontext != null ? rcontext.getAction() : "<action>");
                    }
                    return cached;
                }
            } catch (Throwable t) {
                // ignore cache issues and proceed
            }
        }

        if (Log.isDebugEnabled()) {
            Log.debug("####  checking Permissions for pcontext:" + pcontext.toString() + " resource context:" + rcontext.toString());
        }

        // Create a response to show how we came to the conclusion
        SecurityCheckResponse response = new SecurityCheckResponse(pcontext, rcontext);


        // the final effect is defined by the defaultFinalEffect being passed in.
        // typically this will be DENY unless we have rules that allow it.
        // the rule base will have a default set in it.
        response.setFinalEffect(initialEffect);
        response.setDecidedBy(SecurityCheckResponse.DecidedBy.DEFAULT);

        // Get the applicable rules for this pcontext and rcontext this will include
        // the roles associated with the pcontext
        List<Rule> applicableRules = getApplicableRulesForPrincipalAndAssociatedRoles(pcontext, rcontext);
        if (strictBaseline && resolvedBaseline.isEmpty()) {
            // Only the unchanged built-in system identity rules can decide without a declaration.
            applicableRules = applicableRules.stream().filter(builtInSystemIdentityRules::contains).toList();
        }

        if (Log.isDebugEnabled()) {
            Log.debug("Applicable rules:" + applicableRules.size());
            if (applicableRules.size() > 0) {
               for (Rule r : applicableRules) {
                    Log.debug("  " + r.toString());
               }
            } else {
               Log.warnf("No rules found for pcontext:%s and rcontext:%s", pcontext.toString(), rcontext.toString());
            }
        }

        // expand the set of uri's for this pcontext and rcontext and save it for debug purposes into the response
        // not this is not used in the logic that follows and is just for debug
        // TODO refactor getApplicableRules to take in the expanded set of uri's that way its only calculated once
        List<SecurityURI> expandedUris = expandURIPrincipalIdentities(pcontext, rcontext);
        response.getApplicableSecurityURIs().addAll(expandedUris);

        if (Log.isDebugEnabled()) {
            Log.debug("");
            Log.debug("--- Extended Applicable rules:" + applicableRules.size());
        }

        // iterate over all the applicable rules
        // Track a SCOPED candidate when rules match but constraints (filters/scripts) are not evaluated
        RuleEffect scopedCandidateEffect = null;
        List<com.e2eq.framework.model.securityrules.SecurityCheckResponse.RuleFilterInfo> scopedFilterInfos = new ArrayList<>();
        String scopedScriptDetail = null;
        String scopedCandidateRuleName = null;
        Integer scopedCandidateRulePriority = null;
        Boolean scopedCandidateRuleFinal = null;
        int scopedCandidateScore = -1; // prefer filters(2) > script(1) > none(0)
        boolean complete = false;
        for (Rule r : applicableRules) {
            // record the rule we are evaluating for debug purposes
            response.getEvaluatedRules().add(r);

            if (Log.isDebugEnabled()) {
                Log.debug(" rule:" + r.getName() + "compared to uris:" + expandedUris.size());
            }

            // for each uri in the expanded set of uris which includes the principal userId and associated roles
            for (SecurityURI uri : expandedUris) {

                if (Log.isDebugEnabled()) {
                    Log.debug("Comparing:" + uri.uriString());
                    Log.debug("To ruleName:" + r.getName() + " URI:" + r.getSecurityURI().uriString());
                    Log.debug("");
                }

                // compare the uri to the rule uri to see if it matches ie. the rule is applicable
                if (WildCardMatcher.wildcardMatch(uri.uriString(), r.getSecurityURI().uriString(),
                        IOCase.INSENSITIVE)) {
                    // the rule is applicable.  Check the precondition and post conditions scripts
                    RuleResult result = new RuleResult(r);
                    MatchEvent matchEvent =
                            MatchEvent.builder()
                                    .principalUriString(uri.uriString())
                                    .ruleUriString(r.getSecurityURI().uriString())
                                    .ruleName(r.getName())
                                    .matched(true)
                                    .difference(StringUtils.difference(uri.uriString(), r.getSecurityURI().uriString()))
                                    .build();

                    // Capture eval mode (may be provided by evalMode overload via TL)
                    com.e2eq.framework.model.securityrules.EvalMode evalMode = getEvalModeForThread();

                    // 1) Evaluate precondition if present; a false result makes this rule NOT_APPLICABLE
                    if (r.getPreconditionScript() != null && !r.getPreconditionScript().isBlank()) {
                        boolean preOk = false;
                        try {
                            preOk = runScript(pcontext, rcontext, r.getPreconditionScript());
                        } catch (Throwable t) {
                            // Treat failures as false and continue; script engines can throw
                            Log.warnf(t, "Precondition script failed for rule '%s'", r.getName());
                            preOk = false;
                        }
                        matchEvent.setPreScript(r.getPreconditionScript());
                        matchEvent.setPreScriptResult(preOk);
                        if (!preOk) {
                            // Mark this rule as not applicable and move on to next rule (skip effect/postcondition)
                            result.setDeterminedEffect(RuleDeterminedEffect.NOT_APPLICABLE);
                            // Record NA reason (precondition)
                            response.getNotApplicable().add(
                                    new com.e2eq.framework.model.securityrules.SecurityCheckResponse.NotApplicableInfo(
                                            r.getName(), "PRECONDITION", "Precondition evaluated to false or failed"));
                            response.getMatchedRuleResults().add(result);
                            response.getMatchEvents().add(matchEvent);
                            // Move to next rule entirely
                            // Break out of URI loop and signal outer loop to continue
                            complete = false; // no finality triggered
                            // break inner loop and proceed to next rule
                            break;
                        }
                    }

                    // 2) Policy-driven handling when no resource provided for non-LIST actions and rule has filters
                    boolean noResourceProvided = (resourceInstance == null);
                    boolean ruleHasFilters = StringUtils.isNotBlank(r.getAndFilterString()) || StringUtils.isNotBlank(r.getOrFilterString());
                    boolean ruleHasPostScript = (r.getPostconditionScript() != null && !r.getPostconditionScript().isBlank());
                    boolean isListAction = "list".equalsIgnoreCase(rcontext.getAction());
                    boolean strictSkipPost = false;
                    if (noResourceProvided && ruleHasFilters && !isListAction) {
                        // Determine policy from configuration; default is DEFER to preserve legacy behavior in tests
                        String policy = getNoResourceFilterPolicy();
                        boolean conservativeNA = "CONSERVATIVE_NA".equalsIgnoreCase(policy);

                        matchEvent.setFilterAndString(r.getAndFilterString());
                        matchEvent.setFilterOrString(r.getOrFilterString());
                        matchEvent.setFilterJoinOp(r.getJoinOp() != null ? r.getJoinOp().name() : "AND");
                        matchEvent.setFilterEvaluated(false);
                        matchEvent.setFilterResult(null);

                        // STRICT mode overrides conservative/DEFER behavior to surface SCOPED instead of NA
                        if (evalMode == com.e2eq.framework.model.securityrules.EvalMode.STRICT) {
                            matchEvent.setFilterReason("No resource provided; STRICT mode ⇒ SCOPED candidate");
                            response.setFilterConstraintsPresent(true);
                            response.getFilterConstraints().add(
                                    new SecurityCheckResponse.RuleFilterInfo(
                                            r.getName(),
                                            r.getAndFilterString(),
                                            r.getOrFilterString(),
                                            r.getJoinOp() != null ? r.getJoinOp().name() : "AND"
                                    )
                            );
                            // Record/upgrade SCOPED candidate (prefer richer constraints then priority)
                            {
                                int score = ruleHasFilters ? 2 : (ruleHasPostScript ? 1 : 0);
                                boolean replace = (scopedCandidateRuleName == null)
                                        || (score > scopedCandidateScore)
                                        || (score == scopedCandidateScore && r.getPriority() < (scopedCandidateRulePriority != null ? scopedCandidateRulePriority : Integer.MAX_VALUE));
                                if (replace) {
                                    scopedCandidateEffect = r.getEffect();
                                    scopedFilterInfos.clear();
                                    scopedFilterInfos.add(new SecurityCheckResponse.RuleFilterInfo(
                                            r.getName(), r.getAndFilterString(), r.getOrFilterString(),
                                            r.getJoinOp() != null ? r.getJoinOp().name() : "AND"));
                                    scopedScriptDetail = ruleHasPostScript ? r.getPostconditionScript() : null;
                                    scopedCandidateRuleName = r.getName();
                                    scopedCandidateRulePriority = r.getPriority();
                                    scopedCandidateRuleFinal = r.isFinalRule();
                                    scopedCandidateScore = score;
                                }
                            }
                            // In STRICT with no resource, do not evaluate postconditions for this rule
                            strictSkipPost = true;
                        } else if (conservativeNA) {
                            // Mark NOT_APPLICABLE to err on the side of safety when we cannot evaluate filters
                            matchEvent.setFilterReason("No resource provided; policy=CONSERVATIVE_NA");
                            result.setDeterminedEffect(RuleDeterminedEffect.NOT_APPLICABLE);
                            // Record NA reason (policy / filter without resource)
                            response.getNotApplicable().add(
                                    new com.e2eq.framework.model.securityrules.SecurityCheckResponse.NotApplicableInfo(
                                            r.getName(), "FILTER", "No resource provided; conservative NA policy"));
                            response.getMatchedRuleResults().add(result);
                            response.getMatchEvents().add(matchEvent);
                            complete = false;
                            break;
                        } else {
                            // DEFER policy: do not suppress; surface constraints and proceed as legacy behavior
                            matchEvent.setFilterReason("No resource provided; policy=DEFER");
                            response.setFilterConstraintsPresent(true);
                            response.getFilterConstraints().add(
                                    new SecurityCheckResponse.RuleFilterInfo(
                                            r.getName(),
                                            r.getAndFilterString(),
                                            r.getOrFilterString(),
                                            r.getJoinOp() != null ? r.getJoinOp().name() : "AND"
                                    )
                            );
                            // Consider SCOPED candidate with selection heuristic
                            {
                                int score = ruleHasFilters ? 2 : (ruleHasPostScript ? 1 : 0);
                                boolean replace = (scopedCandidateRuleName == null)
                                        || (score > scopedCandidateScore)
                                        || (score == scopedCandidateScore && r.getPriority() < (scopedCandidateRulePriority != null ? scopedCandidateRulePriority : Integer.MAX_VALUE));
                                if (replace) {
                                    scopedCandidateEffect = r.getEffect();
                                    scopedFilterInfos.clear();
                                    scopedFilterInfos.add(new SecurityCheckResponse.RuleFilterInfo(
                                            r.getName(), r.getAndFilterString(), r.getOrFilterString(),
                                            r.getJoinOp() != null ? r.getJoinOp().name() : "AND"));
                                    scopedScriptDetail = ruleHasPostScript ? r.getPostconditionScript() : null;
                                    scopedCandidateRuleName = r.getName();
                                    scopedCandidateRulePriority = r.getPriority();
                                    scopedCandidateRuleFinal = r.isFinalRule();
                                    scopedCandidateScore = score;
                                }
                            }
                            // continue without breaking; postconditions/effects apply
                        }
                    }

                    // For LIST without a resource, do not suppress; signal constraints on the response
                    if (noResourceProvided && ruleHasFilters && isListAction) {
                        response.setFilterConstraintsPresent(true);
                        response.getFilterConstraints().add(
                                new SecurityCheckResponse.RuleFilterInfo(
                                        r.getName(),
                                        r.getAndFilterString(),
                                        r.getOrFilterString(),
                                        r.getJoinOp() != null ? r.getJoinOp().name() : "AND"
                                )
                        );
                        {
                            int score = ruleHasFilters ? 2 : (ruleHasPostScript ? 1 : 0);
                            boolean replace = (scopedCandidateRuleName == null)
                                    || (score > scopedCandidateScore)
                                    || (score == scopedCandidateScore && r.getPriority() < (scopedCandidateRulePriority != null ? scopedCandidateRulePriority : Integer.MAX_VALUE));
                            if (replace) {
                                scopedCandidateEffect = r.getEffect();
                                scopedFilterInfos.clear();
                                scopedFilterInfos.add(new SecurityCheckResponse.RuleFilterInfo(
                                        r.getName(), r.getAndFilterString(), r.getOrFilterString(),
                                        r.getJoinOp() != null ? r.getJoinOp().name() : "AND"));
                                scopedScriptDetail = ruleHasPostScript ? r.getPostconditionScript() : null;
                                scopedCandidateRuleName = r.getName();
                                scopedCandidateRulePriority = r.getPriority();
                                scopedCandidateRuleFinal = r.isFinalRule();
                                scopedCandidateScore = score;
                            }
                        }
                        // Continue as usual (postcondition/effect)
                    }

                    // 3) NEW: Filter applicability evaluation (optional, non-blocking)
                    // If modelClass/resourceInstance are provided, attempt in-memory evaluation of rule filter strings.
                    Optional<Boolean> filterOk = Optional.empty();
                    try {
                        // Only run evaluator when a concrete resource instance is provided.
                        if (resourceInstance != null) {
                            filterOk = evaluateFilterApplicability(pcontext, rcontext, r, modelClass, resourceInstance, matchEvent);
                            // STRICT mode: if evaluator could not run (empty) for a rule with filters,
                            // do NOT force SCOPED candidate here; proceed with normal postcondition/effect evaluation
                            // so that a concrete resource can still yield an EXACT decision.
                        } else {
                            // Evaluator skipped in no-resource context; preserve legacy behavior
                            if (matchEvent != null) {
                                matchEvent.setFilterEvaluated(false);
                                matchEvent.setFilterResult(null);
                                if (matchEvent.getFilterReason() == null) {
                                    matchEvent.setFilterReason("Evaluator skipped: no resource instance");
                                }
                            }
                        }
                    } catch (Throwable t) {
                        // Never block; treat as not evaluated
                        if (Log.isDebugEnabled()) {
                            Log.debugf(t, "Filter applicability evaluation failed for rule '%s'", r.getName());
                        }
                    }

                    if (filterOk.isPresent() && !filterOk.get()) {
                        // Mark NOT_APPLICABLE due to filter mismatch; proceed to next rule
                        result.setDeterminedEffect(RuleDeterminedEffect.NOT_APPLICABLE);
                        response.getNotApplicable().add(
                                new com.e2eq.framework.model.securityrules.SecurityCheckResponse.NotApplicableInfo(
                                        r.getName(), "FILTER", "Filter evaluation returned false"));
                        response.getMatchedRuleResults().add(result);
                        response.getMatchEvents().add(matchEvent);
                        complete = false;
                        break;
                    }

                    // 4) Postcondition (as previously implemented, but guard against script errors)
                    if (strictSkipPost) {
                        // In STRICT + no-resource (or evaluator unavailable), treat as inconclusive: mark NA for rule result
                        result.setDeterminedEffect(RuleDeterminedEffect.NOT_APPLICABLE);
                        response.getMatchedRuleResults().add(result);
                        response.getMatchEvents().add(matchEvent);
                        // Do not apply effect or finality; continue scanning for EXACT decisions
                        continue;
                    }
                    if (r.getPostconditionScript() != null && !r.getPostconditionScript().isBlank()) {
                        boolean scriptResult = false;
                        try {
                            scriptResult = runScript(pcontext, rcontext, r.getPostconditionScript());
                        } catch (Throwable t) {
                            // Treat failures as false and continue; likely due to missing resource-only data
                            if (Log.isDebugEnabled()) {
                                Log.debugf(t, "Postcondition script failed for rule '%s'", r.getName());
                            }
                            scriptResult = false;
                            // If we could not execute postcondition (e.g., missing resource), capture a SCOPED candidate
                            if (noResourceProvided) {
                                int score = ruleHasFilters ? 2 : (ruleHasPostScript ? 1 : 0);
                                boolean replace = (scopedCandidateRuleName == null)
                                        || (score > scopedCandidateScore)
                                        || (score == scopedCandidateScore && r.getPriority() < (scopedCandidateRulePriority != null ? scopedCandidateRulePriority : Integer.MAX_VALUE));
                                if (replace) {
                                    scopedCandidateEffect = r.getEffect();
                                    scopedScriptDetail = r.getPostconditionScript();
                                    scopedCandidateRuleName = r.getName();
                                    scopedCandidateRulePriority = r.getPriority();
                                    scopedCandidateRuleFinal = r.isFinalRule();
                                    scopedCandidateScore = score;
                                    // filters might be absent here; keep existing list (script-only)
                                }
                            }
                        }
                        matchEvent.setPostScript(r.getPostconditionScript());
                        matchEvent.setPostScriptResult(scriptResult);
                        if (scriptResult) {
                            result.setDeterminedEffect(RuleDeterminedEffect.valueOf(r.getEffect()));
                            response.setFinalEffect(r.getEffect());
                            response.setDecidedBy(SecurityCheckResponse.DecidedBy.RULE);
                            // EXACT: record winning rule metadata
                            response.setWinningRuleName(r.getName());
                            response.setWinningRulePriority(r.getPriority());
                            response.setWinningRuleFinal(r.isFinalRule());
                        } else {
                            result.setDeterminedEffect(RuleDeterminedEffect.NOT_APPLICABLE);
                            response.getNotApplicable().add(
                                    new com.e2eq.framework.model.securityrules.SecurityCheckResponse.NotApplicableInfo(
                                            r.getName(), "POSTCONDITION", "Postcondition evaluated to false or failed"));
                        }
                    } else {
                        result.setDeterminedEffect(RuleDeterminedEffect.valueOf(r.getEffect()));
                        response.setFinalEffect(r.getEffect());
                        response.setDecidedBy(SecurityCheckResponse.DecidedBy.RULE);
                        // EXACT (no post script): record winning rule
                        response.setWinningRuleName(r.getName());
                        response.setWinningRulePriority(r.getPriority());
                        response.setWinningRuleFinal(r.isFinalRule());
                    }

                    response.getMatchedRuleResults().add(result);
                    response.getMatchEvents().add(matchEvent);

                    if (r.isFinalRule()) {
                        complete = true;
                        break;
                    }
                } else {
                    String difference = StringUtils.difference(uri.uriString(), r.getSecurityURI().uriString());
                    if (Log.isDebugEnabled()) {
                       Log.debug("Comparing:");
                       Log.debug(uri.uriString());
                       Log.debug(r.getSecurityURI().uriString());
                    }
                    response.getMatchEvents().add(
                            MatchEvent.builder()
                                    .principalUriString(uri.uriString())
                                    .ruleUriString(r.getSecurityURI().uriString())
                                    .ruleName(r.getName())
                                    .matched(false)
                                    .difference(difference)
                                    .build());
                    if (Log.isDebugEnabled()) {
                        Log.debug(" >>>  Difference:" + difference);
                    } else {
                       Log.debug(">>> MATCH");
                    }
                }

            }
            if (Log.isDebugEnabled()) {
                Log.debug("");
                Log.debug(" -- Matched Rules:");
                for (RuleResult result : response.getMatchedRuleResults()) {
                    Log.debug("  " + result.getRule().getName() + " " + result.getDeterminedEffect());
                }
            }
            if (complete) {
                break;
            }
        }

        // If no EXACT decision was produced but we recorded a SCOPED candidate, surface it
        try {
            boolean anyMatchedNonNA = false;
            if (response.getMatchedRuleResults() != null && !response.getMatchedRuleResults().isEmpty()) {
                for (RuleResult rr : response.getMatchedRuleResults()) {
                    if (rr.getDeterminedEffect() != RuleDeterminedEffect.NOT_APPLICABLE) {
                        anyMatchedNonNA = true;
                        break;
                    }
                }
            }
            if (!anyMatchedNonNA && scopedCandidateEffect != null) {
                // Determine current eval mode to maintain backward compatibility
                com.e2eq.framework.model.securityrules.EvalMode mode = getEvalModeForThread();
                // Always set a SCOPED decision view for clients
                response.setDecision(scopedCandidateEffect.name());
                response.setDecisionScope("SCOPED");
                response.setScopedConstraintsPresent(true);
                // Populate scoped constraints from captured filter infos
                if (scopedFilterInfos != null) {
                    for (com.e2eq.framework.model.securityrules.SecurityCheckResponse.RuleFilterInfo info : scopedFilterInfos) {
                        response.getScopedConstraints().add(new com.e2eq.framework.model.securityrules.SecurityCheckResponse.ScopedConstraint(
                                "FILTER",
                                (info.getAndFilterString() != null && !info.getAndFilterString().isBlank()) ? info.getAndFilterString() : info.getOrFilterString(),
                                info.getJoinOp()
                        ));
                    }
                }
                // Add SCRIPT constraint if present
                if (scopedScriptDetail != null && !scopedScriptDetail.isBlank()) {
                    response.getScopedConstraints().add(new com.e2eq.framework.model.securityrules.SecurityCheckResponse.ScopedConstraint(
                            "SCRIPT", scopedScriptDetail, null
                    ));
                }
                // Record winning rule metadata for SCOPED
                response.setWinningRuleName(scopedCandidateRuleName);
                response.setWinningRulePriority(scopedCandidateRulePriority);
                response.setWinningRuleFinal(scopedCandidateRuleFinal);
                // In LEGACY mode, do NOT change finalEffect (preserve historical behavior expected by tests)
                // In AUTO/STRICT modes, promote SCOPED effect to finalEffect so callers relying only on finalEffect see it.
                if (mode != com.e2eq.framework.model.securityrules.EvalMode.LEGACY) {
                    response.setFinalEffect(scopedCandidateEffect);
                    response.setDecidedBy(SecurityCheckResponse.DecidedBy.RULE);
                }
            }
        } catch (Throwable ignored) { }

        // Decorate decision fields for callers that use legacy overloads
        try {
            if (response.getDecision() == null && response.getFinalEffect() != null) {
                response.setDecision(response.getFinalEffect().name());
            }
            if (response.getEvalModeUsed() == null) {
                response.setEvalModeUsed(com.e2eq.framework.model.securityrules.EvalMode.LEGACY.name());
            }
            // Determine a simple scope: if any matched rule applied (not NA), mark EXACT; otherwise DEFAULT
            boolean anyMatchedNonNA = false;
            if (response.getMatchedRuleResults() != null && !response.getMatchedRuleResults().isEmpty()) {
                for (RuleResult rr : response.getMatchedRuleResults()) {
                    if (rr.getDeterminedEffect() != RuleDeterminedEffect.NOT_APPLICABLE) {
                        anyMatchedNonNA = true;
                        break;
                    }
                }
            }
            if (anyMatchedNonNA) {
                // If constraints were surfaced (e.g., LIST without resource), treat as SCOPED; else EXACT
                if (response.isFilterConstraintsPresent()) {
                    response.setDecisionScope("SCOPED");
                    if (response.getFilterConstraints() != null && !response.getFilterConstraints().isEmpty()) {
                        response.setScopedConstraintsPresent(true);
                        List<com.e2eq.framework.model.securityrules.SecurityCheckResponse.ScopedConstraint> sc = new ArrayList<>();
                        for (com.e2eq.framework.model.securityrules.SecurityCheckResponse.RuleFilterInfo info : response.getFilterConstraints()) {
                            String joined = info.getJoinOp();
                            if (info.getAndFilterString() != null && !info.getAndFilterString().isBlank()) {
                                sc.add(new com.e2eq.framework.model.securityrules.SecurityCheckResponse.ScopedConstraint(
                                        "FILTER", info.getAndFilterString(), joined));
                            }
                            if (info.getOrFilterString() != null && !info.getOrFilterString().isBlank()) {
                                sc.add(new com.e2eq.framework.model.securityrules.SecurityCheckResponse.ScopedConstraint(
                                        "FILTER", info.getOrFilterString(), joined));
                            }
                        }
                        response.getScopedConstraints().addAll(sc);
                    }
                } else {
                    // Respect any pre-set SCOPED scope from candidate promotion; else mark EXACT
                    if (response.getDecisionScope() == null || response.getDecisionScope().isBlank()) {
                        response.setDecisionScope("EXACT");
                    }
                }
            } else {
                // If a SCOPED candidate was promoted, keep SCOPED; else DEFAULT
                if (response.getDecisionScope() == null || response.getDecisionScope().isBlank()) {
                    response.setDecisionScope("DEFAULT");
                }
                if (response.getFinalEffect() != null) {
                    String label = (response.getFinalEffect() == RuleEffect.ALLOW) ? "NA-ALLOW" : "NA-DENY";
                    response.setNaLabel(label);
                }
            }
        } catch (Throwable ignored) { }

        if (strictBaseline && resolvedBaseline.isEmpty() && !systemRuleDecided(response)) {
            return missingBaseline(pcontext, rcontext);
        }
        finishBaseline(response, pcontext, rcontext, resolvedBaseline, baselineEnabled, strictBaseline, defaultFinalEffect);
        response.setExcludedFields(collectExcludedFieldPaths(response));

        // Store in request cache if enabled
        if (requestCacheEnabled && !shouldSkipRequestCache()) {
            try {
                String key = buildPermissionCacheKey(pcontext, rcontext, defaultFinalEffect);
                RuleContextRequestCache.put(key, response);
            } catch (Throwable ignored) {}
        }
        return response;
    }

    private void finishBaseline(SecurityCheckResponse response, PrincipalContext principal, ResourceContext resource,
                                Optional<Baseline> baseline, boolean enabled, boolean strict, RuleEffect callSite) {
        if (!enabled) return;
        boolean noRule = response.getDecidedBy() == SecurityCheckResponse.DecidedBy.DEFAULT
            && response.getMatchedRuleResults().stream().noneMatch(rr -> rr.getDeterminedEffect() != RuleDeterminedEffect.NOT_APPLICABLE);
        if (!strict) {
            if (baseline.isEmpty() || noRule) baselineReporter.decision(baselineApplication(principal),
                getRealmId(principal, resource), resource.getArea(), resource.getFunctionalDomain(), resource.getAction(),
                baseline.map(Baseline::effect).orElse(null), callSite);
            return;
        }
        if (!noRule || baseline.isEmpty()) return;
        Baseline b = baseline.get();
        response.setDecidedBy(SecurityCheckResponse.DecidedBy.BASELINE);
        response.setBaselineRef(b.ref());
        response.setFinalEffect(b.effect());
        response.setDecision(b.effect().name());
        response.setDecisionScope(b.effect() == RuleEffect.ALLOW ? "SCOPED" : "DEFAULT");
        if (b.effect() == RuleEffect.ALLOW) {
            response.setFilterConstraintsPresent(true);
            response.getFilterConstraints().add(new SecurityCheckResponse.RuleFilterInfo(b.ref(), b.scope(), null, "AND"));
            response.setScopedConstraintsPresent(true);
            response.getScopedConstraints().add(new SecurityCheckResponse.ScopedConstraint("FILTER", b.scope(), "AND"));
        }
    }

    /**
     * New overload that accepts an EvalMode to control evaluator usage and response scoping semantics.
     * Legacy overloads default to LEGACY.
     */
    public SecurityCheckResponse checkRules(
            @Valid @NotNull PrincipalContext pcontext,
            @Valid @NotNull ResourceContext rcontext,
            Class<? extends UnversionedBaseModel> modelClass,
            Object resourceInstance,
            @NotNull RuleEffect defaultFinalEffect,
            com.e2eq.framework.model.securityrules.EvalMode evalMode) {
        // Set eval mode for this thread so core evaluation can react to it
        setEvalModeForThread(evalMode != null ? evalMode : com.e2eq.framework.model.securityrules.EvalMode.LEGACY);
        // Bypass the request cache for resource-aware checks to avoid leaking SCOPED/DEFAULT across resources
        if (resourceInstance != null) RuleContextRequestCache.skipForCurrentThread();
        try {
            SecurityCheckResponse resp = checkRules(pcontext, rcontext, modelClass, resourceInstance, defaultFinalEffect);

            // Stamp eval mode used
            resp.setEvalModeUsed(getEvalModeForThread().name());

            // Ensure decision string present
            if (resp.getFinalEffect() != null && (resp.getDecision() == null || resp.getDecision().isBlank())) {
                resp.setDecision(resp.getFinalEffect().name());
            }

            if (resourceInstance == null && resp.getFinalEffect() == RuleEffect.ALLOW) {
                surfaceScopedFilterConstraints(resp);
            }

            // Ensure NA label for DEFAULT
            if ("DEFAULT".equals(resp.getDecisionScope()) && resp.getNaLabel() == null && resp.getFinalEffect() != null) {
                String label = (resp.getFinalEffect() == RuleEffect.ALLOW) ? "NA-ALLOW" : "NA-DENY";
                resp.setNaLabel(label);
            }

            // Backfill scopedConstraints from filterConstraints when SCOPED and empty (compat path)
            if ("SCOPED".equals(resp.getDecisionScope()) && (resp.getScopedConstraints() == null || resp.getScopedConstraints().isEmpty())) {
                if (resp.getFilterConstraints() != null && !resp.getFilterConstraints().isEmpty()) {
                    resp.setScopedConstraintsPresent(true);
                    List<com.e2eq.framework.model.securityrules.SecurityCheckResponse.ScopedConstraint> sc = new ArrayList<>();
                    for (com.e2eq.framework.model.securityrules.SecurityCheckResponse.RuleFilterInfo info : resp.getFilterConstraints()) {
                        String joined = info.getJoinOp();
                        if (info.getAndFilterString() != null && !info.getAndFilterString().isBlank()) {
                            sc.add(new com.e2eq.framework.model.securityrules.SecurityCheckResponse.ScopedConstraint(
                                    "FILTER", info.getAndFilterString(), joined));
                        }
                        if (info.getOrFilterString() != null && !info.getOrFilterString().isBlank()) {
                            sc.add(new com.e2eq.framework.model.securityrules.SecurityCheckResponse.ScopedConstraint(
                                    "FILTER", info.getOrFilterString(), joined));
                        }
                    }
                    resp.getScopedConstraints().addAll(sc);
                }
            }

            return resp;
        } finally {
            clearEvalModeForThread();
            RuleContextRequestCache.clearSkipForCurrentThread();
        }
    }


    /**
     * Attempt to evaluate rule filter strings as applicability constraints against a concrete resource.
     * Returns {@link Optional#of(Boolean)} when the filter predicates were successfully compiled and
     * evaluated against the provided resource facts. Returns {@link Optional#empty()} when evaluation
     * cannot be completed because required context is missing, predicate compilation is unavailable,
     * or evaluation fails. The supplied {@code matchEvent}, when present, is populated with the
     * evaluation outcome or the reason the evaluation was deferred.
     *
     * Note: We intentionally keep this non-throwing. Any failure or missing context results in Optional.empty().
     */
    public Optional<Boolean> evaluateFilterApplicability(
            PrincipalContext pcontext,
            ResourceContext rcontext,
            Rule rule,
            Class<? extends UnversionedBaseModel> modelClass,
            Object resourceInstance,
            com.e2eq.framework.model.securityrules.MatchEvent matchEvent) {
        return new RuleFilterApplicabilityEvaluator(new RuleVariableBundleResolver(resolvers, dataDomainResolvers))
                .evaluate(pcontext, rcontext, rule, modelClass, resourceInstance, matchEvent);
    }


    /**
     * Builds a list of SecurityURI for the principal and resource context.  This will expand upon the principle context
     * and get all the roles associated with the principal and add it to the list.
     *
     * @param pcontext
     * @param rcontext
     * @return
     */
    List<SecurityURI> expandURIPrincipalIdentities(@NotNull @Valid PrincipalContext pcontext, @NotNull @Valid ResourceContext rcontext) {
        List<SecurityURI> uris = new ArrayList<SecurityURI>();

        // Add the roles first because they probably will resolve first
        for (String role : pcontext.getRoles()) {
            uris.add(createURLForIdentity(role, pcontext, rcontext));
        }

        // Add the principal if role based rules don't work see if its explicitly defined
        uris.add(createURLForIdentity(pcontext.getUserId(), pcontext, rcontext));

        return uris;
    }

    /**
     * used by the expandURIPrincipalIdentities to create a SecurityURI for a given identity that mirors the
     * PrincipalContext and ResourceContext given.  Used when there are roles associated with the identity.
     *
     * @param identity the role or userId
     * @param pcontext the principal context to use to pull the realm, org, account, tenantid, and ownerId from
     * @param rcontext the resource context
     * @return
     */
    SecurityURI createURLForIdentity(@NotNull String identity, @NotNull @Valid PrincipalContext pcontext, @NotNull @Valid ResourceContext rcontext) {

        SecurityURIHeader.Builder huri = new SecurityURIHeader.Builder()
                .withIdentity(identity)
                .withArea(rcontext.getArea())
                .withFunctionalDomain(rcontext.getFunctionalDomain())
                .withAction(rcontext.getAction());


        SecurityURIBody.Builder buri = new SecurityURIBody.Builder()
                .withRealm(pcontext.getDefaultRealm())
                .withOrgRefName(pcontext.getDataDomain().getOrgRefName())
                .withAccountNumber(pcontext.getDataDomain().getAccountNum())
                .withTenantId(pcontext.getDataDomain().getTenantId())
                .withOwnerId(identity) // TODO not sure of this but here a given role would be the owner
                .withDataSegment(Integer.toString(pcontext.getDataDomain().getDataSegment()));

        buri.withResourceId(rcontext.getResourceId()); // can't be optional because its used in scripts
        SecurityURIHeader header = huri.build();
        SecurityURIBody body = buri.build();

        return new SecurityURI(header, body);
    }

    /**
     * Resolves the variable bundle (string and object variables) for the given request context by invoking
     * all AccessListResolver beans that apply. The resulting maps can be used for Morphia filters and in-memory
     * predicate compilation.
     *
     * @param pcontext the principal context containing user identity and permissions
     * @param rcontext the resource context describing the target resource
     * @param modelClass the model class being queried
     * @return a VariableBundle containing resolved string and object variables from all applicable resolvers
     */
    public MorphiaUtils.VariableBundle resolveVariableBundle(
            @Valid @NotNull(message = "Principal Context can not be null") PrincipalContext pcontext,
            @Valid @NotNull(message = "Resource Context can not be null") ResourceContext rcontext,
            Class<? extends UnversionedBaseModel> modelClass
    ) {
        return new RuleVariableBundleResolver(resolvers, dataDomainResolvers).resolveVariableBundle(pcontext, rcontext, modelClass);
    }

    /**
     * Store-agnostic governance seam for the federated query gateway (data-virtualization).
     *
     * <p>{@link #getFilters} returns Morphia {@link Filter}s keyed on a Java model class — a
     * federated SQL/REST source has no Java model. This method instead composes the governed
     * predicate as a <b>BIAPIQuery grammar STRING</b> ({@code (userQuery) && (matched rule
     * filters)}) that a non-Mongo executor can translate into its own dialect (e.g. via
     * {@code QueryToSqlListener}). It mirrors {@code getFilters}' rule matching and AND/OR
     * composition, with variables ({@code ${pTenantId}} …) substituted to concrete values.</p>
     *
     * <p><b>This FAILS CLOSED.</b> {@code getFilters} turns a matched allow-filter rule whose
     * variables cannot be resolved into a match-nothing filter; it never drops it. A federated
     * query has no model class, so here an unresolved variable
     * in a matched filter rule — or a non-ALLOW effect, or a composed string that fails to parse —
     * throws instead. Only scalar variables from the standard/custom bundle are substitutable;
     * collection-typed resolver variables (which {@code QueryToFilterListener} expands internally)
     * are not, and correctly trip the fail-closed guard.</p>
     *
     * <p>Every clause is parenthesized so a top-level {@code ||} in {@code userQuery} cannot escape
     * the policy {@code &&} (which would be a governance leak). The empty result means ALLOW with no
     * row filter and no user query — the caller may read the source unfiltered.</p>
     *
     * @param userQuery optional caller-supplied BIAPIQuery filter (null/blank = none)
     * @param pcontext  principal context
     * @param rcontext  resource context {@code (area, functionalDomain, action)} of the view
     * @return the composed governed BIAPIQuery string, or empty if there is nothing to constrain
     * @throws SecurityException if access is not ALLOW or a matched filter rule cannot be fully
     *                           resolved to concrete values
     */
    public java.util.Optional<String> getGovernedFilterString(
            String userQuery,
            @Valid @NotNull(message = "Principal Context can not be null") PrincipalContext pcontext,
            @Valid @NotNull(message = "Resource Context can not be null") ResourceContext rcontext) {
        return projectGovernedFilter(userQuery, pcontext, rcontext).filter();
    }

    /**
     * Compose the governed filter and keep the record of what produced it.
     *
     * <p>Same resolution as {@link #getGovernedFilterString}, which now delegates here so the
     * two cannot drift: a filter and an explanation of that filter derived by separate code
     * paths would eventually disagree, and a disagreement between them is an audit finding
     * rather than a bug report.
     *
     * <p>The per-rule attribution has to be captured at composition time. It cannot be
     * recovered from the returned string, which is a conjunction of substituted clauses with
     * no attribution left in it, and re-running the rules later would apply today's policy to
     * yesterday's decision.
     *
     * @return the governed filter plus its trim record
     * @throws SecurityException if access is not ALLOW or a matched filter rule cannot be fully
     *                           resolved to concrete values
     */
    public com.e2eq.framework.model.securityrules.GovernedFilterProjection projectGovernedFilter(
            String userQuery,
            @Valid @NotNull(message = "Principal Context can not be null") PrincipalContext pcontext,
            @Valid @NotNull(message = "Resource Context can not be null") ResourceContext rcontext) {

        SecurityCheckResponse response = this.checkRules(pcontext, rcontext);
        if (response.getFinalEffect() != RuleEffect.ALLOW) {
            throw new SecurityException("Federated query denied by policy for resource "
                    + rcontext.getArea() + "/" + rcontext.getFunctionalDomain() + "/" + rcontext.getAction()
                    + " (effect=" + response.getFinalEffect() + ")");
        }

        // The same matched allow-filter rule set getFilters() composes from.
        List<SecurityCheckResponse.RuleFilterInfo> filterInfos = collectMatchedAllowFilterRules(response);
        if (response.getFilterConstraints() != null) {
            for (SecurityCheckResponse.RuleFilterInfo info : response.getFilterConstraints()) {
                if (info == null) {
                    continue;
                }
                boolean alreadyPresent = filterInfos.stream().anyMatch(existing ->
                        Objects.equals(existing.getRuleName(), info.getRuleName())
                                && Objects.equals(existing.getAndFilterString(), info.getAndFilterString())
                                && Objects.equals(existing.getOrFilterString(), info.getOrFilterString())
                                && Objects.equals(existing.getJoinOp(), info.getJoinOp()));
                if (!alreadyPresent) {
                    filterInfos.add(info);
                }
            }
        }

        DataDomainResolver ddResolver = (dataDomainResolvers != null && !dataDomainResolvers.isUnsatisfied()) ? dataDomainResolvers.get() : null;
        // Variables are substituted as text, so a value is admitted only when it cannot carry query
        // syntax. A principal attribute such as "x) || (refName:y" would otherwise rewrite the
        // governed clause it is substituted into.
        java.util.Map<String, String> variableValues =
                MorphiaUtils.buildVariableBundle(pcontext, rcontext, null, null, ddResolver).strings;
        org.apache.commons.text.StringSubstitutor sub = new org.apache.commons.text.StringSubstitutor(key -> {
            String value = variableValues.get(key);
            if (value != null && !isSafeGovernedLiteral(value)) {
                throw new SecurityException("Cannot lower a security rule into a federated filter: variable '"
                        + key + "' resolves to a value containing query syntax. Federated queries fail closed.");
            }
            return value;
        });

        // The caller's query must be a complete expression on its own before it is wrapped in
        // parentheses and conjoined with the governed clauses.
        if (userQuery != null && !userQuery.isBlank()) {
            try {
                MorphiaUtils.validateCompleteQueryString(userQuery.trim());
            } catch (RuntimeException invalid) {
                throw new SecurityException("Federated query rejected: the caller query is not a self-contained "
                        + "BIAPIQuery expression", invalid);
            }
        }

        List<String> governedClauses = new ArrayList<>();
        List<com.e2eq.framework.model.securityrules.GovernedFilterProjection.RuleTrim> ruleTrims =
                new ArrayList<>();
        for (SecurityCheckResponse.RuleFilterInfo info : filterInfos) {
            String andClause = resolveGovernedClause(info.getAndFilterString(), sub, info.getRuleName());
            String orClause = resolveGovernedClause(info.getOrFilterString(), sub, info.getRuleName());
            String clause;
            if (andClause != null && orClause != null) {
                String joinOp = (info.getJoinOp() != null && !info.getJoinOp().isBlank())
                        ? info.getJoinOp() : "AND";
                String glue = "OR".equalsIgnoreCase(joinOp) ? " || " : " && ";
                clause = "(" + andClause + ")" + glue + "(" + orClause + ")";
            } else if (andClause != null) {
                clause = andClause;
            } else if (orClause != null) {
                clause = orClause;
            } else {
                continue;
            }
            governedClauses.add("(" + clause + ")");
            // Captured here, in composition order, because the composed string below keeps no
            // attribution and the rules cannot be re-run later against the same policy state.
            ruleTrims.add(new com.e2eq.framework.model.securityrules.GovernedFilterProjection.RuleTrim(
                    info.getRuleName(),
                    info.getAndFilterString(),
                    info.getOrFilterString(),
                    info.getJoinOp(),
                    clause));
        }

        java.util.Set<String> excludedFields = (response.getExcludedFields() == null)
                ? new java.util.LinkedHashSet<>()
                : response.getExcludedFields().stream()
                        .filter(path -> path != null && !path.isBlank())
                        .map(String::trim)
                        .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));

        List<String> all = new ArrayList<>();
        if (userQuery != null && !userQuery.isBlank()) {
            all.add("(" + userQuery.trim() + ")");
        }
        all.addAll(governedClauses);
        if (all.isEmpty()) {
            // No clause constrained the read, but field exclusions still may have.
            return com.e2eq.framework.model.securityrules.GovernedFilterProjection.of(
                    null, response.getFinalEffect(), ruleTrims, excludedFields);
        }
        String governed = String.join(" && ", all);

        // Fail closed: the composed governed string must be one complete BIAPIQuery expression.
        try {
            MorphiaUtils.validateCompleteQueryString(governed);
        } catch (RuntimeException invalid) {
            throw new SecurityException("Federated query rejected: the governed filter is not one complete "
                    + "BIAPIQuery expression", invalid);
        }
        return com.e2eq.framework.model.securityrules.GovernedFilterProjection.of(
                governed, response.getFinalEffect(), ruleTrims, excludedFields);
    }

    private static String resolveGovernedClause(String filterString,
            org.apache.commons.text.StringSubstitutor sub, String ruleName) {
        if (filterString == null || filterString.isEmpty()) {
            return null;
        }
        String resolved = sub.replace(filterString);
        if (resolved.contains("${")) {
            throw new SecurityException("Cannot lower security rule '" + ruleName
                    + "' into a federated filter: unresolved variable(s) in \"" + filterString
                    + "\". Federated queries fail closed rather than drop a security filter.");
        }
        try {
            MorphiaUtils.validateCompleteQueryString(resolved);
        } catch (RuntimeException invalid) {
            throw new SecurityException("Cannot lower security rule '" + ruleName
                    + "' into a federated filter: the resolved clause is not a self-contained BIAPIQuery expression",
                    invalid);
        }
        return resolved;
    }

    /**
     * True when {@code value} can be substituted into a BIAPIQuery rule string without changing its
     * structure: no grouping, operator, wildcard, quoting, escaping or substitution characters and
     * no control characters, and not a {@code null}/{@code true}/{@code false} keyword or an
     * {@code @@} reference. Commas are refused too: inside a rule's {@code ^[${v}]} list a scalar
     * value {@code own,foreign} would widen the list. These variables are scalars (the bundle's
     * string values), so a list-valued variable cannot be lowered here and fails closed. Spaces
     * are allowed.
     */
    static boolean isSafeGovernedLiteral(String value) {
        String trimmed = value.trim();
        // Keywords and reference markers that would change the value's type or meaning.
        if (trimmed.equalsIgnoreCase("null") || trimmed.equalsIgnoreCase("true")
                || trimmed.equalsIgnoreCase("false") || trimmed.contains("@@")) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c) || "()[]{}&|!:^\"*~<>=\\$#%;`,".indexOf(c) >= 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * The matched ALLOW rule filters plus surfaced filter constraints: the rule filter set that
     * {@link #getFilters} composes for reads and {@link #enforceWriteFilters} checks for writes.
     */
    private List<SecurityCheckResponse.RuleFilterInfo> collectEffectiveAllowFilterInfos(SecurityCheckResponse response) {
        List<SecurityCheckResponse.RuleFilterInfo> filterInfos = collectMatchedAllowFilterRules(response);
        if (response.getFilterConstraints() != null) {
            for (SecurityCheckResponse.RuleFilterInfo info : response.getFilterConstraints()) {
                if (info == null) {
                    continue;
                }
                boolean alreadyPresent = filterInfos.stream().anyMatch(existing ->
                        Objects.equals(existing.getRuleName(), info.getRuleName())
                                && Objects.equals(existing.getAndFilterString(), info.getAndFilterString())
                                && Objects.equals(existing.getOrFilterString(), info.getOrFilterString())
                                && Objects.equals(existing.getJoinOp(), info.getJoinOp()));
                if (!alreadyPresent) {
                    filterInfos.add(info);
                }
            }
        }
        return filterInfos;
    }

    /**
     * Write-side enforcement of rule filters: after a write action has been ALLOWed by
     * {@link #checkRules}, the entity being created or updated (including its resolved or
     * client-supplied {@code dataDomain}) must satisfy every matched ALLOW rule filter for that
     * action, evaluated in memory with the same variable bundle reads use. Fails closed on
     * unresolved variables or when a filter cannot be evaluated.
     *
     * @param response the ALLOW response returned by {@code checkRules} for this write
     * @throws SecurityCheckException when the entity does not satisfy the rule filters
     */
    public void enforceWriteFilters(
            @Valid @NotNull(message = "Principal Context can not be null") PrincipalContext pcontext,
            @Valid @NotNull(message = "Resource Context can not be null") ResourceContext rcontext,
            @NotNull SecurityCheckResponse response,
            @NotNull UnversionedBaseModel entity) {
        new RuleWriteFilterGuard(new RuleVariableBundleResolver(resolvers, dataDomainResolvers))
                .enforce(pcontext, rcontext, response, collectEffectiveAllowFilterInfos(response), entity);
    }

    /**
     * Get the list of filters that are applicable for the given principal and resource context.
     * @param ifilters
     * @param pcontext
     * @param rcontext
     * @return
     */
    public List<Filter> getFilters(List<Filter> ifilters, @Valid @NotNull(message = "Principal Context can not be null") PrincipalContext pcontext, @Valid @NotNull(message = "Resource Context can not be null") ResourceContext rcontext, Class<? extends UnversionedBaseModel> modelClass) {
        List<Filter> filters = new ArrayList<>();
        filters.addAll(ifilters);

        SecurityCheckResponse response = this.checkRules(pcontext, rcontext);

        if (response.getFinalEffect() != RuleEffect.ALLOW) {
            throw new ForbiddenException(String.format(
                    "Access denied: user=%s, area=%s, domain=%s, action=%s",
                    pcontext.getUserId(),
                    rcontext.getArea(),
                    rcontext.getFunctionalDomain(),
                    rcontext.getAction()));
        }

        MorphiaUtils.VariableBundle vars = resolveVariableBundle(pcontext, rcontext, modelClass);

        List<SecurityCheckResponse.RuleFilterInfo> filterInfos = collectEffectiveAllowFilterInfos(response);

        for (SecurityCheckResponse.RuleFilterInfo info : filterInfos) {

            // FAIL CLOSED: a matched ALLOW rule's filter is a security constraint. If a variable it
            // references cannot be resolved (missing, null, or its resolver threw), the rule
            // contributes a filter that matches NOTHING. It is never dropped: dropping it would run
            // the read with that rule's constraint removed.
            java.util.Set<String> unresolvedVars = RuleFilterVariables.unresolved(
                    vars, info.getAndFilterString(), info.getOrFilterString());
            if (!unresolvedVars.isEmpty()) {
                Log.warnf("Rule '%s' filter references unresolved variable(s) %s (resolver failed: %s) for model %s; "
                                + "failing closed with a match-nothing filter (area=%s, domain=%s, action=%s)",
                        info.getRuleName(), unresolvedVars, RuleFilterVariables.failed(vars, unresolvedVars),
                        modelClass != null ? modelClass.getName() : "null",
                        rcontext.getArea(), rcontext.getFunctionalDomain(), rcontext.getAction());
                filters.add(RuleFilterVariables.matchNothing());
                continue;
            }

            // Each rule composes from its own and/or clauses only. Sharing these lists across rules
            // let a rule with both clauses leave them behind, and a later rule's clause was then
            // OR-ed into the earlier rule's and so dropped.
            Filter ruleAnd = null;
            Filter ruleOr = null;
            try {
                if (info.getAndFilterString() != null && !info.getAndFilterString().isEmpty()) {
                    ruleAnd = MorphiaUtils.convertToFilter(info.getAndFilterString(), vars, modelClass);
                }
                if (info.getOrFilterString() != null && !info.getOrFilterString().isEmpty()) {
                    ruleOr = MorphiaUtils.convertToFilter(info.getOrFilterString(), vars, modelClass);
                }
            } catch (IllegalStateException e) {
                // Backstop: the converters also detect unresolved variables. Anything they flag the
                // pre-check missed still fails closed for this rule only.
                if (e.getMessage() != null && e.getMessage().contains("Unresolved resolver variable")) {
                    Log.warnf("Rule '%s' filter has unresolved variable(s) for model %s; failing closed with a match-nothing filter",
                            info.getRuleName(), modelClass != null ? modelClass.getName() : "null");
                    filters.add(RuleFilterVariables.matchNothing());
                    continue;
                }
                throw e;
            }

            if (ruleAnd != null && ruleOr != null) {
                FilterJoinOp joinOp;
                if (info.getJoinOp() != null && !info.getJoinOp().isBlank()) {
                    joinOp = FilterJoinOp.valueOf(info.getJoinOp());
                } else {
                    joinOp = FilterJoinOp.AND;
                }
                if (joinOp == FilterJoinOp.AND) {
                    filters.add(Filters.and(ruleAnd, Filters.or(ruleOr)));
                } else {
                    filters.add(Filters.or(ruleOr, Filters.and(ruleAnd)));
                }
            } else if (ruleAnd != null) {
                filters.add(ruleAnd);
            } else if (ruleOr != null) {
                filters.add(Filters.or(ruleOr));
            }
        }


        // Sucks that we have to do this but Filter does not implement equals there for
        // gets hosed if your using a set.
        List<Filter> rc = new ArrayList<>();
        java.util.LinkedHashMap<String, Filter> filterMap = new java.util.LinkedHashMap<>();
        filters.forEach(filter -> {
            filterMap.put(filter.toString(), filter);
        });
        rc.addAll(filterMap.values());

        return rc;
    }


    public String getRealmId(PrincipalContext principalContext, ResourceContext resourceContext) {
        if (principalContext != null)
            return principalContext.getDefaultRealm();
        else
            return defaultRealm;
    }


    /** TODO Given the rule context is application scoped, perhaps it needs to be request scoped because the rules maay change
     *   if its application scoped then this initRules shoulds not be public
     * @param area
     * @param functionalDomain
     * @param userId
     */
    public void initDefaultRules( String area, String functionalDomain, String userId) {
        SecurityURIHeader header = new SecurityURIHeader.Builder()
                                      .withAction("*")
                                      .withIdentity(userId)
                                      .withArea(area)
                                      .withFunctionalDomain(functionalDomain).build();

        SecurityURIBody body = new SecurityURIBody.Builder()
                                  .withOrgRefName(envConfigUtils.getTestOrgRefName())
                                  .withAccountNumber(envConfigUtils.getTestAccountNumber())
                                  .withRealm(envConfigUtils.getTestRealm())
                                  .withOwnerId(userId)
                                  .withTenantId(envConfigUtils.getTestTenantId()).build();


        addRule(header,
           new Rule.Builder()
              .withName("allow any")
              .withSecurityURI(
                 new SecurityURI(header, body)
              )
              .withEffect(RuleEffect.ALLOW).build());

        header = header.clone();
        header.setAction("view");
        addRule(header,
           new Rule.Builder()
              .withName("allow view")
              .withSecurityURI(
                 new SecurityURI(header, body.clone())
              )
              .withEffect(RuleEffect.ALLOW).build());
    }
}
