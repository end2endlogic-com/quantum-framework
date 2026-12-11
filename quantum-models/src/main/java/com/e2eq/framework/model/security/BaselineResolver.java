package com.e2eq.framework.model.security;

import java.util.Collection;
import java.util.Comparator;
import java.util.Optional;

/** Resolves only the application's own declaration; global baselines never supply an app baseline. */
public final class BaselineResolver {
    private BaselineResolver() {}

    public static Optional<Policy> resolve(Collection<Policy> policies, String applicationId, String realm) {
        if (applicationId == null || applicationId.isBlank()) return Optional.empty();
        return policies.stream().filter(p -> p != null && p.getKind() == PolicyKind.BASELINE)
            .filter(p -> same(applicationId, p.getApplicationId()))
            .filter(p -> same(realm, p.getRealmRefName()) || "*".equals(p.getRealmRefName()))
            .sorted(Comparator.<Policy>comparingInt(p -> same(realm, p.getRealmRefName()) ? 0 : 1)
                .thenComparing(p -> p.getRefName() == null ? "" : p.getRefName()))
            .findFirst();
    }

    static boolean same(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }
}
