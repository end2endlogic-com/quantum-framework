# Access policy candidate — incomplete

This is a local candidate for BRIEF.md, not a completed implementation or a deployment recommendation.
No Auth records were read or changed. Nothing was pushed, merged or deployed.

Implemented:
- Member listing checks SECURITY/USER_REALM_ROLE/LIST and queries governed rows in the catalog,
  constrained to realmRefName and optionally authorizedTenantIds. The dedicated-realm bypass is removed.
- Invite list and manageable-invite reads use governed repositories; create and management actions
  call RuleContext and enforce row filters. Removed InviteManagement and membership-admin/create-roles settings.
- Binding authority and permission inspection call policies instead of the removed administrator classifiers.
- Removed RolesAllowed on AccessMemberResource, AccessInviteResource and UserRealmRoleResource.
- Removed UserAppRoleRepo's membership-admin configuration read.
- Added a read-only migration inventory and fixtures in tools/realm-access.

Verification:
- AudiencePolicyTest baseline passed.
- AccessMemberPolicyTest: 1 passed; PermissionResourceAuthorizationTest: 1 passed.
- Python migration inventory: 2 passed. Fixture output is tools/realm-access/fixture-output.json:
  admin-a in realm-a is proposed for superuser; its empty authorizedTenantIds is proposed as [tenant-a].
- `mvn -pl quantum-system-rest,quantum-cli -am install -DskipTests`: success.
- A whole-reactor `mvn -q install -DskipTests` exited 134 without a diagnostic;
  the scoped install above subsequently succeeded.
- Token claim reader guard: 46 allowlisted readers, no new readers.
- Mongo-backed AccessInviteServiceTest, AccessInvitePooledRealmTest, AccessInviteDedicatedRealmTest,
  AccessInviteMembershipAdminTest and ApplicationAccessAuthorityTest could not run:
  MongoDB localhost:27017 socket open failed with `java.net.SocketException: Operation not permitted`.
  Stopped the run after that concrete sandbox diagnostic rather than repeating connection attempts.

Tests edited: ApplicationAccessAuthorityTest and PermissionResourceAuthorizationTest reference the new
policy inspection method. Their former integration assertions have NOT yet been reconciled against
new seeded policies. The latter unit test passes; the former remains blocked on Mongo.

Remaining implementation/acceptance gaps:
- Unify the SYSTEM account type and system-principal exception; the existing framework system-user
  classifier remains. AccountType.SYSTEM is not yet supported everywhere as requested.
- AccessInviteService still has inviter grant/acceptance checks at lines 707, 1309, 1359 and 1411–1426.
  These are delegation/acceptance defenses, not the removed management classifier. They were left
  intact pending safe policy-backed replacement and acceptance tests; they are not claimed complete.
- ApplicationAccessService still reads binding/install rows in privileged scopes and derives grant
  authority through a policy UPDATE probe. Each endpoint needs its actual action and governed rows.
- UserRealmRoleResource's focused grant/assigned-users paths need a complete governed-read/write audit.
- Superuser cross-tenant invite creation still depends on existing tenant selection and scope snapshot
  rules; it has not been proven against a database.
- Invite acceptance is still token-proved for the accepting caller, but inviter entitlement revalidation
  remains; no claim is made that every role-dependent acceptance branch has been removed.
- The full per-endpoint role/realm/SYSTEM acceptance matrix has not been implemented or verified.
- The migration tool is a conservative inventory, NOT an exact before/after policy simulator. It only
  covers exported membership rows, omits identities without rows and custom/group-policy effects.
  Do not use it to claim every affected identity has been found.
- Policy priority compatibility remains unresolved: Enterprise's candidate pack uses -30/-20/-10
  to precede legacy final admin priority 0 while following system priority -100. These violate the
  documented positive priority bands and must be reconciled before acceptance.

The lexical role/authorization inventory is access-policy-role-inventory.txt. It includes collection
membership and grant validation as well as authorization; it is not a completed semantic audit.

Reproduce focused tests:

    mvn -q -pl quantum-system-rest -am test -Dtest=AccessMemberPolicyTest,PermissionResourceAuthorizationTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:/Users/mingardia/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
    python3 -m unittest discover -s tools/realm-access -p 'test_*.py'

Read-only live inventory preparation (operator supplies a read-only URI already targeting Auth's catalog):

    mongosh "$AUTH_READ_ONLY_URI" --quiet tools/realm-access/export.mongosh.js > /tmp/auth-access-snapshot.json
    python3 tools/realm-access/audit.py /tmp/auth-access-snapshot.json

The Mongo export script has not been live-validated; confirm collection names against the deployment's
Morphia mapping before using its output. It projects only membership/role metadata, never password hashes
or tokens. No command in this tool writes data. Configured membership-admin roles can be added to the
snapshot's membershipAdminRoles list. Output contains identity metadata and should remain private.

Commit outcome: sandbox denied creating framework/.git/worktrees/access-policy-gates/index.lock.
Both git add and git commit failed. Changes are UNSTAGED, not staged; no commit SHA exists.
BRIEF.md remains untracked and was excluded from the explicit git add paths. Current branch:
codex/access-policy-gates. No push was attempted.
