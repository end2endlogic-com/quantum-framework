# Access policy candidate — Round 7

Round 7 fixes the remaining Round 6 binding-list isolation failure on c6508752.
No built-in rules, policy priorities, provider/token contracts, Enterprise files,
Auth data or BRIEF.md changed. No install, push, migration or deployment ran.

## Cause and behavior

The requested tenant did **not** replace the principal's tenant. A binding with
`tenantIds=[A,B]` matched both the database's requested-B predicate and the
policy's caller-A predicate. The existing post-query projection then returned its
A slice, making the B request nonempty. Array predicates can match different
values in the same shared row.

`ApplicationAccessService.listBindings` now checks the explicit tenant selector
with the existing `bindingAuthority(..., "LIST")` policy probe before reading
rows. Denied selectors return an empty list. No role-string comparison or tenant
context override was added; SYSTEM and policy-granted realm-wide access retain
their existing authority. Unfiltered listing and tenant projection are unchanged.

`AccessInviteService.listTenantMembers` had the same overlap risk for shared
`authorizedTenantIds=[A,B]` memberships. It now checks an explicit selector using
the existing membership target-row probe extracted from permission inspection.
The probe sets the target's tenant, never the principal's. Permission inspection
continues using the same check. Own-tenant requests still work after a denial.
Clients intentionally lose the nonempty response to an unauthorized tenant
selector; public signatures and response shapes are unchanged.

## Verification

- **37 non-Mongo tests passed in 9 suites**, zero failures, errors or skips.
- The new `AccessRequestedTenantTest` failed on the original binding-list
  implementation before the fix (`expected true but was false`, line 60), then
  passed with the fix. It exercises both the legacy tenant filter and stored
  domain-specific filters, shared rows, no repository read on denied selectors,
  caller-context preservation, and own-tenant success after denial. Persistence
  is mocked; the policy evaluator is real.
- The reactor compiled the Mongo-backed fixtures. Mongo execution remains for
  the orchestrator on its wiped replica-set fixture, as requested. Compilation
  is not evidence of database acceptance.
- The original `anAdministratorSeesOnlyTheTenantsItAdministers` assertion and all
  other existing authorization expectations are unchanged.
- `git diff --check` passed. No policy data changed, so policy lint was not rerun.
  Round 6's lint result remains historical: zero errors, 21 priority warnings.

| Non-Mongo suite | Tests |
| --- | ---: |
| AccessRequestedTenantTest | 1 (legacy and stored-policy cases) |
| RealmAccessPolicyPrecedenceTest | 4 |
| RealmPolicyApplicationResolverTest | 2 |
| AccessMemberPolicyTest | 3 |
| RuleFilterFailClosedTest | 12 |
| PermissionInspectionPolicyTest | 5 |
| PermissionResourceAuthorizationTest | 1 |
| SystemPrincipalAuthorityTest | 1 |
| TokenClaimReaderGuardTest | 8 |

New Mongo regressions (compiled, not run):

- `ApplicationAccessAuthorityTest.foreignTenantSelectorsCannotWidenListingOrInspection`:
  admin A naming B gets empty binding/install/member lists, refusal for a shared
  binding read, and refusal for permission `check`, `checkWithIndex`, and
  `evaluateFunctionalAccess` with both index modes. Then own-A requests succeed.
- `AccessInviteMembershipAdminTest.foreignTenantMembersAndInviteReferencesStayOutsideTheSelectedTenant`:
  member service and resource reject the B selector even with an A/B membership;
  membership resource filtering, assigned-users, tenant-grant read, invite list
  and invite-reference inspection exclude B-only targets. Assigned-users and
  invite listing have no tenant selector; their foreign rows/references are
  checked through their existing API inputs instead.

Commands run (no `install`, all dependencies built in the reactor):

```sh
mvn -q -o -pl quantum-system-management -am test -Dtest=AccessRequestedTenantTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:/Users/mingardia/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
mvn -q -o -pl quantum-framework,quantum-system-management,quantum-system-rest -am test -Dtest=AccessRequestedTenantTest,RealmAccessPolicyPrecedenceTest,RealmPolicyApplicationResolverTest,AccessMemberPolicyTest,RuleFilterFailClosedTest,PermissionInspectionPolicyTest,PermissionResourceAuthorizationTest,SystemPrincipalAuthorityTest,TokenClaimReaderGuardTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:/Users/mingardia/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Orchestrator command with its approved fresh replica-set environment:

```sh
mvn -q -o -pl quantum-framework,quantum-system-management -am test -Dtest='AccessInvite*Test,ApplicationAccessAuthorityTest,AccessMemberPolicyTest,AccessRequestedTenantTest,RealmAccessPolicyPrecedenceTest' -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:/Users/mingardia/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Local evidence: `/tmp/access-r7-red.log`, `/tmp/access-r7-tests.log`, and the
selected modules' Surefire reports. Source lookup used local search after the
workspace index reported missing indexes; the status call was blocked by tool
approval policy. No planning tools were called.

