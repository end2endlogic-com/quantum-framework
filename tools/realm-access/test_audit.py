import unittest
from audit import audit

class AuditTest(unittest.TestCase):
    def test_proposes_without_mutating(self):
        fixture = {'memberships': [{'userId': 'admin-a', 'realmRefName': 'realm-a', 'roles': ['admin'], 'authorizedTenantIds': []}],
                   'realms': [{'refName': 'realm-a', 'tenancyMode': 'SINGLE_TENANT', 'domainContext': {'tenantId': 'tenant-a'}}]}
        result = audit(fixture)
        self.assertEqual(['superuser'], result[0]['proposedRoles'])
        self.assertEqual(['tenant-a'], result[0]['proposedAuthorizedTenantIds'])
        self.assertEqual([], fixture['memberships'][0]['authorizedTenantIds'])

    def test_system_is_not_proposed_for_promotion(self):
        self.assertEqual([], audit({'memberships': [{'userId': 'system', 'realmRefName': 'r'}],
                                   'credentials': [{'userId': 'system', 'accountType': 'SYSTEM'}]}))

if __name__ == '__main__':
    unittest.main()
