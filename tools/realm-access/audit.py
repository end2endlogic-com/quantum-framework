#!/usr/bin/env python3
"""Read-only migration inventory for the shipped realm-access-policies defaults.
Input is a JSON export containing memberships, credentials, realms and optional membershipAdminRoles.
No database connection or write capability. Custom policy overrides require a separate policy simulation.
"""
import argparse
import json


def audit(snapshot):
    credentials = {c['userId']: c for c in snapshot.get('credentials', [])}
    realms = {r['refName']: r for r in snapshot.get('realms', [])}
    configured = set(snapshot.get('membershipAdminRoles', []))
    findings = []
    for row in snapshot['memberships']:
        user, realm = row['userId'], row['realmRefName']
        credential = credentials.get(user, {})
        roles = set(row.get('roles') or []) | set(credential.get('roles') or [])
        tenants = row.get('authorizedTenantIds') or []
        item = {'userId': user, 'realm': realm, 'changes': [], 'proposedRoles': []}
        if credential.get('accountType') == 'SYSTEM':
            continue
        if 'superuser' not in roles:
            if 'admin' in roles:
                item['changes'].append('realm-wide membership, invite, binding and permission access becomes tenant-scoped; delegating token issuance denied')
                item['proposedRoles'].append('superuser')
            elif configured.intersection(roles):
                item['changes'].append('configured membership-admin role no longer grants member-list or invite management')
                item['proposedRoles'].append('admin')
            else:
                item['changes'].append('member invite creation and management of own invites denied')
                item['proposedRoles'].append('admin if invite management is required')
        if not tenants:
            item['emptyAuthorizedTenantIds'] = True
            registered = realms.get(realm, {})
            sole = registered.get('domainContext', {}).get('tenantId')
            if registered.get('tenancyMode', 'SINGLE_TENANT') == 'SINGLE_TENANT' and sole:
                item['proposedAuthorizedTenantIds'] = [sole]
            else:
                item['membershipRemediation'] = 'resolve tenant membership explicitly; no tenant inferred'
        if item['changes'] or not tenants:
            findings.append(item)
    return findings


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('snapshot', help='read-only Auth export JSON')
    args = parser.parse_args()
    with open(args.snapshot) as source:
        result = audit(json.load(source))
    print(json.dumps(result, indent=2, sort_keys=True))


if __name__ == '__main__':
    main()