## Delivery

Framework-only change. Enterprise remains at its existing commit. Git staging
was attempted with an explicit file list excluding BRIEF.md, but failed:
`Unable to create framework/.git/worktrees/access-policy-gates/index.lock:
Operation not permitted`. No Round 7 commit was created; all seven changed/new
files remain unstaged on c6508752. The orchestrator must commit them, excluding
BRIEF.md. Nothing was pushed.

## Retained checks: delegation, not management gates

Paths below are under `quantum-system-management/src/main/java/com/e2eq/framework/service/access/`.

| Location | Classification and reason retained |
| --- | --- |
| `AccessInviteService.java:757` | Acceptance grant-policy input: inviter admin entitlement controls whether the grant can reach the invitee's other tenants. It does not authorize list/create/revoke/resend. |
| `AccessInviteService.java:1348`, `:1351` | `requireRolesHeld`: inviter may delegate only held roles; reserved system/external roles cannot be handed out by an ordinary inviter. |
| `AccessInviteService.java:1411` | `requireApplicationsHeld`: application/wildcard delegation entitlement, including the existing admin exception. |
| `AccessInviteService.java:1438`, `:1453`, `:1466` | Revalidate inviter realm, requested roles, and existing invitee's carried flat roles at acceptance. A token must not create privileges the inviter cannot delegate. |
| `ApplicationAccessService.java:424` | `requireMayGrant`: declared application-role grantability and every affected tenant of a replacement binding; retained independently of LIST policy. |
| `ApplicationAccessService.java:617` | Explicit policy-based cross-realm install listing and global-role provenance; this is already a policy check, not a hard-coded admin classifier. |

The issuer's recorded `issuedBySystemPrincipal` flag is server-written acceptance provenance, not a
new request-time system classifier. Enterprise's candidate doc lists RoleGrantGuard and
RoleGrantReaderInterceptor delegation branches. Credential lookup, grant validation, identity
binding, token expiry/single-use and selected-realm admission are not replaced by management ALLOW.

## API-only access-report contract for the orchestrating session

`hx auth access-report` must read Auth APIs only and write no roles, memberships or policies.
Enumerate identities and their effective per-realm roles (credential, realm and applicable group
sources), realm topology, memberships and the applicable legacy/new policy sets. Do not infer
role authority from JWTs or only from one membership export. If an API cannot expose a required
fact, report it as unavailable; never fill it from Mongo or label the inventory complete.

For each identity/realm/action/tenant, compare current policy + former management gates with the
candidate policy and row scope. Include removed access and newly granted access, the source grant,
and the minimal proposed role. In particular:

1. Realm-wide legacy admin access or delegating-token issuance requires `superuser` in that realm
   under the candidate. Propose it as an operator decision, never automatically promote every
   admin. Own-tenant admin-only use needs no promotion. Include admins whose global/group roles
   previously opened multiple realms and mixed `admin,superuser` identities affected by priority 0.
2. Former configured membership-admin roles have no intrinsic authority now: report `admin` for
   own-tenant management where no policy already grants it. A role label alone is not evidence
   of active authority; account status and realm admission still apply.
3. List **every** membership with null/empty `authorizedTenantIds`, even non-admin or inactive rows.
   `dataDomain.tenantId=system.com` is catalog placement, not a proposed member tenant. A dedicated
   realm with exactly one verified tenant may propose that tenant; pooled, unknown or ambiguous
   topology requires review. Preserve and report regex grants separately; never expand them silently.
4. Also flag unintended candidate grants, active custom/group-policy effects, missing membership,
   SYSTEM exceptions and identities without a membership. Report any surviving legacy grant or incomplete replacement as a blocker. Do not write any proposed repair.

Preserved fixture expectation (the deleted utility's input/output):

| Identity / realm | Input | Expected report proposal |
| --- | --- | --- |
| `admin-a` / `realm-a` | roles `[admin]`, empty authorizedTenantIds, SINGLE_TENANT realm with sole tenant `tenant-a` | realm-wide management narrows and delegating issuance is denied; propose `[superuser]` for retained realm-wide duties; flag empty tenants and propose `[tenant-a]`; write nothing |

Additional required report cases: own-tenant-only admin → no automatic promotion; ordinary user
with empty tenants → tenant repair/review but no superuser; pooled empty tenants → review, no
inferred tenant; SYSTEM → unchanged exception; custom-policy authority → evaluate its actual
filters. Dev's erik@helixor.ai, helixor-service and mingardia are brief-supplied candidates for
review, not live-verified promotions. The new API command is not implemented in these worktrees.
