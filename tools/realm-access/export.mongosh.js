// Run with a read-only Mongo user against Auth's catalog database. Never prints credentials/secrets.
const memberships = db.getCollection('userRealmRole').find({}, {userId:1,realmRefName:1,roles:1,authorizedTenantIds:1,status:1,_id:0}).toArray();
const credentials = db.getCollection('credentialUserIdPassword').find({}, {userId:1,roles:1,accountType:1,_id:0}).toArray();
const realms = db.getCollection('realm').find({}, {refName:1,tenancyMode:1,'domainContext.tenantId':1,_id:0}).toArray();
print(JSON.stringify({memberships, credentials, realms}));
