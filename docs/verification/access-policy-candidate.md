# Access policy candidate — Round 2

Round 2 source and test preparation are complete locally. **Activation remains blocked** by the
legacy priority-zero rule and by the unexecuted Mongo-backed acceptance suites. This is not a
production acceptance or deployment recommendation. No Auth data was read or changed. Nothing
was pushed, merged or deployed. Round 1 base: `8afb1e92`.

## Changes

- Kept the Round 1 removal of Java management classifiers and resource `RolesAllowed` gates.
- One exception definition: `service.access.SystemPrincipalAuthority.isSystem(PrincipalContext)`
  recognizes the configured framework system principal or a credential with `AccountType.SYSTEM`.
  Credential metadata is read through a governed system-directory scope, not request claims or
  `ignoreRules`. Lookup failures propagate. Access/invite/binding/permission paths delegate to it;
  Enterprise service-token issuance and the grant interceptor's caller classification reuse it.
- `/access/members` uses governed catalog membership rows. `authorizedTenantIds` defines tenant
  membership; `dataDomain.tenantId` may be `system.com`. An omitted tenant leaves narrowing to
  policy; a supplied tenant additionally narrows the query. Another tenant's rows are absent.
- `/security/user-realm-roles` list is pinned to the catalog store and checked in the caller's
  selected realm. `assigned-users` no longer uses ignore-rules reads. Focused grant reads and
  writes retain directory ownership but now enforce the returned/proposed membership row.
- Binding listing uses `USER_APP_ROLE/LIST`, a governed query, and LIST row authority for each
  returned tenant slice; it no longer borrows UPDATE authority or reads bindings ungoverned.
- Permission inspection checks both the requested tenant and the target membership against the
  inspection policy. SYSTEM uses the shared exception. Existing self-inspection and explicit
  unscoped platform-policy inspection remain supported.
- Removed `tools/realm-access` completely. The API-based report is owned by the orchestrating
  session in `hx auth access-report`; no replacement direct-Mongo utility was added.

## Policy precedence: concrete activation blocker

Read `permissions.adoc`'s policy-authoring section and `PolicySetValidator` (lines 44–46): zero
and negative priorities warn; documented bands are 1–99, 100–499, 500–999, 1000+.
The three candidate policies now use **10 / 20 / 30** (superuser / admin / user), all final.
They have zero lint findings. Their ordering also works when the caller holds multiple roles.

Two relevant legacy policies:

| Policy | Rule | Effect / priority / final | Consequence |
| --- | --- | --- | --- |
| `system-default-admin` (`SYSTEM_DEFAULT`, constructed in `RuleContext.addSystemRules`) | `tenant admin can administer the tenant records`, `admin:*:*:*` | ALLOW / 0 / true; `dataDomain.tenantId:${pTenantId}` | Answers first, even for `superuser,admin,user`. Hides valid catalog memberships and allows admin delegating-token issuance. No lint-clean positive priority can precede it. |
| `PLATFORM_SYSTEM_ADMIN_FULL` | `admin-platform-allow`, `admin:*:*:*`, every realm/application | ALLOW / 100 / true; no row filter | The new 10–30 rules precede it for covered domains; without the new rules it permits unscoped administration. |

**Neither legacy policy was changed.** Proposed follow-up: narrow the priority-zero catch-all so
it does not match the covered management domains (`SECURITY/USER_REALM_ROLE`, `ACCESS_INVITE`,
`USER_APP_ROLE`, `APPLICATION_INSTALL`, the two credential issuance actions, and
`system/permission`). Preserve its behavior on other capabilities. Review the platform catch-all
at the same time, but priority 100 itself does not defeat 10–30. Do not globally reorder these
legacy grants without an affected-client assessment.

Enterprise `RealmAccessPolicySeedTest.legacyFinalAdminRuleIsAnActivationBlocker` loads the actual
platform policy plus the exact built-in priority-zero rule into real RuleContext. It asserts
that 20 beats 100, then that 0 defeats the intended admin denial and membership filter.
Framework `RealmAccessPolicyFixture` is explicitly **isolated**: it copies the legacy admin rules
to priority 1000 in memory, loads the three policy fixtures, and restores the original rules
and invalidates caches afterward. This is test-only simulation, not a policy-store update and
not evidence that the production combination is safe. The JSON fixture contains no tier dependency.

