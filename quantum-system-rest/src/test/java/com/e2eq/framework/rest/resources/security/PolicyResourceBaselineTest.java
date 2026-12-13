package com.e2eq.framework.rest.resources.security;

import com.e2eq.framework.model.security.*;
import com.e2eq.framework.model.persistent.morphia.PolicyRepo;
import com.e2eq.framework.security.runtime.PolicyBaselineReporter;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;

class PolicyResourceBaselineTest {
    @Test void strictCreateUpdateDeleteRefuseNewErrorsButAllowWarningsAndRepairs() {
        List<Policy> stored = new ArrayList<>();
        Policy baseline = new Policy(); baseline.setRefName("baseline"); baseline.setApplicationId("app");
        baseline.setRealmRefName("*"); baseline.setKind(PolicyKind.BASELINE);
        baseline.setId(new org.bson.types.ObjectId());
        PolicyBaseline b = new PolicyBaseline(); b.setEffect(com.e2eq.framework.model.securityrules.RuleEffect.DENY);
        baseline.setBaseline(b); stored.add(baseline);
        PolicyResource resource = new PolicyResource(new PolicyRepo() {
            @Override public List<Policy> getAllListIgnoreRules(String realm) { return List.copyOf(stored); }
            @Override public List<Policy> getList(String realm, int skip, int limit,
                    List<dev.morphia.query.filters.Filter> filters, List<com.e2eq.framework.model.persistent.base.SortField> sorts) {
                return List.copyOf(stored);
            }
            @Override public Optional<Policy> findByRefName(String refName, String realm) {
                return stored.stream().filter(p -> refName.equals(p.getRefName())).findFirst();
            }
            @Override public Optional<Policy> findById(String id, String realm) {
                return stored.stream().filter(p -> p.getId() != null && p.getId().toHexString().equals(id)).findFirst();
            }
            @Override public Optional<Policy> findById(org.bson.types.ObjectId id, String realm) {
                return stored.stream().filter(p -> id.equals(p.getId())).findFirst();
            }
        });
        resource.baselineReporter = new PolicyBaselineReporter() {
            @Override public boolean strict() { return true; }
        };
        Policy duplicate = new Policy(); duplicate.setRefName("duplicate"); duplicate.setApplicationId("app");
        duplicate.setRealmRefName("*"); duplicate.setKind(PolicyKind.BASELINE); duplicate.setBaseline(b);
        var create = assertThrows(jakarta.ws.rs.WebApplicationException.class,
            () -> resource.checkBaselineChange("r", duplicate, null, null));
        assertEquals(409, create.getResponse().getStatus());
        assertTrue(create.getResponse().getEntity().toString().contains("BASELINE_DUPLICATE"));
        duplicate.setId(baseline.getId()); duplicate.setBaseline(new PolicyBaseline());
        assertThrows(jakarta.ws.rs.WebApplicationException.class,
            () -> resource.checkBaselineChange("r", duplicate, null, null));
        assertThrows(jakarta.ws.rs.WebApplicationException.class,
            () -> resource.checkBaselineChange("r", null, "baseline", null));
        assertThrows(jakarta.ws.rs.WebApplicationException.class,
            () -> resource.checkBaselineChange("r", null, null, baseline.getId().toHexString()));
        resource.baselineMapper = new com.fasterxml.jackson.databind.ObjectMapper();
        new com.e2eq.framework.rest.serializer.QuarkusJacksonCustomizer().customize(resource.baselineMapper);
        var patch = org.apache.commons.lang3.tuple.Pair.<String, Object>of("applicationId", "other-app");
        assertEquals(409, assertThrows(jakarta.ws.rs.WebApplicationException.class,
            () -> resource.checkBaselinePatch("r", List.of(), patch)).getResponse().getStatus());
        assertDoesNotThrow(() -> resource.checkBaselinePatch("r", List.of(),
            org.apache.commons.lang3.tuple.Pair.<String, Object>of("description", "updated")));
        var headers = (jakarta.ws.rs.core.HttpHeaders) java.lang.reflect.Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[]{jakarta.ws.rs.core.HttpHeaders.class},
            (proxy, method, arguments) -> method.getName().equals("getHeaderString") ? "r" : null);
        String id = baseline.getId().toHexString();
        assertThrows(jakarta.ws.rs.WebApplicationException.class, () -> resource.update(headers, id, patch));
        assertThrows(jakarta.ws.rs.WebApplicationException.class, () -> resource.updateManyByIds(headers, List.of(id), patch));
        assertThrows(jakarta.ws.rs.WebApplicationException.class, () -> resource.updateManyByQuery(headers, null, false, patch));
        var selector = new com.e2eq.framework.rest.core.BaseResource.EntityRefDomainSelector();
        selector.refName = "baseline";
        assertThrows(jakarta.ws.rs.WebApplicationException.class,
            () -> resource.updateManyByRefAndDomain(headers, List.of(selector), patch));
        assertEquals("app", baseline.getApplicationId(), "preview must not mutate the stored record");
        duplicate.setBaseline(b);
        assertDoesNotThrow(() -> resource.checkBaselineChange("r", duplicate, null, null));
        Policy rules = new Policy(); rules.setRefName("rules"); rules.setApplicationId("app"); rules.setRealmRefName("*");
        rules.setRules(List.of(new Rule.Builder().withName("warning").withPriority(0)
            .withEffect(com.e2eq.framework.model.securityrules.RuleEffect.ALLOW).build()));
        assertDoesNotThrow(() -> resource.checkBaselineChange("r", rules, null, null));
    }
    @Test void strictChecksOnlyRecordsTheCallerCanSee() {
        Policy hidden = new Policy(); hidden.setRefName("hidden"); hidden.setApplicationId("app");
        hidden.setRealmRefName("*"); hidden.setKind(PolicyKind.BASELINE);
        hidden.setId(new org.bson.types.ObjectId());
        PolicyBaseline b = new PolicyBaseline(); b.setEffect(com.e2eq.framework.model.securityrules.RuleEffect.DENY);
        hidden.setBaseline(b);
        PolicyResource resource = new PolicyResource(new PolicyRepo() {
            @Override public List<Policy> getAllListIgnoreRules(String realm) { return List.of(hidden); }
            @Override public Optional<Policy> findByRefName(String refName, String realm) { return Optional.empty(); }
            @Override public Optional<Policy> findById(String id, String realm) { return Optional.empty(); }
            @Override public Optional<Policy> findById(org.bson.types.ObjectId id, String realm) { return Optional.empty(); }
        });
        resource.baselineReporter = new PolicyBaselineReporter() {
            @Override public boolean strict() { return true; }
        };
        // A governed lookup that cannot see the record must not answer 409: BaseResource answers not found.
        assertDoesNotThrow(() -> resource.checkBaselineChange("r", null, "hidden", null));
        assertDoesNotThrow(() -> resource.checkBaselineChange("r", null, null, hidden.getId().toHexString()));
        assertDoesNotThrow(() -> resource.checkBaselineChange("r", null, null, "not-an-object-id"));
        Policy overwrite = new Policy(); overwrite.setId(hidden.getId()); overwrite.setRefName("hidden");
        overwrite.setKind(PolicyKind.BASELINE); overwrite.setApplicationId("app"); overwrite.setRealmRefName("*");
        assertDoesNotThrow(() -> resource.checkBaselineChange("r", overwrite, null, null));
    }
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
