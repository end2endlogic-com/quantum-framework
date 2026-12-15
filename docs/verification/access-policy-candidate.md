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

## Round 9 — Auth access storage and membership partition

Round 9 supersedes the earlier storage notes. Framework source only; Enterprise
and BRIEF.md are unchanged. No Auth data, shared Maven snapshots, seed policies,
built-in rules, startup migration settings, or remote branches were changed.

- `AccessInviteRepo` and `PolicyRepo` reuse `IdentityMorphiaRepo`. Explicit realm
  CRUD and custom invite/token/transition and policy-import/rule-load queries use
  the configured store. The existing policy-store setting takes precedence for
  policies. Central invite operations retain the target `scope.realmRefName`,
  including token lookup and atomic transitions.
- `IdentityStoreRequestRealm` routes migration ownership for invites, policy CRUD
  and the permission **check** action to their store. It still fails for an
  outdated store and leaves unrelated app resources governed by app migration.
  The reported policy 409 was the request-realm check; PolicyRepo also had a
  second gap: explicit-realm overloads/custom queries bypassed its default-realm
  override. Both are corrected.
- Auth permission checks select the realm catalog's owning application through
  `RealmPolicyApplicationResolver` (global scope for unowned/shared realms).
  Policy save/list use that same bounded policy scope; refresh invalidates the
  target authorization realm, not the physical store. Caller tenant/roles stay
  intact; naming another tenant does not qualify as self-inspection. Embedded
  permission checks retain explicit application selection when no identity store
  is configured.
- `IdentityRoleResolver` no longer falls through to app-local profiles/groups in
  an identity-store deployment. Central groups and target-realm assignments
  remain authoritative. Embedded deployments retain the local-group path.
- `UserRealmRoleRepo` derives a single concrete tenant's partition from its active
  realm-directory membership before write-policy enforcement. Owner, segment,
  location and transaction coordinates are preserved. Missing directory entries
  fail closed. Full saves are required for tenant-grant changes. REST
  `DATA_DOMAIN_NOT_PERMITTED` governance remains in place. Multi-tenant, pattern,
  wildcard and empty grants retain their existing/creator partition; no union of
  visibility is introduced. No existing records are bulk repaired.

No requested core operation now needs the app database. This does not migrate
previous app-local invite/policy rows; those rows were not copied or deleted.

### Verification

181 distinct non-Mongo tests in 28 classes passed (175 in the broad run plus 5
policy-resource tests and 1 new permission-check regression). The final resource
run passed all 7 checks. The new permission check proves realm-owner selection
and refuses self-inspection in a different tenant.
New coverage: `UserRealmRoleTenantStampTest` (5), `PolicyStoreRoutingTest` (2),
expanded identity repository routing/migration tests, and central-only group
lookup in `IdentityRoleResolverRolesRealmTest`. The tenant-stamp test also checks
preservation of the auxiliary domain coordinates.

`IdentityStoreLifecycleTest` compiles with new Mongo assertions for:

- system-created T1 membership partition, T1 visibility in both lists, T2 absence;
- T1 invite create/list/revoke in Auth's store, T2 refusal, and wrong-realm token
  lookup/atomic-transition refusal;
- permission check returning a real response and T2 inspection refusal;
- direct policy creation in the app's scope but Auth's store, and T2 invisibility.

The migration-filter unit fixture checks these resource mappings against an
unmigrated home realm and rejects an outdated Auth store. The Mongo lifecycle
fixture drives real resources/services under framework contexts plus TestSecurity;
it is not an HTTP migration-filter integration test. Mongo execution is left to
Claude as requested. Existing test expectations were not weakened.

Policy lint: existing `quantum-cli/target/quarkus-app/quarkus-run.jar` against
Enterprise's unchanged `quantum-auth-service/src/main/resources/identity/realm-access-policies`:
exit 0, **0 errors**, 21 pre-existing priority-band warnings.
Logs: `/tmp/r9-final-tests.log`, `/tmp/r9-resource-tests.log`,
`/tmp/r9-stamp-tests.log`, `/tmp/r9-policy-lint.log`.

All Maven commands use `-o`,
`-Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r9`, and
`-Dmaven.repo.local.tail=$HOME/.m2/repository`; no install.

