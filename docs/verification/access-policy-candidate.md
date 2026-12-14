# Access policy candidate — Round 3

Implements the owner's **Replace both** decision and Round 3 addendum item 4.
HOLD is respected: no vocabulary fragment, application ownership change, option B
items 1–3, role-data changes, push, merge or deployment. BRIEF.md is untouched.
The prior candidate's Java management-gate removals and delegation boundaries remain.
Mongo acceptance is **not yet verified**; the orchestrator reruns it outside the sandbox.

## Implementation and compatibility

- `system-default-admin` was not a JSON seed: `RuleContext.addSystemRules` constructed
  it and `getDefaultSystemPolicies` exposed it under that name. Its wildcard admin
  grant is removed at the source, including reload. SYSTEM and unrelated built-ins remain.
- Enterprise removes `PLATFORM_SYSTEM_ADMIN_FULL` from platform-system-admin 1.5.7.
  Its startup seed verifies the three replacement policies for every catalog realm
  before deleting matching legacy records in Auth's policy store. See its candidate report.
- The three policies retain normal priorities **10 / 20 / 30**, final, with no
  negative-priority workaround. Their Round 2 ownership/location is unchanged.
- `UserRealmRoleResource.getList` supplies an empty sort list when sort is omitted;
  its collection response no longer dereferences null. The two Mongo resource cases
  cover this path without a sort parameter.
- `RealmAccessPolicyFixture` now loads actual built-ins unchanged. No simulated
  priority repair remains. A policy reload can no longer restore the retired grant.

Affected clients: an admin role alone no longer supplies the implicit wildcard grant.
Applications relying on it outside the covered domains need authored policies before
upgrading. Own-selected-tenant management uses the candidate policy's filters; realm-wide
legacy duties require operator-reviewed superuser membership. No role is upgraded here.
Provider interfaces, tokens, schemas, authentication and admission remain unchanged.

## All 15 reported Mongo failures: change and expectation

| Reported case(s) | Fix / preserved acceptance |
| --- | --- |
| MembershipAdmin: `superuserSeesAllTenantsAndCannotSelectAnotherRealmInTheServiceCall` | Count the two invites belonging to this run by fixture email, and clean invitations by email as well as inviter. A SYSTEM-created invitation can carry the system creator and previously survived cleanup. Still require both tenants' exact invite refs and deny cross-realm service calls. |
| PooledRealm: `partitionResolvedInAnotherRealmIsRefused` | Expect the earlier selected-realm policy 403 instead of the old Java scope classifier's typed exception. Cross-realm creation remains denied. |
| Service: `staleCopyCannotOverwriteAnAcceptedInvite`, `staleCopyCannotOverwriteARevokedInvite`, `staleCopyCannotRestoreARotatedToken` | Full-save helper now selects the invite's realm and ACCESS_INVITE/UPDATE scope, rather than userprofile. Keep every optimistic-version, stored-state and current-copy control assertion. |
| MembershipAdmin: `membershipListAndAssignedUsersApplyTheSameRealmAndTenantFilters`, `systemAccountWithoutSystemRoleUsesTheSharedException` | Production null-sort fix; test expectations unchanged. |
| RequireApplication: `aNewAccountAcceptsAnInviteAnonymously`, `anExistingSignedInAccountAcceptsAnInvite` | Load candidate policies and use the target-realm principal for invite creation. Acceptance expectations unchanged; anonymous acceptance still requires no management role. |
| ApplicationAuthority: `anInstallIdKeepsItsTenantAndNeedsAuthorityOverTheStoredTenant`, `aTenantAdministratorGrantsTenantAdminRolesInItsOwnTenantOnly` | Removing the built-in priority-zero rule prevents reload from defeating the candidate policy. Existing install/grant assertions unchanged. |
| ApplicationAuthority: `permissionInspectionUsesMembershipContainingSelectedTenant` | Same reload fix prevents the catalog row being filtered by the legacy dataDomain tenant rule. All assertions unchanged. |
| ApplicationAuthority: `anAdministratorSeesOnlyTheTenantsItAdministers` | Foreign-tenant binding lists now expect empty governed results rather than the removed Java ROLE_NOT_GRANTABLE gate. Stored binding contents and visible tenant slicing remain checked. |
| ApplicationAuthority: `anAdministratorOfEveryTenantReadsAPersonsWholeBindingOthersAreRefused` | Replace old all-authorized-tenants management authority with selected-tenant semantics: explicitly deny B's whole binding while selected in A; select B for the successful read. Role-delegation restrictions remain. |
| ApplicationAuthority: `permissionEndpointScopesInspectionToThePolicyVisibleMembership` | Supply Quarkus TestSecurity identity for the real @Authenticated interceptor; the explicit framework principal still supplies each matrix role/tenant. Do not disable endpoint authentication. |

