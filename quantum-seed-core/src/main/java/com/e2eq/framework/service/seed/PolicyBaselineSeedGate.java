package com.e2eq.framework.service.seed;

import com.e2eq.framework.model.persistent.morphia.PolicyRepo;
import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.security.runtime.PolicyBaselineReporter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import java.util.ArrayList;
import java.util.Optional;

/** Opt-in policy feedback and strict admission before seed writes. */
@ApplicationScoped
public class PolicyBaselineSeedGate implements SeedPackGate {
    @Inject PolicyBaselineReporter reporter;
    @Inject PolicyRepo policies;
    @Inject ObjectMapper mapper;
    @ConfigProperty(name = "quantum.security.policy-store-realm")
    Optional<String> policyStoreRealm = Optional.empty();

    @Override
    public void admit(SeedPackDescriptor descriptor, SeedContext context, DatasetRecords records) {
        if (!reporter.enabled()) return;
        var findings = reporter.report(() -> {
            String realm = policyStoreRealm.filter(s -> !s.isBlank()).orElse(context.getRealm());
            var combined = new ArrayList<>(reporter.strict()
                ? policies.getAllListIgnoreRules(realm) : policies.getAllList(realm));
            for (var dataset : descriptor.getManifest().getDatasets()) {
                if (!PolicySeedDatasets.isPolicy(dataset)) continue;
                for (var row : records.read(dataset)) {
                    Policy incoming = mapper.convertValue(row, Policy.class);
                    // Upserts replace the same policy; distinct refs with the same baseline scope remain duplicates.
                    if (incoming.getRefName() != null) {
                        boolean exists = combined.stream().anyMatch(p -> incoming.getRefName().equals(p.getRefName()));
                        if (exists && !dataset.isUpsert()) continue;
                        if (dataset.isUpsert()) combined.removeIf(p -> incoming.getRefName().equals(p.getRefName()));
                    }
                    combined.add(incoming);
                }
            }
            return combined;
        });
        if (reporter.strict() && findings.stream().anyMatch(f -> f.level() == com.e2eq.framework.model.security.PolicyFinding.Level.ERROR)) {
            throw new SeedLoadingException("Policy baseline admission refused: " + findings);
        }
    }
}