Mongo rerun (outside this sandbox, approved test fixture):

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r9 -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework,quantum-system-rest -am test '-Dtest=IdentityStoreLifecycleTest,SystemCredentialStartupLifecycleTest,AccessInvite*Test,ApplicationAccessAuthorityTest,AccessMemberPolicyTest,AuthorizationLifecycleHttpTest,CrossApplicationAHttpTest,CrossApplicationBHttpTest' -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Non-Mongo broad run (175 tests, before the additional permission-check regression):

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r9 -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework,quantum-system-management,quantum-system-rest -am test -Dtest=IdentityRepositoryRoutingTest,PolicyStoreRoutingTest,UserRealmRoleTenantStampTest,UserRealmRoleRepoDefaultTenantTest,UserProfileRepoIdentityStoreRealmTest,MigrationCheckRequestFilterTest,RealmSetupRequestFilterTest,IdentityRoleResolverDirectoryModeTest,IdentityRoleResolverRolesRealmTest,IdentityRoleResolverApplicationScopeTest,IdentityRoleResolverPlatformGroupTest,IdentityStoreStartupHookTest,AddSystemUserCredentialTest,PrincipalContextResolverRefusalTest,IdentityOnlySignedTenantSelectionTest,AccessRequestedTenantTest,RealmAccessPolicyPrecedenceTest,RealmPolicyApplicationResolverTest,AccessMemberPolicyTest,RuleFilterFailClosedTest,PermissionInspectionPolicyTest,PermissionResourceAuthorizationTest,SystemPrincipalAuthorityTest,PolicyRepoApplicationScopeTest,PolicyRepoBorrowedVocabularyTest,TokenClaimReaderGuardTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Final resource regression run and reactor test compilation:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r9 -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework,quantum-system-rest -am test -Dtest=PermissionResourceAuthorizationTest,PolicyResourceBaselineTest,PolicyResourceListMergeTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Round 9 commit attempt: staging the explicit 18-file set (excluding BRIEF.md)
was refused by the filesystem sandbox: `framework/.git/worktrees/access-policy-gates/index.lock:
Operation not permitted`. No commit was created; all changes remain unstaged for
Claude to commit. Nothing was pushed.

## Round 10 — permission parity, direct principal matching, application registry

Framework only. No Enterprise files, BRIEF.md, Auth data, seed policy priorities,
or startup migration settings changed. No install, push, merge, or deployment.

Causes and fixes:

- The generic single-row permission evaluator wraps resource fields under
  `resource` and places the principal's `dataDomain` at the root. Repository row
  filters address the row itself. For the requested member VIEW/LIST and invite
  CREATE operations, `PermissionResource` now delegates to `AccessInviteService`:
  membership checks share the real member query and tenant selector guard;
  invite checks share creation's scope validation/acceptance-policy partition
  preparation and `RuleContext.enforceWriteFilters`. Membership snapshots are
  selectors over persisted rows, not invented rows. Empty visible results mean
  DENY in the preview and an empty list in the real read. Self inspection keeps
  the admitted principal's roles, tenant, custom claims and delegation context.
  Legacy invite `resource.dataDomain` is treated as a scope claim; `resource.scope`
  accepts the actual request-body shape. Delivery and provisioner side effects
  are not performed or promised by an authorization preview.
- `/access/members`' HTTP action was VIEW while the service additionally demanded
  LIST. The service now uses VIEW too, so a direct VIEW grant reaches the same
  governed read. The separate membership CRUD list continues to require LIST.
  Existing wildcard admin/superuser policies retain their behavior. A custom
  LIST-only policy never passed the member endpoint's existing HTTP VIEW gate.
- Direct policy lookup was case-sensitive at Mongo's `principalId` query while
  `RuleContext.buildEffectiveIdentities` lowercases identities. The local round-9
  lifecycle report shows `...-userT1` in the saved direct policy. With realm
  caching off (the default), that row was never fetched. `PolicyRepo` now uses
  anchored, regex-quoted, case-insensitive identity matches, consistent with
  SecurityURI matching. No cache workaround or data rewrite was added; existing
  save/delete invalidation remains. The regression warms a denial, writes a
  mixed-case USER grant through the resource, checks both decision and real member
  access, deletes it, then checks denial again.
- Application models were absent from `IdentityStoreRequestRealm`; additionally,
  `ApplicationRepo` pinned only the default-realm path, leaving explicit-realm CRUD
  able to open an application database. It now uses `IdentityMorphiaRepo` and routes
  explicit realm calls to its global registry store. Migration checks for the
  application resource use Auth's configured identity store. Registry authorization
  and full-record role updates keep the existing ApplicationRegistryScope behavior.

