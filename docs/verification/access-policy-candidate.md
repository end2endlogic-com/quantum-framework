# Access policy candidate — Round 6

Round 6 supersedes earlier candidate reports. No push, deployment, role-data
change or live Auth write. BRIEF.md is excluded. No planning tools were used.

## Implementation and compatibility

- RuleContext's built-in system and priority-0 tenant-admin rules are unchanged.
  The owner revert da0e7152 stays. They need no vocabulary or seed policies.
- RealmPolicyApplicationResolver still selects Realm.applicationRef.entityRefName.
  Missing/blank/wildcard ownership selects global application scope `*`, not the
  request application's policies. System/shared realms reach normal policy and
  domain decisions without a new 403/503 ownership gate.
- The stored domain-specific access rules precede the built-in admin rule at
  -3/-2/-1 (superuser/admin/user). This is a deliberate Round 6 exception to the
  old positive-priority instruction: a final priority-0 rule otherwise prevents
  membership authorizedTenantIds and binding tenantIds filters from executing.
  Enterprise migrates exact old 10/20/30 candidates; no RuleContext change is needed.
- Binding and permission row probes now carry the target tenant in a copied
  DataDomain. A probe for B cannot accidentally pass the built-in tenant filter
  using caller A's partition. The caller remains unchanged.
- Retained checkpoint 6133b707: row denials copy the cached decision instead of
  poisoning later own-tenant checks; permission/install contexts use the realm
  application; MongoDbInitResource stamps the raw realm fixture's persisted version.
  This prevents Morphia treating its later ownership save as a duplicate insert.
- Fixed the checkpoint's test compilation error: AccessInviteServiceTest injects
  its own SecurityUtils instead of accessing a package-private base-class field.
- Stored-policy completeness is no longer a release gate. Enterprise changes the
  legacy platform wildcard principal in place rather than deleting policies.
  Application.uses admission and Auth's vocabulary publisher remain intact.

Provider and token interfaces are unchanged. Authorization behavior intentionally
changes for cross-tenant probes and realm-owned access policies. Without stored
policies, legacy built-in decisions apply; this does not promise the stored pack's
membership semantics in an unseeded realm. No OAuth/provider/lifecycle implementation
was changed in this round. The earlier provider probe is historical evidence, not
rerun here.

## Verification

102 tests passed across 12 non-Mongo suites, zero failures/errors/skips. The affected
Framework reactor installed locally and compiled all Mongo test fixtures. The
resolver test was red against the checkpoint before the fallback implementation.

| Suite | Tests |
| --- | ---: |
| RealmAccessPolicyPrecedenceTest | 4 |
| RealmPolicyApplicationResolverTest | 2 |
| AccessMemberPolicyTest | 3 |
| RuleFilterFailClosedTest | 12 |
| PermissionInspectionPolicyTest / PermissionResourceAuthorizationTest | 5 / 1 |
| SystemPrincipalAuthorityTest | 1 |
| ApplicationDeclarationValidatorTest | 34 |
| PolicyRepoBorrowedVocabularyTest / PolicyRepoApplicationScopeTest | 13 / 7 |
| VocabularyProcessorTest / TokenClaimReaderGuardTest | 12 / 8 |

The new precedence suite uses the real built-in initialization plus the stored
pack: system/shared fallback, own/foreign tenant rows, catalog partition versus
membership tenant, cached denial followed by own-tenant success, realm isolation,
and mixed-role precedence. AccessMemberPolicyTest checks the target-tenant probe.
No existing Mongo authorization expectation was relaxed. The fixture-only change
is the injection compile fix; the retained duplicate-insert regression test compiles.

Policy CLI exits **0**, with **0 errors and 21 PRIORITY_BAND warnings**. The warnings
are the scoped precedence exception above; they were not suppressed or described
as a clean warning-free lint. Mongo and live lifecycle verification were not run
in this sandbox and remain for the orchestrator on a wiped database.

```sh
mvn -q -o -pl quantum-framework,quantum-system-management,quantum-system-rest,quantum-vocabulary-processor -am install -Dtest=RealmAccessPolicyPrecedenceTest,RealmPolicyApplicationResolverTest,AccessMemberPolicyTest,RuleFilterFailClosedTest,PermissionInspectionPolicyTest,PermissionResourceAuthorizationTest,SystemPrincipalAuthorityTest,ApplicationDeclarationValidatorTest,PolicyRepoBorrowedVocabularyTest,PolicyRepoApplicationScopeTest,VocabularyProcessorTest,TokenClaimReaderGuardTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:/Users/mingardia/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
java -jar quantum-cli/target/quarkus-app/quarkus-run.jar policy lint /Users/mingardia/dev/mrisys/end2endlogic/quantum/quantum-enterprise/.worktrees/service-token-policy-gate/quantum-auth-service/src/main/resources/identity/realm-access-policies
# Orchestrator only, fresh replica-set fixture:
MONGODB_CONNECTION_STRING='mongodb://localhost:27217/?retryWrites=false&directConnection=true' mvn -q -o -pl quantum-framework,quantum-system-management -am test -Dtest='AccessInvite*Test,ApplicationAccessAuthorityTest,AccessMemberPolicyTest,RealmAccessPolicyPrecedenceTest' -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:/Users/mingardia/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Local logs: `/tmp/access-r6-red.log`, `/tmp/access-r6-install.log`,
`/tmp/access-r6-verified.log`, `/tmp/access-r6-lint.log`.

## Retained checks: delegation, not management gates

Paths below are under `quantum-system-management/src/main/java/com/e2eq/framework/service/access/`.

| Location | Classification and reason retained |
| --- | --- |
| `AccessInviteService.java:748` | Acceptance grant-policy input: inviter admin entitlement controls whether the grant can reach the invitee's other tenants. It does not authorize list/create/revoke/resend. |
| `AccessInviteService.java:1339`, `:1342` | `requireRolesHeld`: inviter may delegate only held roles; reserved system/external roles cannot be handed out by an ordinary inviter. |
| `AccessInviteService.java:1402` | `requireApplicationsHeld`: application/wildcard delegation entitlement, including the existing admin exception. |
| `AccessInviteService.java:1429`, `:1444`, `:1457` | Revalidate inviter realm, requested roles, and existing invitee's carried flat roles at acceptance. A token must not create privileges the inviter cannot delegate. |
| `ApplicationAccessService.java:419` | `requireMayGrant`: declared application-role grantability and every affected tenant of a replacement binding; retained independently of LIST policy. |
| `ApplicationAccessService.java:612` | Explicit policy-based cross-realm install listing and global-role provenance; this is already a policy check, not a hard-coded admin classifier. |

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

## Commit state

Commit/staging was attempted and refused: git could not create
`framework/.git/worktrees/access-policy-gates/index.lock` (Operation not permitted).
The reviewed changes remain unstaged on checkpoint da0e7152; no new commit SHA.
BRIEF.md was not edited/staged; nothing was pushed. The orchestrator can commit
the files listed by git status, excluding BRIEF.md.
