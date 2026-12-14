# Access policy candidate — Round 8b

## Round 8b: lifecycle fixture corrections

The orchestrator reported 128 Mongo-backed tests on `ccae8095`, with one failure
and one error, both in the new lifecycle fixtures. This round changes tests only:

- `SystemCredentialStartupLifecycleTest` selects `quantum-system` for both the
  fresh and repaired SYSTEM credential login, avoiding the legitimate
  `ApplicationSelectionRequired` response. The repaired login now also reports
  its negative response on failure.
- `IdentityStoreLifecycleTest` supplies an authenticated Quarkus identity using
  `@TestSecurity` with admin/user roles, following the existing resource-test
  pattern. Its distinct framework PrincipalContexts still drive tenant A,
  tenant B and SYSTEM policy/row scopes. All storage, login, listing, isolation,
  delete refusal and teardown assertions are retained. CredentialsResource
  already allows the admin role; the reported anonymous CDI invocation does
  not demonstrate a product authorization defect.

The non-Mongo Maven command below passed again: **127 tests across 17 suites**,
zero failures, errors or skips, and both changed Mongo fixtures compiled.
Log: `/tmp/r8b-tests.log`. `git diff --check` passed. Mongo execution remains
with the orchestrator as requested; these two corrected fixtures are not yet
runtime-verified. No product or Enterprise code changed, and no commit, push,
install or shared Maven repository write was performed.

## Round 8 context

Round 8 starts at `2bb4408a` and retains the owner's uncommitted
`AddSystemUserCredential` SYSTEM classification change. Framework-only candidate:
Enterprise's Auth service already includes `quantum-system-management` and sets
`quantum.security.identity-store-realm`, so no Enterprise source change is needed.
No Auth data, policy datasets, built-in rules, BRIEF.md, tokens, public endpoint
signatures or response shapes were changed. No install, push or deployment ran.

## Mechanism and affected clients

- `MorphiaRepo.repositoryDataStore` is the common realm-to-datastore boundary.
  Its default is unchanged. `IdentityMorphiaRepo` uses the existing optional
  `quantum.security.identity-store-realm` setting for credentials, memberships
  and profiles. All inherited realm-based CRUD and custom repository lookups
  pass through it. Explicit Datastore/session overloads retain transaction-owner
  placement. Profile's partial collection of CRUD overrides is consolidated here.
- The caller's PrincipalContext and ResourceContext are not rewritten for storage.
  Target realm/application policy selection and tenant filters continue to use
  the admitted caller. Delete hooks receive the actual storage realm.
- `IdentityStoreRequestRealm` recognizes CRUD resources by their model, and
  membership-list resources by the existing USER_REALM_ROLE functional mapping.
  Migration checks validate the identity store; realm setup does not create or
  migrate the caller's app database for these requests. App data resources still
  require their app schema; an outdated identity store is still rejected.
- Auth still needs the target realm catalog and active tenant memberships, read
  through the system directory, for admission and policy application ownership.
  It does not need target-realm identity collections. No startup-migrate setting
  or new request headers were introduced.
- `IdentityStoreStartupHook` uses the existing post-migration hook to repair only
  the configured system credential's account type on every local identity-owner
  start. The migration's fresh SYSTEM classification is preserved. Repair is
  idempotent and does not reset passwords or manufacture a profile.
- The reported system teardown failure also required fixing tenant selection:
  a directory-classified SYSTEM credential may select a registered active tenant
  without a personal membership. Ordinary USER accounts still require membership;
  realm/application admission and policy evaluation remain in force. The effective
  credential is used, so impersonating a USER does not inherit SYSTEM treatment.

Clients of Auth now find new identity records in its sign-in store regardless of
selected app realm. Deployments without the existing identity-store setting retain
legacy repository placement. Previously misplaced records are not moved by this
candidate; any data repair remains a separate operator action.

## Tests and evidence

New tests:

- `IdentityRepositoryRoutingTest`: credential/membership/profile CRUD overloads
  reach the configured identity datastore, including explicit app-realm inputs;
  model type resolution and omitted/blank configuration retain compatibility.
- `AddSystemUserCredentialTest`: fresh SYSTEM classification, USER repair and a
  second run with no save (mocked repository/provider).
- `IdentityStoreStartupHookTest`: every local identity-owner start invokes repair;
  non-identity and remote deployments do not.
- `IdentityStoreLifecycleTest` (Mongo): real resource create and metadata update,
  system-store placement, provider password sign-in, membership/member listing,
  foreign-tenant invisibility and delete refusal, system delete by refName. It
  invokes resource methods with explicit test security contexts, not HTTP.