Changed production files: `AccessInviteService`, `PermissionResource`,
`PolicyRepo`, `ApplicationRepo`, `IdentityStoreRequestRealm`. Documentation of
record: permissions.adoc, auth.adoc and the security-runtime README.

Tests added/extended:

- `IdentityStoreLifecycleTest`: Mongo-backed real resource/service parity,
  mixed-case grant then deletion, member visibility in both lists, same/foreign
  tenant invite requests, and application read/full-record role update in Auth's
  store. Existing expectations were retained.
- `AccessRequestedTenantTest`: preview and real path both reject a foreign tenant,
  allow the selected tenant and restore caller context; its mocked system principal
  now has the catalog realm required for the newly exercised successful query.
- `AccessInvitePermissionPreviewTest`: real RuleContext and write-filter guard,
  with mocked directory/acceptance-policy seams; both actual-body and legacy snapshot
  shapes, T1/T2 scope claims, and refusal when an acceptance policy places a row
  outside the allowed partition.
- `PermissionResourceAuthorizationTest`: management dispatch retains the admitted
  principal while passing the target tenant separately.
- `IdentityRepositoryRoutingTest` and `MigrationCheckRequestFilterTest`: application
  CRUD uses Auth's store, an unmigrated home realm is not consulted, and an outdated
  Auth store still fails closed.

Mongo tests are compiled, not executed in this sandbox. The resource lifecycle
fixture does not itself exercise HTTP migration filters; the migration fixture
checks routing separately. Claude should rerun the following exact list, including
existing compatibility fixtures and the application registry HTTP test:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r10 -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework,quantum-system-rest -am test '-Dtest=IdentityStoreLifecycleTest,SystemCredentialStartupLifecycleTest,AccessInvite*Test,ApplicationAccessAuthorityTest,AccessMemberPolicyTest,ApplicationRegistrySystemDomainTest,AuthorizationLifecycleHttpTest,CrossApplicationAHttpTest,CrossApplicationBHttpTest' -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Lint: the existing quantum-cli runnable against the unchanged Enterprise
realm-access-policies pack exits 0: **0 errors, 21 existing priority-band warnings**
(`/tmp/r10-policy-lint.log`). No changed CLI or policy code requires rebuilding it.

The attached code index reported no indexed source modules. A subsequent
workspace-status request was refused with `MCP tool call requires approval, but
approval policy is never`; index-based review could not be completed. Local source
review and `git diff --check` were used; no index-review approval is claimed.

Non-Mongo verification: **90 distinct tests in 18 classes passed** across the
routing/policy runs and final focused run. `/tmp/r10-focused3-tests.log` exits 0
and includes successful reactor test compilation of `IdentityStoreLifecycleTest`.
The new selector and invite preview tests exercise the real RuleContext and query
predicate/write guard; only their directory/storage boundaries are mocked.
The consolidated equivalent command is:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r10 -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework,quantum-system-rest -am test -Dtest=IdentityRepositoryRoutingTest,PolicyStoreRoutingTest,MigrationCheckRequestFilterTest,RealmSetupRequestFilterTest,PermissionResourceAuthorizationTest,PermissionInspectionPolicyTest,PolicyRepoApplicationScopeTest,PolicyRepoBorrowedVocabularyTest,AccessRequestedTenantTest,AccessInvitePermissionPreviewTest,AccessMemberPolicyTest,RealmAccessPolicyPrecedenceTest,RealmPolicyApplicationResolverTest,RuleFilterFailClosedTest,SystemPrincipalAuthorityTest,PolicyResourceBaselineTest,PolicyResourceListMergeTest,TokenClaimReaderGuardTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

HTTP compatibility attempt: `AuthorizationLifecycleHttpTest`,
`CrossApplicationAHttpTest`, and `CrossApplicationBHttpTest` could not start their
HTTP server: `java.net.SocketException: Operation not permitted`. The runner
reported 16 tests, 3 startup errors, 13 skipped; none passed in this attempt.
They remain in the external rerun command above. Log: `/tmp/r10-http3-tests.log`.
Before that attempt, stale generated `target/quarkus/bootstrap/test-app-model.dat`
referenced deleted m2-r8 artifacts; it was removed. The custom morphia-core 3.0.2
JAR/POM were copied from the read-only Maven tail into m2-r10 so Quarkus could write
its generated index there. No install or successful write into ~/.m2 occurred.

