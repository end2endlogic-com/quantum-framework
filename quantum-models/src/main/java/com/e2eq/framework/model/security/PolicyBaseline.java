package com.e2eq.framework.model.security;

import com.e2eq.framework.model.securityrules.RuleEffect;
import io.quarkus.runtime.annotations.RegisterForReflection;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Declared starting posture. Informational only until baseline evaluation is enabled in a later release. */
@Data
@NoArgsConstructor
@RegisterForReflection
public class PolicyBaseline {
    private RuleEffect effect;
    /** Row filter in andFilterString syntax. Required for ALLOW. */
    private String scope;
}
