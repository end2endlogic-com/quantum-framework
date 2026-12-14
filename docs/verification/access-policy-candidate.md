# Access policy candidate — Round 4 (option B)

Implements BRIEF.md Round 4 across the Framework and Enterprise worktrees. The
Round 3 fixes remain. `f805a8bd` is untouched: no RuleContext implementation change
or further work on its built-in-admin decision. No push, deployment or Auth data
changes. No planning tools were called. Mongo acceptance remains for the orchestrator.

## Changes and compatibility

- `RealmPolicyApplicationResolver` selects `Realm.applicationRef.entityRefName`
  through SystemDirectory. Missing/unowned/wildcard ownership is a named 503;
  the caller's application is never a fallback. No tenancy-list inference is used.
- Access members, invites, membership resources and bindings share the existing
  AccessInviteService policy path. Its bounded principal/resource context names
  the realm's application while retaining identity, realm roles, tenant, custom
  claims and delegation constraints. Governed repository reads use that context;
  closing the scope restores the caller. Install listing and platform permission
  inspection select their operating realm's application too.
- Removed the remaining class-level user/admin/system RolesAllowed gates from
  UserAppRoleResource and ApplicationInstallResource, retaining authentication.
  A superuser with no accompanying user/admin role can now reach policy evaluation.
- Policy declarations already supported Application.uses. One incompatibility
  prevented the requested pack: borrowed-role checks refused platform admin/user,
  while app declarations correctly forbid declaring those roles. The declaration
  validator and PolicyRepo now share BORROWED_REALM_ROLES={admin,user}, accepted
  only as ROLE principals over declared, owner-held vocabulary. Other foreign
  roles, USER principals, missing uses, unknown actions and wildcard-domain
  expansion remain refused. superuser remains an application-declared role.
- The four access models now annotate the same area/domain their existing
  bmFunctionalArea/bmFunctionalDomain methods return. Vocabulary generation accepts
  an explicit includeTypes list for APIs served from dependencies, fails on missing
  types, and derives their actions rather than hand-maintaining copied catalogs.
  Enterprise Auth is the publisher; app packs use Application.uses.

Token/provider wire shapes, grant delegation, SYSTEM exception and token-proved
invite acceptance are unchanged. Existing app registrations need catalog ownership,
Auth vocabulary and uses declarations before activation. This intentionally changes
which application's policies decide these endpoints; it does not migrate roles.

## Verification

**97 tests passed, 0 failures/errors/skips** across 14 non-Mongo suites.

Framework artifacts were installed locally for Enterprise and the Framework reactor
compiled the Mongo tests. The released 1.4.2 provider binary/login-constructor probe
passed with SHA-256 dfb38e46de891b4f6b7119e57f5bd75fc164cfe85ff7d822f566b38a942a9161.
Policy lint against the Enterprise pack exits zero, with no findings. Quarkus emits
unrelated startup validator deprecation warnings; these are not policy findings.
No Mongo suite or live lifecycle battery was run here.

```sh
mvn -q -o -pl quantum-framework,quantum-system-management,quantum-vocabulary-processor -am install -DskipTests
mvn -q -o -pl quantum-system-management,quantum-vocabulary-processor,quantum-system-rest -am test -Dtest=ApplicationDeclarationValidatorTest,PolicyRepoBorrowedVocabularyTest,PolicyRepoApplicationScopeTest,VocabularyProcessorTest,AccessMemberPolicyTest,RealmPolicyApplicationResolverTest,PermissionInspectionPolicyTest,PermissionResourceAuthorizationTest,SystemPrincipalAuthorityTest,AccessMemberAccountTypeTest,ExternalInviteKindTest,UserRealmRoleAssignedUsersTest,UserRealmRoleGrantDirectoryOwnerTest,TokenClaimReaderGuardTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:/Users/mingardia/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
# Orchestrator: Mongo-backed acceptance (not run here)
mvn -q -o -pl quantum-framework,quantum-system-management -am test -Dtest='AccessInvite*Test,ApplicationAccessAuthorityTest,AccessMemberPolicyTest' -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:/Users/mingardia/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Round 4 test changes: AccessMemberPolicyTest verifies application selection and
context restoration; RealmPolicyApplicationResolverTest covers owner/missing owner;
VocabularyProcessorTest covers dependency inclusion/missing types. Admission tests
now accept admin/user ROLE policies but keep foreign-role/USER refusal assertions.
PermissionInspectionPolicyTest names its fixture's platform app. The six AccessInvite
and ApplicationAccess Mongo fixtures name their catalog owner; their authorization
assertions are unchanged. The shared Mongo initializer is unchanged. Round 3's
failure fixes and delegation checks remain in the prior commits.

Local evidence: /tmp/access-r4-framework-verified.log, /tmp/access-r4-install-final.log,
/tmp/access-r4-binary.log and /tmp/access-r4-lint.log. These are run artifacts, not commits.

## Retained checks: delegation, not management gates

Paths below are under `quantum-system-management/src/main/java/com/e2eq/framework/service/access/`.

| Location | Classification and reason retained |
| --- | --- |
| `AccessInviteService.java:744` | Acceptance grant-policy input: inviter admin entitlement controls whether the grant can reach the invitee's other tenants. It does not authorize list/create/revoke/resend. |
| `AccessInviteService.java:1335`, `:1338` | `requireRolesHeld`: inviter may delegate only held roles; reserved system/external roles cannot be handed out by an ordinary inviter. |
| `AccessInviteService.java:1398` | `requireApplicationsHeld`: application/wildcard delegation entitlement, including the existing admin exception. |
| `AccessInviteService.java:1425`, `:1440`, `:1453` | Revalidate inviter realm, requested roles, and existing invitee's carried flat roles at acceptance. A token must not create privileges the inviter cannot delegate. |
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


## Local commit state

The orchestrating session checkpointed the implementation as d7cd6ff8 during this
run. Final staging/commit was refused: index.lock creation returned Operation not permitted.
The report and PolicyRepo comment updates remain unstaged for the orchestrator. The
held f805a8bd RuleContext commit has no diff from this work. BRIEF.md is excluded.