Final local review: `git diff --check` passes. Mongo execution, HTTP compatibility,
and the external lifecycle battery remain acceptance gates; no deployed result is
claimed. Enterprise is clean and unchanged.

Commit blocked: `git add` of the explicit 15-file set (excluding BRIEF.md) was
refused at `framework/.git/worktrees/access-policy-gates/index.lock` with
`Operation not permitted`. No commit was created; changes remain unstaged for
Claude to commit. Nothing was pushed.

## Round 11 — system application-policy list and teardown

The reproduced `APPLICATION_SCOPE_REQUIRED` is downstream of admission:
`PolicyResource.getList` calls `AccessInviteService.openPolicyScope`, which uses
an application-less framework SYSTEM principal and a resource carrying
`quantum-system`. The governed row query accepts that pair. The default
`uiActions` pass in `MorphiaRepo.fillUIActions` then discarded the resource's
application and constructed its action context from the application-less
principal. `RuleContext.resolveApplicationId` correctly refused that new pair.
The new unit test reproduced the exact exception before the production edit.
It also exposed that the old action projection silently discarded mismatched
resource applications.

`MorphiaRepo.fillUIActions` now retains the current resource application, using
the principal's application only when the resource names none, exactly as the
existing RuleContext scope resolution does. It does not rewrite the principal,
change admission, interpret `X-Application-Id` as a grant, or weaken the required
scope check. Policy row queries and DELETE still use the existing authorization
and filters. No SecurityFilter or RuleContext changes were needed.

The requested group-list path had a second reproducible defect: `UserGroupRepo`
pinned default CRUD to Auth's identity store but an explicit `X-Realm` overload
opened the app database. `UserGroupStorageRoutingTest` failed on that boundary
before the fix. UserGroupRepo now inherits `IdentityMorphiaRepo`, and
`IdentityStoreRequestRealm` includes UserGroup for migration/setup routing.
Unset identity-store configuration preserves embedded placement. No stored data,
policy records, token contracts, public endpoint signatures or role grants change.
The explicit-realm placement correction applies to identity-store deployments;
existing app-local groups are not moved. Enterprise is unchanged.

Changed production files: MorphiaRepo.java, UserGroupRepo.java and
IdentityStoreRequestRealm.java. Guidance: permissions.adoc, auth.adoc and the
security-runtime README. Tests:

- `MorphiaRepoUIActionScopeTest`: real RuleContext with required application scope;
  SYSTEM policy/group action calculation, mismatch refusal and principal-only scope.
  Before: 3 tests, 2 failures. After: 3 passed.
- `UserGroupStorageRoutingTest`: explicit realm routes to Auth; embedded realm is
  retained. Before: 2 tests, 1 failure. After: 2 passed.
- `IdentityRepositoryRoutingTest` and `MigrationCheckRequestFilterTest`: extended
  their existing matrices to groups; no old expected behavior was relaxed.
- `IdentityStoreLifecycleTest`: added a Mongo-backed resource test, with required
  application scope enabled after fixture bootstrap, for SYSTEM filtered policy
  and group lists with and without X-Realm, policy DELETE by id, and a different
  application's tenant admin unable to read/delete those tenant rows despite
  naming the target app in the header/filter. It retains default UI actions.
  This exercises resources and repositories, not the HTTP authentication filter.
  Its Mongo execution and the external HTTP battery remain acceptance gates.

Focused verification: **52 tests passed in 11 classes**, with successful reactor
compilation including the new Mongo fixture. Log: `/tmp/r11-focused.log`.

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11 -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework,quantum-system-rest -am test -Dtest=MorphiaRepoUIActionScopeTest,UserGroupStorageRoutingTest,IdentityRepositoryRoutingTest,PolicyStoreRoutingTest,MigrationCheckRequestFilterTest,RealmSetupRequestFilterTest,AccessMemberPolicyTest,SecurityFilterAuthorityAdmissionTest,PolicyResourceListMergeTest,PolicyResourceBaselineTest,TokenClaimReaderGuardTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Exact Mongo regression list to rerun (new lifecycle coverage plus existing
membership/binding/catalog compatibility):

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11 -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework,quantum-system-rest -am test '-Dtest=IdentityStoreLifecycleTest,AccessInviteMembershipAdminTest,ApplicationAccessAuthorityTest,ApplicationRegistrySystemDomainTest' -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Policy lint used the existing unchanged quantum-cli runnable and unchanged
Enterprise realm-access-policies pack: exit 0, **0 errors, 21 existing priority-band
warnings** (`/tmp/r11-policy-lint.log`). No CLI/policy source changed.

