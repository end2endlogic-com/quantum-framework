package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.security.Policy;
import com.mongodb.client.MongoClients;
import dev.morphia.Morphia;
import dev.morphia.MorphiaDatastore;
import dev.morphia.config.ManualMorphiaConfig;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real stored-policy query, including the nested array path and literal identity matching. */
class PolicyRepoMultiRoleMongoIT {
    @Test void storedMultiRolePoliciesAreSelectedByPrincipalWildcardOrRuleIdentity() throws Exception {
        String database = "test-multi-role-" + UUID.randomUUID().toString().replace("-", "");
        var codecs = org.bson.codecs.configuration.CodecRegistries.fromRegistries(
            com.mongodb.MongoClientSettings.getDefaultCodecRegistry(),
            org.bson.codecs.configuration.CodecRegistries.fromProviders(
                org.bson.codecs.pojo.PojoCodecProvider.builder().automatic(true).build()));
        String environmentUri = System.getenv("MONGODB_CONNECTION_STRING");
        String fallbackUri = environmentUri == null || environmentUri.isBlank()
            ? "mongodb://127.0.0.1:27017/?replicaSet=rs0" : environmentUri;
        var settings = com.mongodb.MongoClientSettings.builder().applyConnectionString(new com.mongodb.ConnectionString(
            System.getProperty("quantum.test.mongo-uri", fallbackUri)))
            .applyToClusterSettings(builder -> builder.serverSelectionTimeout(3, java.util.concurrent.TimeUnit.SECONDS))
            .codecRegistry(codecs).build();
        try (var client = MongoClients.create(settings)) {
            var store = (MorphiaDatastore) Morphia.createDatastore(client, ManualMorphiaConfig.configure().database(database));
            store.getMapper().mapPackage("com.e2eq.framework.model.persistent.base");
            store.getMapper().mapPackage("com.e2eq.framework.model.security");
            PolicyRepo repo = new PolicyRepo() {
                @Override protected MorphiaDatastore repositoryDataStore(String realm) { return store; }
            };
            try {
                Policy wildcard = PolicyRepoMultiRoleTest.multiRole("*", "app", "realm");
                Policy nested = PolicyRepoMultiRoleTest.multiRole("unrelated", "app", "other");
                Policy direct = PolicyRepoMultiRoleTest.multiRole("A.User+T1", "app", "direct");
                store.save(wildcard); store.save(nested); store.save(direct);
                PolicyRepoMultiRoleTest.assertCachedAndUncachedDecisions(repo);
                assertEquals(3, repo.getPoliciesForIdentities("store", List.of("USER")).size());
                assertEquals(2, repo.getPoliciesForIdentities("store", List.of("a.user+t1")).size());
                assertEquals(List.of(wildcard.getRefName()), repo.getPoliciesForIdentities("store", List.of("aXuserrt1"))
                    .stream().map(Policy::getRefName).toList());
                assertEquals(1, repo.getPoliciesForIdentities("store", List.of("prefixA.User+T1suffix")).size());
                assertTrue(repo.getPoliciesForIdentities("store", Arrays.asList(null, " ")).isEmpty());
                assertTrue(repo.getPoliciesForIdentities("store", List.of()).isEmpty());
                for (String identity : List.of("user", "admin")) {
                    var selected = repo.getEffectiveRulesForIdentities("store", List.of(), List.of(identity), "app", "realm", false);
                    assertEquals(Set.of(identity), selected.keySet());
                    assertEquals(repo.getEffectiveRules("store", List.of(), "app", "realm", false).get(identity), selected.get(identity));
                    assertEquals(identity.equals("user") ? com.e2eq.framework.model.securityrules.RuleEffect.DENY
                        : com.e2eq.framework.model.securityrules.RuleEffect.ALLOW, selected.get(identity).get(0).getEffect());
                }
            } finally {
                client.getDatabase(database).drop();
            }
        }
    }
}
