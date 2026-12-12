/**
 * Moves users that invite acceptance filed under the SYSTEM data domain into their own tenant's domain.
 *
 * Before the tenant invite identity (quantum-framework#231), invite acceptance created every new
 * account acting as the system principal, so the credential's blank data domain defaulted to the
 * system domain. Those users are invisible to (and not manageable by) their tenant's
 * administrators. This script re-files the credential (and its directory profile) under the tenant
 * acceptance now uses (the grant's partition):
 *   pooled realm     the credential's domainContext, which names the member's tenant, org and account
 *   dedicated realm  the realm's registered domainContext (its customer's tenant). A dedicated realm's
 *                    invitee has domainContext.tenantId = the realm's refName with the framework's
 *                    default org and account, which is not a tenant anyone administers, so it is never
 *                    used as the target. Recognised by a realm record whose refName equals it.
 *
 * Selected: only accounts shaped the way invite acceptance makes them. The credential's
 * dataDomain.tenantId is the system tenant, its domainContext names a different tenant, its
 * accountType is USER or unset (legacy), its roles are exactly ["user"] (acceptance gives a new
 * account only the baseline role; realm roles live in UserRealmRole), and it has no realmRegEx.
 * Service and system accounts, staff or operator accounts with flat roles or realm patterns, and
 * anyone whose home is the system tenant are never touched: moving those into a tenant would let
 * that tenant's administrators reset or delete them.
 *
 * Changed, per selected user:
 *   credential  dataDomain := { orgRefName, accountNum, tenantId, dataSegment } of the target above,
 *               ownerId := tenant-invite.<tenantId> (the principal acceptance now creates users as)
 *   profile     (directory database, if given) the same domain with ownerId := the user,
 *               only when it is still filed under the system tenant
 * Each update is conditional on the record still being in the system domain, so a rerun is a no-op,
 * except that a rerun also moves a profile left in the system domain after its credential was
 * already moved (a run interrupted between the two updates).
 *
 * DRY RUN by default: it reports what it would change and writes nothing.
 *
 * Usage (environment variables; mongosh exposes process.env):
 *   REDOMAIN_SYSTEM_DB      database holding credentialUserIdPassword (the system realm), required
 *   REDOMAIN_DIRECTORY_DB   database holding the directory userProfile records, optional
 *   REDOMAIN_SYSTEM_TENANT  the system tenant id (default system.com)
 *   REDOMAIN_USER           limit to one userId (optional)
 *   REDOMAIN_APPLY=1        write the changes
 *
 *   REDOMAIN_SYSTEM_DB=system-com REDOMAIN_DIRECTORY_DB=quantum-auth \
 *     mongosh "mongodb://localhost:27017/?directConnection=true" --quiet --file redomain-system-filed-users.js
 */

