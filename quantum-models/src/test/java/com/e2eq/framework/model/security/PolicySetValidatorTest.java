package com.e2eq.framework.model.security;

import com.e2eq.framework.model.securityrules.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static com.e2eq.framework.model.security.PolicyFinding.Code.*;
import static org.junit.jupiter.api.Assertions.*;

class PolicySetValidatorTest {
    static Policy policy(String ref, String app, String realm) {
        Policy p = new Policy(); p.setRefName(ref); p.setApplicationId(app); p.setRealmRefName(realm); return p;
    }
    static Policy baseline(String ref, String app, String realm, RuleEffect effect, String scope) {
        Policy p = policy(ref, app, realm); p.setKind(PolicyKind.BASELINE);
        PolicyBaseline b = new PolicyBaseline(); b.setEffect(effect); b.setScope(scope); p.setBaseline(b); return p;
    }
    static Rule rule(String name, String identity, String area, RuleEffect effect, int priority, boolean last) {
        return new Rule.Builder().withName(name).withSecurityURI(new SecurityURI(
            new SecurityURIHeader(identity, area, "*", "VIEW"), new SecurityURIBody()))
            .withEffect(effect).withPriority(priority).withFinalRule(last).build();
    }
    static List<PolicyFinding> findings(PolicyFinding.Code code, Policy... ps) {
        return new PolicySetValidator().validate(Arrays.asList(ps)).stream().filter(f -> f.code() == code).toList();
    }
    @Test void legacyKindAndWireShape() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Policy p = mapper.readValue("{\"refName\":\"old\"}", Policy.class);
        assertEquals(PolicyKind.RULES, p.getKind()); p.setKind(null); assertEquals(PolicyKind.RULES, p.getKind());
        Policy b = baseline("base", "app", "*", RuleEffect.DENY, null);
        Policy copy = mapper.readValue(mapper.writeValueAsBytes(b), Policy.class);
        assertEquals(PolicyKind.BASELINE, copy.getKind()); assertEquals(RuleEffect.DENY, copy.getBaseline().getEffect());
        assertFalse(mapper.readTree(mapper.writeValueAsBytes(p)).has("warnings"));
    }
    @Test void missingRequiresOwnBaselineAndMatchingRealm() {
        Policy p = policy("rules", "app", "realm");
        assertEquals(1, findings(BASELINE_MISSING, p).size());
        assertEquals(1, findings(BASELINE_MISSING, p, baseline("global", "*", "*", RuleEffect.DENY, null)).size());
        assertEquals(1, findings(BASELINE_MISSING, p, baseline("other", "app", "other", RuleEffect.DENY, null)).size());
        assertTrue(findings(BASELINE_MISSING, p, baseline("base", "app", "*", RuleEffect.DENY, null)).isEmpty());
        assertTrue(findings(BASELINE_MISSING, policy("globalRules", "*", "*"), policy("legacy", null, null)).isEmpty());
    }
    @Test void duplicateIsPerApplicationAndRealm() {
        Policy a = baseline("a", "app", "realm", RuleEffect.DENY, null);
        assertEquals(1, findings(BASELINE_DUPLICATE, a, baseline("b", "APP", "REALM", RuleEffect.DENY, null)).size());
        assertTrue(findings(BASELINE_DUPLICATE, a, baseline("b", "app", "*", RuleEffect.DENY, null),
            baseline("c", "other", "realm", RuleEffect.DENY, null)).isEmpty());
    }
    @Test void shapeRequiresEffectNoRulesAndAllowScope() {
        Policy p = baseline("base", "app", "*", null, null);
        assertEquals(1, findings(BASELINE_SHAPE, p).size());
        p.setBaseline(null); assertEquals(1, findings(BASELINE_SHAPE, p).size());
        p = baseline("base", "app", "*", RuleEffect.ALLOW, " ");
        assertEquals(1, findings(BASELINE_SHAPE, p).size());
        p.getBaseline().setScope("dataDomain.tenantId:${pTenantId}");
        assertTrue(findings(BASELINE_SHAPE, p).isEmpty());
        p.setRules(List.of(rule("bad", "user", "docs", RuleEffect.ALLOW, 500, false)));
        assertEquals(1, findings(BASELINE_SHAPE, p).size());
        assertTrue(findings(BASELINE_SHAPE, baseline("deny", "app", "*", RuleEffect.DENY, null)).isEmpty());
    }
    @Test void hiddenBaselineUsesHeaderNotNamesOrBody() {
        Policy p = policy("rules", "*", "*");
        Rule r = rule("ordinary", "*", "*", RuleEffect.DENY, 10000, true);
        r.getSecurityURI().getHeader().setAction("*"); r.getSecurityURI().getBody().setRealm("narrow");
        p.setRules(List.of(r)); assertEquals(1, findings(HIDDEN_BASELINE, p).size());
        r.getSecurityURI().getHeader().setIdentity("user"); assertTrue(findings(HIDDEN_BASELINE, p).isEmpty());
    }
    @Test void platformAllowShadowsEarlierNonFinalDeny() {
        Policy p = policy("platform", "*", "*");
        Rule deny = rule("docaudit-deny", "user", "docaudit", RuleEffect.DENY, 10, false);
        Rule allow = rule("platform-view", "USER", "*", RuleEffect.ALLOW, 50, false);
        p.setRules(List.of(allow, deny));
        var fs = findings(SHADOWED_RULE, p); assertEquals(1, fs.size());
        assertEquals("docaudit-deny", fs.get(0).ruleName()); assertEquals("platform-view", fs.get(0).relatedRuleName());
        deny.setFinalRule(true); assertTrue(findings(SHADOWED_RULE, p).isEmpty());
        deny.setFinalRule(false); allow.setPreconditionScript("true"); assertTrue(findings(SHADOWED_RULE, p).isEmpty());
        allow.setPreconditionScript(null); allow.setPostconditionScript("true"); assertTrue(findings(SHADOWED_RULE, p).isEmpty());
        allow.setPostconditionScript(null); allow.setAndFilterString("status:active"); assertTrue(findings(SHADOWED_RULE, p).isEmpty());
        allow.setAndFilterString(null); allow.setPriority(10); assertTrue(findings(SHADOWED_RULE, p).isEmpty());
        allow.setPriority(50); allow.getSecurityURI().getBody().setRealm("other"); assertTrue(findings(SHADOWED_RULE, p).isEmpty());
    }
    @Test void shadowCannotCrossDisjointApplicationScopes() {
        Policy a = policy("a", "one", "realm"); Policy b = policy("b", "two", "realm");
        a.setRules(List.of(rule("deny", "user", "docs", RuleEffect.DENY, 10, false)));
        b.setRules(List.of(rule("allow", "user", "*", RuleEffect.ALLOW, 50, false)));
        assertTrue(findings(SHADOWED_RULE, a, b).isEmpty()); b.setApplicationId("*");
        assertEquals(1, findings(SHADOWED_RULE, a, b).size());
    }
    @Test void unrelatedOrConditionalFinalRuleDoesNotSuppressShadowWarning() {
        Policy p = policy("p", "app", "r");
        Rule deny = rule("deny", "user", "docs", RuleEffect.DENY, 10, false);
        Rule stop = rule("stop", "user", "billing", RuleEffect.DENY, 20, true);
        Rule allow = rule("allow", "user", "docs", RuleEffect.ALLOW, 50, false);
        p.setRules(List.of(deny, stop, allow));
        assertEquals(1, findings(SHADOWED_RULE, p).size());
        stop.getSecurityURI().getHeader().setArea("docs");
        assertTrue(findings(SHADOWED_RULE, p).isEmpty());
        stop.setAndFilterString("active:true");
        assertEquals(1, findings(SHADOWED_RULE, p).size());
        stop.setAndFilterString(null); stop.setPreconditionScript("true");
        assertEquals(1, findings(SHADOWED_RULE, p).size());
        stop.setPreconditionScript(null);
        Policy other = policy("other", "other-app", "r"); other.setRules(List.of(stop));
        p.setRules(List.of(deny, allow));
        assertEquals(1, findings(SHADOWED_RULE, p, other).size());
        other.setApplicationId("app"); other.setRealmRefName("other-realm");
        assertEquals(1, findings(SHADOWED_RULE, p, other).size());
    }
    @Test void priorityBandsIncludeAllPositiveIntegers() {
        Policy p = policy("p", "*", "*");
        for (int priority : new int[]{1, 99, 100, 499, 500, 999, 1000, Integer.MAX_VALUE}) {
            p.setRules(List.of(rule("r", "user", "docs", RuleEffect.ALLOW, priority, false)));
            assertTrue(findings(PRIORITY_BAND, p).isEmpty());
        }
        for (int priority : new int[]{0, -1, Integer.MIN_VALUE}) {
            p.setRules(List.of(rule("r", "user", "docs", RuleEffect.ALLOW, priority, false)));
            assertEquals(1, findings(PRIORITY_BAND, p).size());
        }
    }
    @Test void resolverPrecedenceAndGlobalIsolation() {
        Policy global = baseline("global", "*", "*", RuleEffect.ALLOW, "active:true");
        Policy app = baseline("app", "app", "*", RuleEffect.DENY, null);
        Policy exact = baseline("realm", "app", "r", RuleEffect.DENY, null);
        assertSame(exact, BaselineResolver.resolve(List.of(global, app, exact), "APP", "R").orElseThrow());
        assertSame(app, BaselineResolver.resolve(List.of(exact, app), "app", "other").orElseThrow());
        assertTrue(BaselineResolver.resolve(List.of(global), "app", "r").isEmpty());
    }
    @Test void findingsAreDeterministic() {
        Policy a = policy("a", "app", "r"); Policy b = policy("b", "app", "r");
        assertEquals(new PolicySetValidator().validate(List.of(a,b)), new PolicySetValidator().validate(List.of(b,a)));
    }
    @Test void wildcardSubsumptionIsNotMatchingOnePatternAsAString() {
        assertTrue(WildcardSubsumption.includes("DOC*", "doc?"));
        assertTrue(WildcardSubsumption.includes("d*c*", "doc*"));
        assertFalse(WildcardSubsumption.includes("doc?", "doc*"));
        assertFalse(WildcardSubsumption.includes("doc?", "doc??"));
        assertTrue(WildcardSubsumption.includes("doc?", "DOCA"));
        assertFalse(WildcardSubsumption.includes("doc*", "*doc"));
        assertTrue(WildcardSubsumption.includes("?doc", "*?doc"));
        assertTrue(WildcardSubsumption.includes("**?doc", "?doc"));
    }
}