The code-index status request was refused (`MCP tool call requires approval, but
approval policy is never`); search reported no indexed source modules. Review used
local source and `git diff --check`, not an index-backed approval. No planning
calls, install, push, deployment or Auth data changes were made. BRIEF.md was not
edited or staged.

HTTP compatibility: `AuthorizationLifecycleHttpTest`, `CrossApplicationAHttpTest`
and `CrossApplicationBHttpTest` were attempted. After removing the stale generated
runtime test-app-model (which referenced deleted m2-r10 artifacts) and copying the
custom Morphia JAR/POM from the read-only Maven tail into m2-r11, Quarkus failed
at HTTP startup with `java.net.SocketException: Operation not permitted`.
**16 reported, 3 startup errors, 13 skipped; no passed HTTP tests.**
Log: `/tmp/r11-http-retry.log`. No write to ~/.m2 or `mvn install` was used.

External HTTP rerun:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11 -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-security-runtime -am test -Dtest=AuthorizationLifecycleHttpTest,CrossApplicationAHttpTest,CrossApplicationBHttpTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Additional runtime verification: **167 tests passed in 18 classes** using
`-pl quantum-security-runtime -am test '-Dtest=SecurityFilter*Test,MigrationCheckRequestFilterTest,RealmSetupRequestFilterTest'`
with the same Maven repository and Mockito flags (`/tmp/r11-runtime.log`).
Together with the focused run this is **191 distinct passing non-Mongo tests**;
the 28 overlapping tests are counted once. Final `git diff --check` passed.

Commit blocked: staging the explicit 12-file change set (excluding BRIEF.md)
failed at `framework/.git/worktrees/access-policy-gates/index.lock` with
`Operation not permitted`. No commit was created; all changes remain unstaged
for the orchestrating session. Nothing was pushed. Enterprise remains clean.

## Round 11-G — tenant admin supplied only by a user group

Added `IdentityStoreLifecycleTest#tenantAdminGroupGrantsMembersAndPermissionUntilMembershipIsRemoved`.
The existing profile configures both identity and policy stores to the system realm,
as Auth does. The Mongo fixture gives the user only `user` on the credential and
realm membership, creates a separate T2 membership, and has a T1 admin save an
application-scoped, T1-owned group through `UserGroupResource`. It checks central
storage, `USERGROUP` as the only source of `admin`, fresh `IdentityRoleResolver`
resolution, the real member-list service's exact T1 result and empty T2 result,
and agreement with `PermissionResource.check`. Reading and saving the full group
without the member must make the next resolution and both decisions deny again;
no test-side cache invalidation occurs between grant and removal.

This is resource/service and Mongo integration coverage, not HTTP authentication
or browser coverage. No production resolver, public interface, existing expectation,
or policy was changed.

Offline reactor compilation (including the new test) succeeded as part of the
focused test command. All 18 tests in `IdentityRoleResolverDirectoryModeTest`,
`IdentityRoleResolverPlatformGroupTest`, `IdentityRoleResolverApplicationScopeTest`,
`IdentityRoleResolverRolesRealmTest`, and `UserGroupStorageRoutingTest` passed.
Log: `/tmp/r11g-focused.log`. Policy lint of the unchanged Enterprise realm pack
using the existing CLI succeeded with 0 errors and 21 existing priority warnings
(`/tmp/r11g-policy-lint.log`).

Exact Mongo regression command:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework -am test '-Dtest=IdentityStoreLifecycleTest#tenantAdminGroupGrantsMembersAndPermissionUntilMembershipIsRemoved' -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

No Maven install, push, planning calls, deployment, or BRIEF.md edits.

The first Mongo attempt stopped during Quarkus augmentation: the custom Morphia
indexer tried to write `morphia-core-3.0.2-jar.idx` into the read-only Maven tail.
Copied only its JAR/POM into m2-r11s and removed this module's generated
`target/quarkus/bootstrap/test-app-model.dat` before retrying. No successful
write to ~/.m2 occurred. Initial log: `/tmp/r11g-mongo.log`.

The retry reached startup but hit `java.net.SocketException: Operation not permitted`
(`/tmp/r11g-mongo-retry.log`): sandbox networking blocks Mongo-backed acceptance.
No passing Mongo result is claimed. Run the exact command above outside this
sandbox. Compile and the 18 non-Mongo results remain successful.