(function redomainSystemFiledUsers() {
    const env = (typeof process !== 'undefined' && process.env) ? process.env : {};
    const systemDbName = env.REDOMAIN_SYSTEM_DB;
    const directoryDbName = env.REDOMAIN_DIRECTORY_DB || null;
    const systemTenant = env.REDOMAIN_SYSTEM_TENANT || 'system.com';
    const onlyUser = env.REDOMAIN_USER || null;
    const apply = env.REDOMAIN_APPLY === '1';

    if (!systemDbName) {
        print('REDOMAIN_SYSTEM_DB is required (the database holding credentialUserIdPassword).');
        quit(2);
    }
    const credentials = db.getSiblingDB(systemDbName).getCollection('credentialUserIdPassword');
    const realms = db.getSiblingDB(systemDbName).getCollection('realm');
    const realmByRef = {};
    realms.find({}, { refName: 1, domainContext: 1 }).forEach(r => { if (r.refName) realmByRef[r.refName] = r; });
    const profiles = directoryDbName ? db.getSiblingDB(directoryDbName).getCollection('userProfile') : null;

    print(`\n=== Re-domain users filed under the system domain ===`);
    print(`credentials: ${systemDbName}.credentialUserIdPassword`);
    print(`profiles:    ${directoryDbName ? directoryDbName + '.userProfile' : '(not given; profiles untouched)'}`);
    print(`system tenant: ${systemTenant}`);
    print(`mode: ${apply ? 'APPLY' : 'DRY RUN (set REDOMAIN_APPLY=1 to write)'}\n`);

    const selector = {
        'dataDomain.tenantId': systemTenant,
        'domainContext.tenantId': { $exists: true, $nin: [null, '', systemTenant] },
        $or: [{ accountType: 'USER' }, { accountType: { $exists: false } }, { accountType: null }],
        roles: { $size: 1, $all: ['user'] },
        $and: [{ $or: [{ realmRegEx: { $exists: false } }, { realmRegEx: null }, { realmRegEx: '' }] }],
    };
    if (onlyUser) {
        selector.userId = onlyUser;
    }

    let seen = 0, changed = 0, profilesChanged = 0, skipped = 0;
    credentials.find(selector).forEach(credential => {
        seen++;
        let home = credential.domainContext || {};
        let source = 'domainContext';
        const dedicated = home.tenantId ? realmByRef[home.tenantId] : null;
        if (dedicated) {
            home = dedicated.domainContext || {};
            source = `realm ${dedicated.refName}'s domainContext`;
            if (home.tenantId === systemTenant) {
                skipped++;
                print(`SKIP  ${credential.userId}: realm ${dedicated.refName} is registered in the system tenant`);
                return;
            }
        }
        const missing = ['tenantId', 'orgRefName', 'accountId'].filter(k => !home[k]);
        if (missing.length) {
            skipped++;
            print(`SKIP  ${credential.userId}: ${source} lacks ${missing.join(', ')}`);
            return;
        }
        const tenantDomain = {
            orgRefName: home.orgRefName,
            accountNum: home.accountId,
            tenantId: home.tenantId,
            dataSegment: home.dataSegment || 0,
        };
        const credentialDomain = Object.assign({}, tenantDomain, { ownerId: 'tenant-invite.' + String(home.tenantId).toLowerCase() });
        print(`${apply ? 'MOVE' : 'WOULD MOVE'}  ${credential.userId}: ${systemTenant} -> ${home.tenantId} (from ${source})`);

        let profile = null;
        if (profiles) {
            profile = profiles.findOne({ userId: credential.userId, 'dataDomain.tenantId': systemTenant });
            if (profile) {
                print(`      profile ${directoryDbName}/${profile._id} also ${apply ? 'moved' : 'would move'}`);
            }
        }
        if (!apply) {
            return;
        }
        const result = credentials.updateOne(
            { _id: credential._id, 'dataDomain.tenantId': systemTenant },
            { $set: { dataDomain: credentialDomain } });
        changed += result.modifiedCount;
        if (profile) {
            const profileResult = profiles.updateOne(
                { _id: profile._id, 'dataDomain.tenantId': systemTenant },
                { $set: { dataDomain: Object.assign({}, tenantDomain, { ownerId: credential.userId }) } });
            profilesChanged += profileResult.modifiedCount;
        }
    });

    // A profile whose credential an earlier, interrupted run already moved.
    let orphansSeen = 0;
    if (profiles) {
        const moved = { 'dataDomain.ownerId': { $regex: '^tenant-invite\\.' } };
        if (onlyUser) {
            moved.userId = onlyUser;
        }
        credentials.find(moved).forEach(credential => {
            const profile = profiles.findOne({ userId: credential.userId, 'dataDomain.tenantId': systemTenant });
            if (!profile || !credential.dataDomain || credential.dataDomain.tenantId === systemTenant) {
                return;
            }
            orphansSeen++;
            const d = credential.dataDomain;
            print(`${apply ? 'MOVE' : 'WOULD MOVE'}  profile of ${credential.userId} (credential already in ${d.tenantId})`);
            if (apply) {
                const r = profiles.updateOne(
                    { _id: profile._id, 'dataDomain.tenantId': systemTenant },
                    { $set: { dataDomain: { orgRefName: d.orgRefName, accountNum: d.accountNum, tenantId: d.tenantId,
                        dataSegment: d.dataSegment || 0, ownerId: credential.userId } } });
                profilesChanged += r.modifiedCount;
            }
        });
    }

    print(`\nselected ${seen}, skipped ${skipped}, profiles left behind earlier ${orphansSeen}` + (apply
        ? `, credentials moved ${changed}, profiles moved ${profilesChanged}`
        : `; nothing written (dry run)`));
})();
