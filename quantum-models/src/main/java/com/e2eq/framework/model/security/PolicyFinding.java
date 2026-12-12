package com.e2eq.framework.model.security;

import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
public record PolicyFinding(Code code, Level level, String policyRefName, String ruleName,
                            String relatedRuleName, String message, String fix) {
    public enum Level { ERROR, WARNING }
    public enum Code { BASELINE_MISSING, BASELINE_DUPLICATE, BASELINE_SHAPE,
        HIDDEN_BASELINE, SHADOWED_RULE, PRIORITY_BAND }
}
