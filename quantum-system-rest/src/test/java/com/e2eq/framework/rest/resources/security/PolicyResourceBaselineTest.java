package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.persistent.morphia.PolicyRepo;
import com.e2eq.framework.security.runtime.PolicyBaselineReporter;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;

class PolicyResourceBaselineTest {
    @Test void defaultOffLeavesResponseAndStoreUntouched() {
        PolicyResource resource = new PolicyResource(new PolicyRepo() {
            @Override public List<Policy> getAllList(String realm) { throw new AssertionError("must not read"); }
        });
        resource.baselineReporter = new PolicyBaselineReporter() {
            @Override public List<PolicyFinding> report(Supplier<? extends Collection<Policy>> p) {
                throw new AssertionError("must not validate");
            }
        };
        Policy saved = new Policy(); resource.addBaselineWarnings(saved, "realm");
        assertNull(saved.getWarnings());
    }
}