## Verification and exact operator commands

Latest local results:

| Check | Result |
| --- | --- |
| Framework focused unit suites below | 16 tests; 0 failures/errors/skips |
| `mvn -q -o -pl quantum-framework -am test-compile` | success; Mongo suites compile |
| `mvn -q -o -pl quantum-framework -am install -DskipTests` | success; artifacts installed locally for Enterprise |
| Enterprise focused suites | 93 tests; see its candidate doc |
| Policy lint on the candidate pack | exit 0; 0 policy errors and 0 policy warnings (unrelated Hibernate startup deprecation warnings still print) |
| Token claim reader guard | 46 allowlisted readers; none new |

Framework focused test counts: `SystemPrincipalAuthorityTest` 1, `AccessMemberPolicyTest` 1,
`AccessMemberAccountTypeTest` 2, `ExternalInviteKindTest` 4, `UserRealmRoleAssignedUsersTest` 3,
`UserRealmRoleGrantDirectoryOwnerTest` 4, `PermissionResourceAuthorizationTest` 1.

Run from this Framework worktree:

```sh
mvn -q -o -pl quantum-framework -am test-compile
mvn -q -o -pl quantum-system-rest -am test -Dtest=SystemPrincipalAuthorityTest,AccessMemberPolicyTest,AccessMemberAccountTypeTest,ExternalInviteKindTest,UserRealmRoleAssignedUsersTest,UserRealmRoleGrantDirectoryOwnerTest,PermissionResourceAuthorizationTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:/Users/mingardia/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
mvn -q -o -pl quantum-framework -am test -Dtest=AccessInviteServiceTest,AccessInvitePooledRealmTest,AccessInviteDedicatedRealmTest,AccessInviteMembershipAdminTest,ApplicationAccessAuthorityTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:/Users/mingardia/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

The final command needs the configured replica-set Mongo **outside this sandbox**. No Mongo suite
was executed in Round 2, per the brief; do not interpret compile success as passing acceptance.
Expected declared tests: Service 60, Pooled 23, Dedicated 2, Membership 9, ApplicationAuthority 26
(**120 total**; require executed counts with zero skips). Send actual failures back for the next
round. The membership suite includes direct calls to AccessMemberResource and UserRealmRoleResource
list/assigned-users; ApplicationAuthority includes the permission resource and binding service.
These are resource/service acceptance cases, not proof of HTTP filter/interceptor routing.

The new matrix checks tenant/cross-realm visibility, catalog placement, user management 403,
SYSTEM account and framework-principal behavior, anonymous token acceptance, bindings, permission
inspection, and service issuance. Existing dedicated/pooled acceptance and delivery/concurrency
checks remain in their suites. Authentication, tenant admission and provider interfaces are
unchanged; a direct service fixture supplies an already admitted principal. No new OAuth/OIDC,
provider binary-compatibility or browser-flow claim is made.

## Tests changed and why

- All five Mongo suites load/restore isolated candidate policies. Dedicated's two test bodies are
  unchanged; only setup/teardown changed. This removes the known legacy-priority collision from
  the endpoint matrix while preserving a separate regression for the collision.
- `AccessInviteMembershipAdminTest`: replaced tests for the removed configurable membership-admin,
  flat-role provenance, regex, active-assignment and single-tenant management classifiers with
  nine tests of policy decisions. The fixture reads actual active assignment roles, uses catalog
  placement, and no longer gives every caller `admin`. The former status/provenance cases belong
  to principal admission; no admission bypass was implemented. Added list/assigned-users resource,
  SYSTEM-account and anonymous-acceptance cases.
- `AccessInviteServiceTest`: `revokeByNonInviterIsRefused`, `adminOfAnotherRealmIsNotAdminHere`,
  `resendByNonInviterIsRefused`, and renamed `listUsesPolicyAndNeverReturnsTokens` now expect policy
  denial rather than the removed ownership/classifier exception. An out-of-realm administrator
  fixture has only the roles resolved in the selected realm. Management calls in
  `resendByInviterRotatesTheToken`, `failedResendDeliveryLeavesThePreviousTokenWorking`,
  `resendActivatesTheNewTokenOnlyAfterDelivery`,
  `acceptanceDuringResendDeliveryWinsAndTheNewTokenIsNeverActivated`,
  `secondResendIsRefusedWhileTheFirstIsDelivering`, `anAbandonedStagingLeaseIsTakenOver`,
  `expiredTokenPresentedDuringResendDeliveryDoesNotStrandTheResend`,
  `aNotifierThatSavesTheInviteCannotActivateTheNewToken`,
  `everyTransitionIncrementsTheVersionAndStampsTheAudit`,
  `staleCopyCannotOverwriteARevokedInvite`, `staleCopyCannotRestoreARotatedToken`, and
  `inviterCannotGrantARoleItDoesNotHold` use an admitted admin management context; their delivery,
  version, rollback and delegation assertions are unchanged. Create helpers now select the
  actual target realm. Delegation fixtures deliberately retain their stored grant-role sets.
- `AccessInvitePooledRealmTest`: `tenantAdministratorManagesOnlyItsTenantsInvites` expects not-found
  for filtered rows. Renamed `createUsesResolvedTenantPolicyAndAcceptanceStillChecksDelegation`
  separates the removed create-time membership classifier from retained acceptance delegation.
- `ApplicationAccessAuthorityTest`: fixture roles now reflect active assignments. Renamed
  `permissionInspectionUsesMembershipContainingSelectedTenant` accepts shared memberships visible
  in T and ordinary admins, replacing the former all-tenants/membership-admin classifier.
  `aTenantAdministratorGrantsTenantAdminRolesInItsOwnTenantOnly` no longer treats a separate
  membership-admin role as weaker than admin. Added binding and permission endpoint role matrices.
- `AccessMemberAccountTypeTest`: mock the new shared classifier and governed membership query.
  `AccessMemberPolicyTest`, `ExternalInviteKindTest`, `PermissionResourceAuthorizationTest` and
  `UserRealmRoleGrantDirectoryOwnerTest`: wire/stub the shared authorization seam; retain original
  denial-before-read, external-invite and remote-owner assertions.
- New `SystemPrincipalAuthorityTest` distinguishes SYSTEM metadata/framework identity from a role
  string and SERVICE account type. Existing assigned-users admission-helper tests are unchanged.

## Retained checks: delegation, not management gates

Paths below are under `quantum-system-management/src/main/java/com/e2eq/framework/service/access/`.

| Location | Classification and reason retained |
| --- | --- |
| `AccessInviteService.java:727` | Acceptance grant-policy input: inviter admin entitlement controls whether the grant can reach the invitee's other tenants. It does not authorize list/create/revoke/resend. |
| `AccessInviteService.java:1318`, `:1321` | `requireRolesHeld`: inviter may delegate only held roles; reserved system/external roles cannot be handed out by an ordinary inviter. |
| `AccessInviteService.java:1381` | `requireApplicationsHeld`: application/wildcard delegation entitlement, including the existing admin exception. |
| `AccessInviteService.java:1408`, `:1423`, `:1436` | Revalidate inviter realm, requested roles, and existing invitee's carried flat roles at acceptance. A token must not create privileges the inviter cannot delegate. |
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
   SYSTEM exceptions and identities without a membership. Priority-zero conflict must appear as a
   blocker, not as a successful before/after migration. Do not write any proposed repair.

Preserved fixture expectation (the deleted utility's input/output):

| Identity / realm | Input | Expected report proposal |
| --- | --- | --- |
| `admin-a` / `realm-a` | roles `[admin]`, empty authorizedTenantIds, SINGLE_TENANT realm with sole tenant `tenant-a` | realm-wide management narrows and delegating issuance is denied; propose `[superuser]` for retained realm-wide duties; flag empty tenants and propose `[tenant-a]`; write nothing |

Additional required report cases: own-tenant-only admin → no automatic promotion; ordinary user
with empty tenants → tenant repair/review but no superuser; pooled empty tenants → review, no
inferred tenant; SYSTEM → unchanged exception; custom-policy authority → evaluate its actual
filters. Dev's erik@helixor.ai, helixor-service and mingardia are brief-supplied candidates for
review, not live-verified promotions. The new API command is not implemented in these worktrees.

## Commit outcome

This session's staging was refused: `fatal: Unable to create
framework/.git/worktrees/access-policy-gates/index.lock: Operation not permitted`.
The orchestrating Claude session subsequently created checkpoint **b5003311** while this run
was still active. This report's checkpoint update remains unstaged for Claude; this session
created no commit. BRIEF.md was excluded from the staging paths. No push attempted.