`git diff --check` passed. Staging the two explicit changed files failed with
`Operation not permitted` at `.git/worktrees/access-policy-gates/index.lock`.
No commit was created; the test and this report remain unstaged for the
orchestrating session to commit. BRIEF.md is untouched.
Stopped the retry with Ctrl-C (exit 130) after the socket denial and
`MongoTimeoutException`, rather than leaving startup waiting on unavailable Mongo.

## Round 11-F and addition — dedicated platform security inputs

Implemented in Framework only; no Enterprise source change, Auth data change,
Maven install, push, merge, deployment, BRIEF edit or planning-state mutation.

- `DedicatedSecurityInputs` in REST core is the single fixed-value validator.
  It rejects case-insensitive `system` in UserRealmRole, UserAppRole, UserGroup,
  credential and invite grant inputs, including indexed field pairs and every
  inherited bulk update alias. User/profile creation also uses it before invoking
  the provider. Other roles continue through the existing policy/delegation checks.
- `BaseResource` invokes the validator for saves and pairs. `CSVImportHelper`
  checks parsed rows, previews (including profiles), batches and session commit,
  so a session prepared before this change is rechecked. Validation follows profile
  transformations as well as raw parsing. CSV may already have imported earlier
  valid batches before a later invalid batch; this change does not make imports atomic.
- General credential inputs reject non-empty values for the seven named access
  fields. Both JSON `superUser` (existing spelling) and `superuser` are recognized.
  The typed 400 response contains `code`, `statusMessage` and `message` naming
  the dedicated endpoint. `BadRequestExceptionMapper` preserves this specific
  envelope; its other error handling remains unchanged.
- New `CredentialAccessResource`: `PUT /security/credential-access`, method-level
  `@RolesAllowed("system")`, governed CredentialRepo read/save in the identity
  store. Exactly one userId/refName selects the credential. Read the entire stored
  row, replace the seven access fields, save it; omission/null clears a field.
  Returns 204 without exposing credential data. OpenAPI and auth.adoc describe it;
  system-api-inventory.md includes it.
- Internal repositories, provider contracts, AddSystemUserCredential, seeds and
  service/machine issuance are not subject to REST input validation. Bootstrap
  tests retain system credential creation and internal system membership planning.

Affected clients: all callers, including system principals, must use the Auth
service's PUT /security/system-role for system role grants and this new endpoint
for non-empty credential access values. Ordinary credential write payloads must
omit those values. This is the requested intentional denial change, not a change
to policy authority or provider method descriptors. No generated client was added.

Verification:

- The initial validator test failed compilation before the implementation existed.
- Focused offline reactor test run compiles the changed modules and Framework's
  Mongo/HTTP tests. Suites: DedicatedSecurityInputsTest (6),
  DedicatedSecurityResourceTest (5), CSVImportDedicatedSecurityTest (4),
  CSVImportHelperServerOnlyColumnsTest (4), SystemApiRoleCheckTest (50),
  AddSystemUserCredentialTest (1), SystemApiAnnotationTest (3),
  CreatedUserRealmAssignmentTest (10), BaselineIdentitySeedSystemOnlyTest (2).
- Resource tests cover every generic pair/bulk alias, the dedicated read/save
  behavior and preservation of other credential state, other roles reaching a
  policy denial, JSON aliases, typed error mapping, direct CSV, preview/profile,
  and revalidation of previously prepared import sessions.
- Existing IdentityStoreLifecycleTest now creates its ordinary credential without
  realmRegEx (the home realm remains in DomainContext), tests the T1 admin's
  forbidden realmRegEx update and retains its ordinary metadata edit/login checks.
  SystemApiBoundaryHttpTest adds real HTTP system-only access replacement/clearing,
  admin/superuser denial and general-input refusal even for the system caller.
  These Mongo-backed acceptance tests are compiled, not executed in this sandbox;
  rerun them externally as in the earlier rounds. Non-Mongo role checks are not
  claimed as HTTP or database evidence.
- Policy lint, using the existing unchanged CLI runnable and unchanged Enterprise
  realm-access pack: exit 0, 0 errors, 21 existing priority warnings.
  Logs: `/tmp/r11f-focused.log`, `/tmp/r11f-policy-lint.log`.
