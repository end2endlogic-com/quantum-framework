/**
 * Moves users that invite acceptance filed under the SYSTEM data domain into their own tenant's domain.
 *
 * Before the tenant invite identity (quantum-framework#231), invite acceptance created every new
 * account acting as the system principal, so the credential's blank data domain defaulted to the
 * system domain. Those users are invisible to (and not manageable by) their tenant's
 * administrators. Their credential's domainContext still names the right tenant; this script
 * re-files the credential (and its directory profile) under that tenant.
 *
 * Selected: credentials whose dataDomain.tenantId is the system tenant, whose domainContext names a
 * different tenant, and whose accountType is USER or unset (legacy). Service and system accounts,
 * and anyone whose home is the system tenant, are never touched.
 *
 * Changed, per selected user:
 *   credential  dataDomain := { orgRefName, accountNum, tenantId, dataSegment } of its domainContext,
 *               ownerId := tenant-invite.<tenantId> (the principal acceptance now creates users as)
 *   profile     (directory database, if given) the same domain with ownerId := the user,
 *               only when it is still filed under the system tenant
 * Each update is conditional on the record still being in the system domain, so a rerun is a no-op.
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
    };
    if (onlyUser) {
        selector.userId = onlyUser;
    }

    let seen = 0, changed = 0, profilesChanged = 0, skipped = 0;
    credentials.find(selector).forEach(credential => {
        seen++;
        const home = credential.domainContext || {};
        const missing = ['tenantId', 'orgRefName', 'accountId'].filter(k => !home[k]);
        if (missing.length) {
            skipped++;
            print(`SKIP  ${credential.userId}: domainContext lacks ${missing.join(', ')}`);
            return;
        }
        const tenantDomain = {
            orgRefName: home.orgRefName,
            accountNum: home.accountId,
            tenantId: home.tenantId,
            dataSegment: home.dataSegment || 0,
        };
        const credentialDomain = Object.assign({}, tenantDomain, { ownerId: 'tenant-invite.' + String(home.tenantId).toLowerCase() });
        print(`${apply ? 'MOVE' : 'WOULD MOVE'}  ${credential.userId}: ${systemTenant} -> ${home.tenantId}`);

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

    print(`\nselected ${seen}, skipped ${skipped}` + (apply
        ? `, credentials moved ${changed}, profiles moved ${profilesChanged}`
        : `; nothing written (dry run)`));
})();
