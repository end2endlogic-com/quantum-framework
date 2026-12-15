package com.e2eq.framework.model.persistent.morphia;

import com.e2eq.framework.model.security.Policy;
import com.mongodb.client.MongoClients;
import dev.morphia.Morphia;
import dev.morphia.MorphiaDatastore;
import dev.morphia.config.ManualMorphiaConfig;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real policy persistence and selection; vocabulary repositories are bounded in-memory fixtures. */
class PolicyRepoBorrowedWildcardMongoIT {
    @Test void storedBorrowedWildcardIsBoundedOnBothLoadingPaths() throws Exception {
        String database = "test-borrowed-wildcard-" + UUID.randomUUID().toString().replace("-", "");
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
            var vocabulary = PolicyRepoBorrowedVocabularyTest.repo(List.of(), List.of(
                PolicyRepoBorrowedVocabularyTest.domain("quantum-system", "SECURITY", "REGISTRATION_INTAKE", "CREATE"),
                PolicyRepoBorrowedVocabularyTest.domain("quantum-system", "SECURITY", "SECRET", "CREATE")));
            repo.applicationRepo = vocabulary.applicationRepo;
            repo.functionalDomainRepo = vocabulary.functionalDomainRepo;
            repo.policyAdmissionEnabled = true;
            try {
                Policy wildcard = PolicyRepoBorrowedVocabularyTest.policy("registration-intake",
                    PolicyRepoBorrowedVocabularyTest.rule("registration-intake", "SECURITY", "*", "*"));
                wildcard.setRefName("borrowed-wildcard");
                repo.setDefaultValues(wildcard);
                store.save(wildcard);
                PolicyRepoBorrowedVocabularyTest.assertBoundedDecisions(repo);
                assertEquals("*", repo.getPoliciesForIdentities("store", List.of("registration-intake"))
                    .get(0).getRules().get(0).getSecurityURI().getHeader().getFunctionalDomain());
            } finally {
                client.getDatabase(database).drop();
            }
        }
    }
}
