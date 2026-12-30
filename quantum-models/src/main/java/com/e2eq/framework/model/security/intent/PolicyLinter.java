package com.e2eq.framework.model.security.intent;

import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.SecurityURIBody;
import com.e2eq.framework.model.securityrules.SecurityURIHeader;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Static linter for Quantum {@link Policy} / {@link Rule} definitions.
 *
 * <p>Catches the most common policy mistakes made by developers and AI agents before runtime:
 * <ul>
 *   <li>Template variables ({@code ${pTenantId}}, {@code ${ownerId}}) placed inside
 *       {@code securityURI.body} (where they match literally and silently fail) instead of
 *       {@code andFilterString}.</li>
 *   <li>Unknown {@code ${...}} variable names inside filter strings.</li>
 *   <li>Rules naming an {@code area/domain/action} absent from the discovered runtime vocabulary.</li>
 *   <li>Wildcard {@code *&#47;*&#47;*} ALLOW grants on non-platform roles.</li>
 *   <li>Priority/finalRule shadowing traps where two rules for the same header interact unexpectedly.</li>
 * </ul>
 */
public final class PolicyLinter {

    public enum Severity {
        ERROR,
        WARNING
    }

    @RegisterForReflection
    public record LintIssue(
            Severity severity,
            String code,
            String ruleName,
            String message,
            String suggestion) {
    }

    private static final Pattern VAR_PATTERN = Pattern.compile("\\$\\{([^}]+)}");

    private static final Set<String> KNOWN_FILTER_VARIABLES = Set.of(
            "pTenantId",
            "tenantId",
            "orgRefName",
            "accountNumber",
            "accountNum",
            "ownerId",
            "principalId",
            "userId",
            "dataSegment",
            "defaultRealm",
            "realm",
            "applicationId",
            "realmApplicationIds",
            "locationId",
            "businessTransactionId"
    );

    private static final Set<String> PLATFORM_ROLES = Set.of("system", "sysadmin", "system-admin");

    private PolicyLinter() {
    }

    public static List<LintIssue> lint(Policy policy) {
        return lint(policy, null);
    }

    public static List<LintIssue> lint(Policy policy, Map<String, ? extends Map<String, ? extends Collection<String>>> vocabulary) {
        List<LintIssue> issues = new ArrayList<>();
        if (policy == null) {
            issues.add(new LintIssue(Severity.ERROR, "POLICY_NULL", null,
                    "Policy is null", "Supply a valid Policy object."));
            return issues;
        }
        if (policy.getRules() == null || policy.getRules().isEmpty()) {
            issues.add(new LintIssue(Severity.WARNING, "POLICY_EMPTY", null,
                    "Policy '" + policy.getRefName() + "' defines no rules.",
                    "Add at least one grant or remove the empty policy."));
            return issues;
        }

        Map<String, List<Rule>> rulesByHeader = new LinkedHashMap<>();

        for (Rule rule : policy.getRules()) {
            if (rule == null) continue;
            String ruleName = rule.getName() == null ? "<unnamed>" : rule.getName();
            if (rule.getSecurityURI() == null || rule.getSecurityURI().getHeader() == null) {
                issues.add(new LintIssue(Severity.ERROR, "RULE_MISSING_URI", ruleName,
                        "Rule has no securityURI.header.",
                        "Provide identity, area, functionalDomain, and action."));
                continue;
            }
            SecurityURIHeader header = rule.getSecurityURI().getHeader();
            SecurityURIBody body = rule.getSecurityURI().getBody();

            // 1) Catch ${...} variables put in securityURI.body (silent bug!)
            if (body != null) {
                checkBodyField(issues, ruleName, "realm", body.getRealm());
                checkBodyField(issues, ruleName, "orgRefName", body.getOrgRefName());
                checkBodyField(issues, ruleName, "accountNumber", body.getAccountNumber());
                checkBodyField(issues, ruleName, "tenantId", body.getTenantId());
                checkBodyField(issues, ruleName, "ownerId", body.getOwnerId());
                checkBodyField(issues, ruleName, "dataSegment", body.getDataSegment());
                checkBodyField(issues, ruleName, "resourceId", body.getResourceId());
            }

            // 2) Validate ${...} variable names in filter strings
            checkFilterVariables(issues, ruleName, "andFilterString", rule.getAndFilterString());
            checkFilterVariables(issues, ruleName, "orFilterString", rule.getOrFilterString());

            // 3) Flag broad wildcard * / * / * ALLOW on non-platform roles without filter
            if (rule.getEffect() == RuleEffect.ALLOW
                    && "*".equals(header.getArea())
                    && "*".equals(header.getFunctionalDomain())
                    && "*".equals(header.getAction())
                    && !PLATFORM_ROLES.contains(header.getIdentity().toLowerCase(Locale.ROOT))) {
                issues.add(new LintIssue(Severity.WARNING, "WILDCARD_ALL_ALLOW", ruleName,
                        "Non-platform identity '" + header.getIdentity() + "' is granted ALLOW on */*/*.",
                        "Prefer explicit area/domain actions or PolicyIntent page bundles for least privilege."));
            }

            // 4) Validate against runtime vocabulary when provided
            if (vocabulary != null && !vocabulary.isEmpty()) {
                checkVocabulary(issues, ruleName, header, vocabulary);
            }

            String headerKey = (header.getIdentity() + "|" + header.getArea() + "|"
                    + header.getFunctionalDomain() + "|" + header.getAction()).toLowerCase(Locale.ROOT);
            rulesByHeader.computeIfAbsent(headerKey, k -> new ArrayList<>()).add(rule);
        }

        // 5) Detect confusing priority / finalRule interactions on the same header
        for (List<Rule> sameHeader : rulesByHeader.values()) {
            if (sameHeader.size() < 2) continue;
            sameHeader.sort((a, b) -> Integer.compare(a.getPriority(), b.getPriority()));
            for (int i = 0; i < sameHeader.size() - 1; i++) {
                Rule earlier = sameHeader.get(i);
                Rule later = sameHeader.get(i + 1);
                if (earlier.isFinalRule()) {
                    issues.add(new LintIssue(Severity.WARNING, "RULE_SHADOWED_BY_FINAL", later.getName(),
                            "Rule '" + later.getName() + "' (priority " + later.getPriority()
                                    + ") is shadowed by finalRule '" + earlier.getName()
                                    + "' (priority " + earlier.getPriority() + ") on the same URI header.",
                            "Remove the shadowed rule or use PolicyIntent tiers so precedence is explicit."));
                } else if (earlier.getEffect() != later.getEffect()) {
                    issues.add(new LintIssue(Severity.WARNING, "NON_FINAL_PRIORITY_OVERWRITE", earlier.getName(),
                            "Non-final rule '" + earlier.getName() + "' (priority " + earlier.getPriority()
                                    + ", " + earlier.getEffect() + ") will be overwritten by later rule '"
                                    + later.getName() + "' (priority " + later.getPriority()
                                    + ", " + later.getEffect() + ").",
                            "Set finalRule=true on the winning rule (or use PolicyIntent PolicyTier) so lower priority numbers unambiguously win."));
                }
            }
        }

        return issues;
    }

    private static void checkBodyField(List<LintIssue> issues, String ruleName, String field, String value) {
        if (value != null && value.contains("${")) {
            issues.add(new LintIssue(Severity.ERROR, "BODY_TEMPLATE_VARIABLE", ruleName,
                    "securityURI.body." + field + " contains template variable '" + value
                            + "'. Body fields are matched literally, so this rule will never match.",
                    "Set securityURI.body." + field + " to '*' and put the variable in andFilterString (or use ScopePreset.SAME_TENANT / OWN_RECORDS)."));
        }
    }

    private static void checkFilterVariables(List<LintIssue> issues, String ruleName, String field, String expr) {
        if (expr == null || expr.isBlank()) return;
        Matcher m = VAR_PATTERN.matcher(expr);
        while (m.find()) {
            String varName = m.group(1).trim();
            if (varName.startsWith("principal.") || varName.startsWith("resource.")) {
                continue;
            }
            if (!KNOWN_FILTER_VARIABLES.contains(varName)) {
                issues.add(new LintIssue(Severity.WARNING, "UNKNOWN_FILTER_VARIABLE", ruleName,
                        field + " references unrecognized variable '${" + varName + "}'.",
                        "Known variables include: ${pTenantId}, ${ownerId}, ${orgRefName}, ${defaultRealm}, ${principal.<claim>}."));
            }
        }
    }

    private static void checkVocabulary(
            List<LintIssue> issues,
            String ruleName,
            SecurityURIHeader header,
            Map<String, ? extends Map<String, ? extends Collection<String>>> vocabulary) {
        String area = header.getArea();
        String domain = header.getFunctionalDomain();
        String action = header.getAction();
        if ("*".equals(area) || "ui".equalsIgnoreCase(area)) {
            return; // wildcard or UI-only surface namespace
        }
        Map<String, ? extends Collection<String>> domains = findIgnoreCase(vocabulary, area);
        if (domains == null) {
            issues.add(new LintIssue(Severity.ERROR, "UNKNOWN_AREA", ruleName,
                    "Functional area '" + area + "' is not present in the runtime vocabulary.",
                    "Valid areas: " + vocabulary.keySet()));
            return;
        }
        if ("*".equals(domain)) {
            return;
        }
        Collection<String> actions = findIgnoreCase(domains, domain);
        if (actions == null) {
            issues.add(new LintIssue(Severity.ERROR, "UNKNOWN_DOMAIN", ruleName,
                    "Functional domain '" + area + "/" + domain + "' is not present in the runtime vocabulary.",
                    "Valid domains in '" + area + "': " + domains.keySet()));
            return;
        }
        if ("*".equals(action)) {
            return;
        }
        boolean found = false;
        for (String a : actions) {
            if (a != null && a.equalsIgnoreCase(action)) {
                found = true;
                break;
            }
        }
        if (!found) {
            issues.add(new LintIssue(Severity.ERROR, "UNKNOWN_ACTION", ruleName,
                    "Action '" + action + "' is not declared on '" + area + "/" + domain + "'.",
                    "Valid actions on '" + area + "/" + domain + "': " + actions));
        }
    }

    private static <V> V findIgnoreCase(Map<String, ? extends V> map, String key) {
        for (Map.Entry<String, ? extends V> entry : map.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }
}
