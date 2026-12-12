package com.e2eq.framework.model.security;

import com.e2eq.framework.model.securityrules.RuleEffect;
import io.quarkus.runtime.annotations.RegisterForReflection;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Declared starting posture. Used for decisions only when baseline enforcement is strict. */
@Data
@NoArgsConstructor
@RegisterForReflection
public class PolicyBaseline {
    private RuleEffect effect;
    /** Row filter in andFilterString syntax. Required for ALLOW. */
    private String scope;
}
