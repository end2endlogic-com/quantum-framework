package com.e2eq.framework.model.security;

import com.e2eq.framework.model.securityrules.RuleEffect;
import java.util.*;
import static com.e2eq.framework.model.security.PolicyFinding.Code.*;
import static com.e2eq.framework.model.security.PolicyFinding.Level.*;

/** Pure, deterministic policy authoring diagnostics. Never participates in an access decision. */
public final class PolicySetValidator {
    private record OwnedRule(Policy policy, Rule rule) {}

    public List<PolicyFinding> validate(Collection<Policy> policies) {
        Objects.requireNonNull(policies, "policies");
        List<PolicyFinding> out = new ArrayList<>();
        List<Policy> all = policies.stream().filter(Objects::nonNull)
            .sorted(Comparator.comparing(p -> text(p.getRefName()))).toList();
        Map<List<String>, Policy> baselines = new HashMap<>();
        List<OwnedRule> rules = new ArrayList<>();
        for (Policy p : all) {
            if (p.getKind() == PolicyKind.BASELINE) {
                var key = List.of(axis(p.getApplicationId()), axis(p.getRealmRefName()));
                Policy previous = baselines.putIfAbsent(key, p);
                if (previous != null) add(out, BASELINE_DUPLICATE, ERROR, p, null, null,
                    "Baseline duplicates " + previous.getRefName() + " for " + key,
                    "Keep one baseline per application and realm.");
                PolicyBaseline b = p.getBaseline();
                if ((p.getRules() != null && !p.getRules().isEmpty()) || b == null || b.getEffect() == null
                    || (b.getEffect() == RuleEffect.ALLOW && blank(b.getScope()))) {
                    add(out, BASELINE_SHAPE, ERROR, p, null, null,
                        "A baseline must have an effect, no rules, and a nonblank scope when ALLOW.",
                        "Remove rules; declare baseline.effect and an ALLOW row scope.");
                }
                continue;
            }
            if (!blank(p.getApplicationId()) && !"*".equals(p.getApplicationId())
                && BaselineResolver.resolve(all, p.getApplicationId(), p.getRealmRefName()).isEmpty()) {
                add(out, BASELINE_MISSING, ERROR, p, null, null,
                    "No baseline for application " + p.getApplicationId() + " in realm " + p.getRealmRefName(),
                    "Declare an application-owned BASELINE for this realm or *.");
            }
            if (p.getRules() == null) continue;
            for (Rule r : p.getRules()) {
                if (r == null) continue;
                if (r.getPriority() < 1) add(out, PRIORITY_BAND, WARNING, p, r, null,
                    "Priority " + r.getPriority() + " is outside the documented bands.",
                    "Use 1-99, 100-499, 500-999 or 1000+.");
                if (r.getSecurityURI() == null || r.getSecurityURI().getHeader() == null
                    || r.getSecurityURI().getBody() == null) continue;
                var h = r.getSecurityURI().getHeader();
                if ("*".equals(h.getIdentity()) && "*".equals(h.getArea())
                    && "*".equals(h.getFunctionalDomain()) && "*".equals(h.getAction())) {
                    add(out, HIDDEN_BASELINE, ERROR, p, r, null,
                        "A catch-all rule overrides earlier matching rules; it is not a baseline.",
                        "Declare a BASELINE document and scope this rule to its intended identity and capability.");
                }
                rules.add(new OwnedRule(p, r));
            }
        }
        for (OwnedRule first : rules) {
            Rule r1 = first.rule();
            if (r1.isFinalRule() || r1.getEffect() == null) continue;
            for (OwnedRule later : rules) {
                Rule r2 = later.rule();
                if (r2.getPriority() <= r1.getPriority() || r2.getEffect() == null || r1.getEffect() == r2.getEffect()
                    || !blank(r2.getPreconditionScript()) || !blank(r2.getPostconditionScript())
                    // A row predicate can be NOT_APPLICABLE for a concrete resource.
                    || !blank(r2.getAndFilterString()) || !blank(r2.getOrFilterString())
                    || !BaselineResolver.same(r1.getSecurityURI().getHeader().getIdentity(), r2.getSecurityURI().getHeader().getIdentity())
                    || !covers(later.policy().getApplicationId(), first.policy().getApplicationId())
                    || !covers(later.policy().getRealmRefName(), first.policy().getRealmRefName())) continue;
                // An intervening final rule can stop evaluation before r2; do not claim an unconditional override.
                boolean stopped = rules.stream().anyMatch(o -> o.rule() != r2 && o.rule().isFinalRule()
                    && o.rule().getPriority() >= r1.getPriority() && o.rule().getPriority() <= r2.getPriority()
                    && BaselineResolver.same(o.rule().getSecurityURI().getHeader().getIdentity(), r1.getSecurityURI().getHeader().getIdentity())
                    && covers(o.policy().getApplicationId(), first.policy().getApplicationId())
                    && covers(o.policy().getRealmRefName(), first.policy().getRealmRefName())
                    && blank(o.rule().getPreconditionScript()) && blank(o.rule().getPostconditionScript())
                    && blank(o.rule().getAndFilterString()) && blank(o.rule().getOrFilterString())
                    && WildcardSubsumption.includes(o.rule().getSecurityURI().uriString(), r1.getSecurityURI().uriString()));
                if (!stopped && WildcardSubsumption.includes(r2.getSecurityURI().uriString(), r1.getSecurityURI().uriString())) {
                    add(out, SHADOWED_RULE, WARNING, first.policy(), r1, r2,
                        "Rule " + r1.getName() + " is overridden by later opposite-effect rule " + r2.getName() + ".",
                        "Make a DENY that must hold finalRule: true, or narrow the later rule.");
                }
            }
        }
        out.sort(Comparator.comparing((PolicyFinding f) -> f.code().name())
            .thenComparing(f -> text(f.policyRefName())).thenComparing(f -> text(f.ruleName()))
            .thenComparing(f -> text(f.relatedRuleName())).thenComparing(PolicyFinding::message));
        return List.copyOf(out);
    }

    /** New errors only; removing an application's last declaration is also a missing baseline. */
    public List<PolicyFinding> validateChange(Collection<Policy> before, Collection<Policy> after) {
        Set<PolicyFinding> existing = new HashSet<>(validate(before));
        List<PolicyFinding> errors = new ArrayList<>(validate(after).stream()
            .filter(f -> f.level() == ERROR && !existing.contains(f)).toList());
        for (Policy p : before) {
            if (p.getKind() == PolicyKind.BASELINE
                    && BaselineResolver.resolve(after, p.getApplicationId(), p.getRealmRefName()).isEmpty()) {
                add(errors, BASELINE_MISSING, ERROR, p, null, null,
                    "Change removes the baseline for application " + p.getApplicationId() + " in realm " + p.getRealmRefName(),
                    "Retain a baseline for this application and realm.");
            }
        }
        return List.copyOf(errors);
    }

    private static boolean covers(String broad, String narrow) {
        return "*".equals(broad) || Objects.equals(axis(broad), axis(narrow));
    }
    private static void add(List<PolicyFinding> out, PolicyFinding.Code code, PolicyFinding.Level level,
                            Policy p, Rule r, Rule related, String message, String fix) {
        out.add(new PolicyFinding(code, level, p.getRefName(), r == null ? null : r.getName(),
            related == null ? null : related.getName(), message, fix));
    }
    private static String text(String s) { return s == null ? "" : s; }
    private static String axis(String s) { return text(s).toLowerCase(Locale.ROOT); }
    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