- `SystemCredentialStartupLifecycleTest` (Mongo): fresh system credential signs
  in without UserProfile; startup repair changes USER to SYSTEM; second repair
  preserves version/hash and still needs no profile or local bootstrap.

Existing tests extended without weakening expectations:
`MigrationCheckRequestFilterTest` covers identity CRUD from an unmigrated home
realm, identity-store failure, unset configuration and normal app-data rejection;
`RealmSetupRequestFilterTest` proves no app setup for identity requests;
`PrincipalContextResolverRefusalTest` proves SYSTEM tenant selection without a
personal assignment and rejection of unknown tenants and ordinary USER callers.
The existing Round 7 policy/tenant-isolation suites are also included.

All **127 selected non-HTTP tests passed across 17 suites**, with zero failures,
errors or skips. The final reactor also compiled both new Mongo-backed fixtures
and all affected module test sources. `git diff --check` passed. The startup-hook
unit fixture initially omitted required DataDomain/scope values; those fixture
values were corrected without changing any production expectation. The aggregate
module has no Mockito dependency, so its Mongo fixtures use JDK/Mutiny fixtures.
The full runtime unit suite also passed: **410 tests in 45 suites**, zero failures,
errors or skips. Accounting for overlap with the selected suites above, the total
is **453 distinct passing non-HTTP tests in 58 suites**. Runtime evidence:
`/tmp/r8-runtime-units.log`; the exact 45-suite selector is in
`/tmp/r8-runtime-unit-suites.txt`. It consists of every runtime `*Test.java` except
the eight `@QuarkusTest` HTTP suites.

The three HTTP suites were attempted: `AuthorizationLifecycleHttpTest`,
`CrossApplicationAHttpTest`, `CrossApplicationBHttpTest`. Quarkus reached startup,
but all three boots failed at server bind with `java.net.SocketException:
Operation not permitted` (3 boot errors, 13 skipped cases). This is not a passing
HTTP result. Initial attempts also hit Quarkus's cached path to a read-only
`~/.m2` dependency; copying morphia-core into the authorized scratch repository
and removing the generated runtime test-app-model cache resolved that build issue.
No shared Maven repository writes succeeded or were authorized.

Policy lint ran against Enterprise's current realm-access-policies directory
using the existing built `quantum-cli/target/quarkus-app/quarkus-run.jar`: exit 0,
zero errors, 21 existing PRIORITY_BAND warnings. Policy content is unchanged.

## Reproduce

Every Maven invocation uses these options (no install):

```sh
-Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r8 \
-Dmaven.repo.local.tail=$HOME/.m2/repository -o
```

Non-Mongo verification and compilation of all affected modules/test sources:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r8 -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework,quantum-system-management,quantum-system-rest -am test -Dtest=IdentityStoreStartupHookTest,IdentityRepositoryRoutingTest,UserProfileRepoIdentityStoreRealmTest,AddSystemUserCredentialTest,MigrationCheckRequestFilterTest,RealmSetupRequestFilterTest,PrincipalContextResolverRefusalTest,IdentityOnlySignedTenantSelectionTest,AccessRequestedTenantTest,RealmAccessPolicyPrecedenceTest,RealmPolicyApplicationResolverTest,AccessMemberPolicyTest,RuleFilterFailClosedTest,PermissionInspectionPolicyTest,PermissionResourceAuthorizationTest,SystemPrincipalAuthorityTest,TokenClaimReaderGuardTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Outside the sandbox, on the orchestrator's approved fresh Mongo replica-set fixture:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r8 -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework,quantum-system-rest -am test '-Dtest=IdentityStoreLifecycleTest,SystemCredentialStartupLifecycleTest,AccessInvite*Test,ApplicationAccessAuthorityTest,AccessMemberPolicyTest,AuthorizationLifecycleHttpTest,CrossApplicationAHttpTest,CrossApplicationBHttpTest' -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Mongo execution is left to the orchestrator as directed; compilation alone does
not establish persistent or end-to-end acceptance. Logs: `/tmp/r8-final-tests.log`, `/tmp/r8-final-compile.log`, `/tmp/r8-compile.log`,
`/tmp/r8-lifecycle-tests-3.log`, `/tmp/r8-policy-lint.log`.

## Delivery

Local staging was attempted with an explicit 23-file allowlist excluding BRIEF.md,
but the sandbox refused `framework/.git/worktrees/access-policy-gates/index.lock`
with `Operation not permitted`. No Round 8 commit was created; changes remain
unstaged for the orchestrator to commit. Enterprise is unchanged. No push, merge
or deployment.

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