- Helixor Code workspace status was unavailable: tool approval required under an
  approval-never policy. Source inspection/review used local files instead.

Focused run:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework,quantum-system-rest -am test -Dtest=DedicatedSecurityInputsTest,DedicatedSecurityResourceTest,CSVImportDedicatedSecurityTest,CSVImportHelperServerOnlyColumnsTest,SystemApiRoleCheckTest,AddSystemUserCredentialTest,SystemApiAnnotationTest,CreatedUserRealmAssignmentTest,BaselineIdentitySeedSystemOnlyTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Exact Mongo/HTTP acceptance rerun:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework -am test -Dtest=IdentityStoreLifecycleTest,SystemApiBoundaryHttpTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Final result: **85 tests passed, 0 failures, 0 errors**; offline reactor exited 0.
`git diff --check` passed. Staging the explicit 21-file change set failed with
`Operation not permitted` creating
`framework/.git/worktrees/access-policy-gates/index.lock`. Therefore no Round 11-F
commit exists; changes remain unstaged for the orchestrating session, per the
brief's commit-failure instruction. Remaining verification is the Mongo/HTTP
acceptance rerun above. No running Maven process remains.

## Round 11-A and latest addition — protected direct grants and system groups

Based on `b21178cc` (11-F) and `f592cbd2` (the already-present cherry-picked
lifecycle fixture corrections). Framework changes only; no Auth data changes,
publication, push, merge, deployment or BRIEF edits.

### Input contract

The existing `DedicatedSecurityInputs` is still the one validator for general
REST saves, direct grants, field pairs, bulk aliases and CSV parsing/session commit.
It now rejects both `system` and `admin` in direct membership, application binding,
credential/user creation and invite role lists. The single public 400 code is
`PROTECTED_ROLE_DEDICATED_ENDPOINT`; the message selects `/security/system-role`
or `/security/admin-role`. This replaces the unreleased `SYSTEM_ROLE_DEDICATED_ENDPOINT`.
Groups reject `system` but accept `admin`, including structured and indexed pairs.
This applies to every caller, including the system principal. Repository/bootstrap
writes and the dedicated endpoints remain outside this REST input check.

Affected clients must use the dedicated membership endpoints for direct protected
role grants and omit those roles from ordinary write payloads. No provider method,
model descriptor, or generated SDK is changed. Updated auth.adoc and AGENTS.md.

### Existing system groups: policy protects them

No extra stored-group edit guard was added. With the real built-in tenant-admin
rule and current access pack loaded, `RealmAccessPolicyPrecedenceTest` verifies
that the priority-0 tenant rule permits group operations only through
`dataDomain.tenantId:${pTenantId}`. A T1 admin cannot write a group in the system
tenant, including a group carrying `system`; its own `admin` group is writable.
The Mongo lifecycle test now also checks hidden-system-group lookup and a member
patch returning 404, unchanged membership afterward, and rejection of `system`
on create and role patch. The existing successful admin-group creation/member
addition, authoritative role resolution and removal assertions remain intact.
The Mongo assertions are compiled but still require the external rerun below.

Seed/bootstrap inventory (tracked production sources in Framework and Auth):
no seeded group currently carries `system`.

- Auth `seed-packs/platform-system-admin/datasets/userGroups.jsonl`: `ADMIN`
  carries `admin,user`; `USER` carries `user`; `ANONYMOUS` carries `ANONYMOUS`.
- Framework `BaselineIdentityStartupService.ensureTenantAdminMembership` and
  `TenantProvisioningService.ensureTenantAdminMemberships` create/reconcile
  tenant admin groups with `admin`, not `system`.
- Auth `BaselinePlatformGroups` reads that seed inventory; its access/owner
  migrations do not introduce a system-role group. Existing live data was not read.

### X-Realm lifecycle failure: missing fixture policy

The external `/private/tmp/claude-501/s/757144897756/scratchpad/mongo-r11g.log`
stack at lines 4845–4865 identifies **UserGroupRepo.getListByQuery**, called after
PolicyResource.getList, as the failing operation. The surrounding resource context
was POLICY/LIST, explaining the diagnostic's domain. PolicyResource already opens
its governed system scope. Group CRUD retains the selected request scope.

Framework's bare test bootstrap supplies a system rule whose URI is confined to
the system realm/data domain. Auth additionally seeds `PLATFORM_SYSTEM_ADMIN_FULL`
with principal `system`, wildcard application/realm and wildcard URI axes. That
policy is required for the selected-realm system operation; the fixture omitted it.

