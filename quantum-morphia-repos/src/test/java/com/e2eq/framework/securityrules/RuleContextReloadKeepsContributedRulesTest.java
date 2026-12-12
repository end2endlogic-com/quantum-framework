package com.e2eq.framework.securityrules;

import com.e2eq.framework.model.security.Rule;
import com.e2eq.framework.model.securityrules.RuleEffect;
import com.e2eq.framework.model.securityrules.SecurityURI;
import com.e2eq.framework.model.securityrules.SecurityURIBody;
import com.e2eq.framework.model.securityrules.SecurityURIHeader;
import com.e2eq.framework.security.runtime.RuleContext;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A policy save or delete reloads the rule context. The reload used to rebuild only the built-in
 * system rules, so rules a module had registered at startup vanished until the process restarted.
 */
class RuleContextReloadKeepsContributedRulesTest {

    private static SecurityURIHeader header(String identity) {
        return new SecurityURIHeader.Builder()
                .withIdentity(identity).withArea("files").withFunctionalDomain("mount").withAction("view").build();
    }

    private static Rule rule(String name, String identity) {
        SecurityURIBody body = new SecurityURIBody.Builder()
                .withRealm("*").withOrgRefName("*").withAccountNumber("*").withTenantId("*")
                .withOwnerId("*").withDataSegment("*").withResourceId("*").build();
        return new Rule.Builder().withName(name).withSecurityURI(new SecurityURI(header(identity), body))
                .withEffect(RuleEffect.ALLOW).withPriority(10).withFinalRule(false).build();
    }

    /** A rule context whose built-in rules are one known rule, so no CDI container is needed. */
    private static RuleContext contextWithOneSystemRule() {
        return new RuleContext() {
            @Override
            protected void addSystemRules() {
                addRule(header("system"), rule("built-in", "system"));
            }
        };
    }

    @Test
    void aReloadKeepsTheRulesAModuleRegisteredAtStartup() {
        RuleContext context = contextWithOneSystemRule();
        context.addRule(header("filesystem:read"), rule("module-rule", "filesystem:read"));

        context.reloadFromRepo("some-realm");
        context.reloadFromRepo("some-realm");

        List<Rule> contributed = context.rulesForIdentity("filesystem:read").orElse(List.of());
        assertEquals(1, contributed.size(), "the module's rule must survive a reload, exactly once");
        assertEquals("module-rule", contributed.get(0).getName());

        List<Rule> builtIn = context.rulesForIdentity("system").orElse(List.of());
        assertEquals(1, builtIn.size(), "built-in rules are rebuilt, not accumulated");
    }

    @Test
    void clearForgetsContributedRules() {
        RuleContext context = contextWithOneSystemRule();
        context.addRule(header("filesystem:read"), rule("module-rule", "filesystem:read"));

        context.clear();
        context.reloadFromRepo("some-realm");

        assertTrue(context.rulesForIdentity("filesystem:read").orElse(List.of()).isEmpty());
    }
}
