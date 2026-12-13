package com.e2eq.framework.security.runtime;

import com.e2eq.framework.model.persistent.base.DataDomain;
import com.e2eq.framework.model.persistent.morphia.PolicyRepo;
import com.e2eq.framework.model.security.Policy;
import com.e2eq.framework.model.securityrules.*;
import com.mongodb.client.MongoClients;
import dev.morphia.Morphia;
import dev.morphia.config.ManualMorphiaConfig;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** Real Mongo list through MorphiaRepo and RepoSecurityFilterBuilder, with no matched ALLOW rule. */
class StrictBaselineMongoIT {
    static class Rows extends PolicyRepo {
        Rows(RuleContext engine) { this.ruleContext = engine; }
        @Override public Class<Policy> getPersistentClass() { return Policy.class; }
    }
    @Test void allowBaselineLimitsRepositoryListToScope() {
        var fixture = new StrictBaselineTest();
        fixture.baseline("scoped", "*", RuleEffect.ALLOW, "dataDomain.tenantId:${pTenantId}");
        String database = "test-baseline-" + UUID.randomUUID().toString().replace("-", "");
        // Quarkus's Mongo client supplies the automatic POJO codec for non-entity embedded
        // values (Rule and PolicyBaseline). Match that client configuration in this standalone fixture.
        var codecs = org.bson.codecs.configuration.CodecRegistries.fromRegistries(
            com.mongodb.MongoClientSettings.getDefaultCodecRegistry(),
            org.bson.codecs.configuration.CodecRegistries.fromProviders(
                org.bson.codecs.pojo.PojoCodecProvider.builder().automatic(true).build()));
        var settings = com.mongodb.MongoClientSettings.builder().applyConnectionString(new com.mongodb.ConnectionString(
            System.getProperty("quantum.test.mongo-uri", "mongodb://127.0.0.1:27017/?replicaSet=rs0")))
            .codecRegistry(codecs).build();
        try (var client = MongoClients.create(settings)) {
            var store = (dev.morphia.MorphiaDatastore) Morphia.createDatastore(client, ManualMorphiaConfig.configure().database(database));
            store.getMapper().mapPackage("com.e2eq.framework.model.persistent.base");
            store.getMapper().mapPackage("com.e2eq.framework.model.security");
            try {
                Policy declaration = fixture.policies.get(0);
                declaration.setDataDomain(new DataDomain("org", "account", "other", 0, "user"));
                store.save(declaration);
                fixture.engine.policyRepo = new PolicyRepo() {
                    @Override public List<Policy> getAllListIgnoreRules(String realm) {
                        try (var cursor = store.find(Policy.class).iterator()) { return cursor.toList(); }
                    }
                    @Override public List<Policy> getPoliciesForIdentities(String realm, java.util.Collection<String> identities) {
                        return List.of();
                    }
                };
                for (String tenant : List.of("tenant", "other")) {
                    Policy row = new Policy(); row.setRefName(tenant); row.setDisplayName(tenant);
                    row.setDataDomain(new DataDomain("org", "account", tenant, 0, "user"));
                    store.save(row);
                }
                fixture.principal.setScope("AUTHENTICATED");
                SecurityContext.setPrincipalContext(fixture.principal);
                SecurityContext.setResourceContext(fixture.resource);
                var rows = new Rows(fixture.engine).getList(store, 0, 10, List.of(), null);
                assertEquals(List.of("tenant"), rows.stream().map(Policy::getRefName).toList());
                declaration.getBaseline().setScope("dataDomain.tenantId:${unknown}");
                store.save(declaration);
                fixture.engine.clearCacheForRealm("r");
                assertTrue(new Rows(fixture.engine).getList(store, 0, 10, List.of(), null).isEmpty());
            } finally {
                SecurityContext.clear(); client.getDatabase(database).drop();
            }
        }
    }
}