Only the three old-gate expectations described above changed (cross-realm exception,
foreign-tenant list result, and whole-binding selected-tenant semantics). Other fixes
repair source or fixtures. No production bypass or new management role classifier was added.

## Verification

- Framework focused non-Mongo tests: **19 passed, 0 failures/errors/skips**.
  NoImplicitAdmin 1; ReloadKeepsContributedRules 2; SystemPrincipalAuthority 1;
  AccessMemberPolicy 1; AccessMemberAccountType 2; ExternalInviteKind 4;
  UserRealmRoleAssignedUsers 3; UserRealmRoleGrantDirectoryOwner 4;
  PermissionResourceAuthorization 1.
- Reactor install below: **BUILD SUCCESS**, including compilation of all affected
  source and Mongo test classes. Installs candidate artifacts only in local Maven.
- Enterprise against those installed artifacts: **104 passed**; see its report.
- CLI policy lint: exit 0, **0 findings**; unit PolicySetValidator also asserts no findings.
- Claim-reader guard: **46 allowlisted, none new**. `git diff --check` passed.
- Mongo suites were compiled, **not executed in this sandbox**. No live Auth inventory,
  lifecycle battery, image build or production/development deployment was performed.

Commands from this worktree (the first quiet install attempt exited 1 without diagnostics;
its verbose repeat completed successfully):

```sh
mvn -o -pl quantum-framework,quantum-system-management -am install -DskipTests
mvn -q -o -pl quantum-system-rest -am test -Dtest=RuleContextNoImplicitAdminTest,RuleContextReloadKeepsContributedRulesTest,SystemPrincipalAuthorityTest,AccessMemberPolicyTest,AccessMemberAccountTypeTest,ExternalInviteKindTest,UserRealmRoleAssignedUsersTest,UserRealmRoleGrantDirectoryOwnerTest,PermissionResourceAuthorizationTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:/Users/mingardia/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
java -jar quantum-cli/target/quarkus-app/quarkus-run.jar policy lint /Users/mingardia/dev/mrisys/end2endlogic/quantum/quantum-enterprise/.worktrees/service-token-policy-gate/quantum-auth-service/src/main/resources/identity/realm-access-policies
```

Exact external Mongo rerun, matching the supplied Round 2 selection (expected **123 tests**):

```sh
mvn -q -o -pl quantum-framework,quantum-system-management -am test -Dtest='AccessInvite*Test,ApplicationAccessAuthorityTest,AccessMemberPolicyTest' -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:/Users/mingardia/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Require zero failures/errors/skips. The cases call real services/resources and Mongo;
they do not establish the full HTTP/provider lifecycle. The lifecycle battery must pass
against the new image before Michael applies it to development. No production rollout.
Local logs: `/tmp/access-r3-framework-tests.log`, `/tmp/access-r3-framework-install-verbose.log`,
`/tmp/access-r3-lint.log`. These temporary logs are not committed acceptance artifacts.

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

## Commit outcome

Git staging was attempted with explicit paths excluding BRIEF.md and refused:
`fatal: Unable to create .../framework/.git/worktrees/access-policy-gates/index.lock: Operation not permitted`.
No new commit SHA exists. Changes remain **unstaged** for the orchestrating session
to review and commit. No push was attempted. BRIEF.md was neither edited nor staged.
