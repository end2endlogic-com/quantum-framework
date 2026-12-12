package com.e2eq.framework.service.seed;

/** Classifies datasets by their declared destination, never by filename or payload keywords. */
public final class PolicySeedDatasets {
    private PolicySeedDatasets() {}
    public static boolean isPolicy(SeedPackManifest.Dataset dataset) {
        return "policy".equals(dataset.getCollection())
            || "com.e2eq.framework.model.security.Policy".equals(dataset.getModelClass())
            || "com.e2eq.framework.model.persistent.morphia.PolicyRepo".equals(dataset.getRepoClass());
    }
}
