package com.e2eq.framework.realmsetup;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.ReplaceOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;

import java.util.Date;
import java.util.List;

/**
 * Receipts live in the realm's own database (collection {@value #COLLECTION}), next to the data
 * they describe: a realm restored from a backup carries the receipt for the setup it holds.
 */
@ApplicationScoped
public class MongoRealmSetupReceipts implements RealmSetupReceipts {

    static final String COLLECTION = "realmSetupReceipt";

    @Inject
    MongoClient mongoClient;

    @Override
    public boolean has(String realm, String applicationId, String version) {
        return collection(realm).find(Filters.and(Filters.eq("_id", applicationId), Filters.eq("version", version)))
                .limit(1).first() != null;
    }

    @Override
    public void record(String realm, String applicationId, String version, List<String> steps) {
        Document receipt = new Document("_id", applicationId)
                .append("applicationId", applicationId)
                .append("realm", realm)
                .append("version", version)
                .append("steps", steps)
                .append("completedAt", new Date());
        collection(realm).replaceOne(Filters.eq("_id", applicationId), receipt, new ReplaceOptions().upsert(true));
    }

    private MongoCollection<Document> collection(String realm) {
        return mongoClient.getDatabase(realm).getCollection(COLLECTION);
    }
}