Added `access-policy/platform-system-policy.json`, matching the current seed's
policy content, and load it through PolicyRepo under an explicit CREATE scope in
the lifecycle test. A unique test refName permits scoped cleanup; all original
X-Realm, requireApplicationScope, policy/group list/delete and tenant-negative
assertions remain. No runtime authorization change or ignoreRules bypass was added.
The non-Mongo precedence test reproduces denial with the bounded built-in alone,
then ALLOW with the global system policy, while an admin remains tenant-filtered.
This is fixture/rule evidence, not a claim of live Auth acceptance.

### Verification

Tests first: the updated validator suite failed with 4 failures/7 tests against
11-F (old code and unrestricted direct admin), recorded in `/tmp/r11a-red.log`.
Final focused offline reactor: **94 tests, 0 failures, 0 errors, 0 skipped**, exit 0,
`/tmp/r11a-focused.log`. It compiled all changed Mongo/HTTP test sources as well.

| Suite | Tests |
| --- | ---: |
| DedicatedSecurityInputsTest | 7 |
| DedicatedSecurityResourceTest | 6 |
| CSVImportDedicatedSecurityTest | 5 |
| CSVImportHelperServerOnlyColumnsTest | 4 |
| SystemApiRoleCheckTest | 50 |
| AddSystemUserCredentialTest | 1 |
| SystemApiAnnotationTest | 3 |
| CreatedUserRealmAssignmentTest | 10 |
| BaselineIdentitySeedSystemOnlyTest | 2 |
| RealmAccessPolicyPrecedenceTest | 6 |

Existing input tests now expect the new code. The test that lets an ordinary role
reach a policy denial uses `user` instead of newly protected `admin`; the credential
access test likewise uses `user` so it still isolates the credential-access error.
Added direct-admin model/resource/pair/bulk/CSV cases and retained system-group
coverage. SystemApiBoundaryHttpTest adds a tenant-admin group/direct-grant denial
and updates the system-caller code assertions.

Focused command:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework,quantum-system-rest -am test -Dtest=DedicatedSecurityInputsTest,DedicatedSecurityResourceTest,CSVImportDedicatedSecurityTest,CSVImportHelperServerOnlyColumnsTest,SystemApiRoleCheckTest,AddSystemUserCredentialTest,SystemApiAnnotationTest,CreatedUserRealmAssignmentTest,BaselineIdentitySeedSystemOnlyTest,RealmAccessPolicyPrecedenceTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Mongo/HTTP run attempted, then stopped (exit 130) after the Mongo driver reported
`java.net.SocketException: Operation not permitted`; `/tmp/r11a-mongo.log`.
No Mongo/HTTP pass is claimed. Run this outside the sandbox with the existing
replica-set test environment:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework -am test -Dtest=IdentityStoreLifecycleTest,SystemApiBoundaryHttpTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Existing CLI runnable linted the unchanged Auth realm-access pack: exit 0,
0 errors, 21 existing priority warnings (`/tmp/r11a-policy-lint.log`).
`git diff --check` passed. No Maven process was left running.

Commit attempt: `git add` of the explicit 11-file change set was refused while
creating `framework/.git/worktrees/access-policy-gates/index.lock` with
`Operation not permitted`. No Round 11-A commit was created; changes remain
unstaged for the orchestrating session, as directed by the brief. BRIEF.md remains
ignored and untouched. The remaining gate is the external Mongo/HTTP rerun.

## Round 11-T follow-up

See [Round 11-T verification](round-11-t.md) for the anonymous 401 fix, corrected
system/permission test fixtures, test Mongo environment configuration, local
verification and the exact HTTP/Mongo rerun command.

## Round 11-U follow-up

See [Round 11-U verification](round-11-u.md) for multi-role policy selection,
direct-user policy admission, HTTP 400 admission mapping, the 30 passing focused
tests, and the blocked Mongo check with its exact rerun command.

## Round 11-X follow-up

See [Round 11-X verification](round-11-x.md) for query-local Morphia validation,
multi-role cache parity, anonymous login admission, tests and the exact external
Mongo/HTTP rerun. This supersedes Round 11-W.

## Round 11-Y follow-up

See [Round 11-Y verification](round-11-y.md) for the one-policy-per-application
ORDERS example, `MultiRolePolicyLookupTest`, local verification limitations and
exact Mongo/HTTP rerun commands.
