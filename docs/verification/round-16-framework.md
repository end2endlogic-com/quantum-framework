# Round 16 Framework candidate

Base: `da8eb856`, branch `codex/auth-suite-green-fw`, targeting `1.4.3-SNAPSHOT`.
No commit, push, install, publication, deployment, Helixor MCP call, Enterprise edit,
or Mongo/Quarkus test execution. Enterprise acceptance is still pending.

## Changes and expected Enterprise results

| Change | Expected acceptance effect |
| --- | --- |
| `IdentityRoleResolver` classifies groups using canonical DataDomain org/tenant, with platform authority requiring the configured system org AND tenant. Legacy owner metadata cannot widen authority. Session tenant switching uses the same classification. | Should resolve `DelegatingIssuerRealmWideAuthorityTest.anOwnerlessAdminGroupWrittenByATenantAdminIsNotRealmWide`, `aGroupSavedWithoutXRealmLandsInTheSystemRealmOwnedByTheTenantAndIsNotRealmWide`, `aTenantAdminCannotGrantAnotherTenantsMemberThroughAGroup`, and `aTenantAdminMayNameAMemberInvitedIntoItsTenantAndItsOwnButNotAForeignOne`. Own-tenant, selected/invited-tenant and platform controls remain covered. |
| `ApplicationAccessService.requireGroupBindable` reuses that classification: tenant groups bind exactly their canonical tenant, only platform callers bind system-partition groups, invalid scope refuses. | Prevents application bindings from reintroducing the same owner-field authority gap. |
| `ApplicationAccessService.putBinding` overwrites payload ownership with the resolved caller DataDomain for creation or the persisted DataDomain for replacement. Checks the current and proposed rows under caller policy before the existing raised persistence scope. | Should resolve `ApplicationAccessApiTest.bindingsArePutListedAndDeletedThroughTheirChecks`. `listBindings` and its governed filters are unchanged. Existing wrongly partitioned rows are not automatically migrated. |
| `SecurityResource` realm override enable/disable requires `system`. Adjacent application override and impersonation enable/disable also require `system`: all six mutate arbitrary subjects' cross-application/cross-realm authority. | Should resolve `DelegatingIssuerRealmWideAuthorityTest.aSystemOperatorStaysAnOperatorWithAnXRealmHeaderAndANonOperatorDoesNot`. System callers remain eligible; tenant admin alone no longer qualifies. Real HTTP positive/negative checks remain pending. |

Public provider methods, response constructors, endpoint paths and payloads are
unchanged. Intentional denial changes affect tenant admins using the six setters,
groups lacking valid canonical scope, and group bindings relying on legacy owner
metadata. Use a system operator for those authority setters. Historical groups
need correct DataDomain placement; blank owner metadata is not a migration path.
Platform-created and multi-tenant bindings retain the creator's resolved partition;
a replacement cannot rehome a stored binding.

## Additional failures investigated

Evidence below is from `/private/tmp/claude-501/s/757144897756/scratchpad/r16-run1.log`
and the current source, not a new Enterprise run.

- **`adminRoleUsesDedicatedEndpoint`, line 746:** the admin iteration succeeds;
  the superuser iteration fails. Log lines 3799–3800 show `[user, superuser]` denied
  for `security/user_realm_role/update`, with `winningRule=null`. Enterprise's
  `AdminRoleResource` permits superuser at the coarse annotation, but that does
  not supply a policy ALLOW. Under the brief's policy-decides rule, the fixture
  needs a deliberate superuser grant if it expects 200. This is not explained by
  fixes 1–3; do not broaden the built-in policy just to satisfy that assertion.
- **`authzFilterReflectsXRealmOverrideInPrincipalAndResourceContext`, line 1129:**
  the X-Realm filter requests precede the failing membership tenant-update PUT.
  That PUT omits X-Realm/X-Tenant-Id. Log lines 3455–3456 explicitly deny updating
  the newly provisioned tenant's membership under the caller's current tenant
  filter (`tenant admin can administer the tenant records`). The fixture must
  use the intended system-management or correctly selected policy context for
  that mutation. This failure is not the realm-selection assertion and is not
  fixed by 1–3.
- **`revokedAdminAuthorityStopsIssuanceWithTheSameSignInToken`, line 178:** log
  lines 6778–6791 show `[admin, user]` both before and after the dedicated revoke;
  no user group is found for this subject. `PrincipalContextResolver.buildBaseContext`
  passes the signed roles identity in legacy `SIGNED_TOKEN_CLAIMS` mode, and
  `IdentityRoleResolver.resolveEffectiveRoles` retains token roles when authority
  realm equals target realm. Naming the same HOME_REALM in X-Realm does not
  change that. Enterprise `ServiceTokenResource.requireIssuancePolicy` does
  evaluate policy and row scope, but receives the stale admin role. The filter's
  `bypassDataScoping` log is not evidence that the service omits its own policy
  check. This is a separate Framework legacy-token authority gap relative to the
  identity-only acceptance contract, not a group/binding/override defect. Fixing
  that mode or moving the acceptance path to identity-only resolution requires
  a separately scoped change and same-token revocation verification.
- **Other failures remain:** `legacyGroupOwnerEditsKeepDataDomainAndMembershipEditsUsePolicy`
  reaches a membership field update refused with `MEMBERSHIP_TENANT_FULL_UPDATE_REQUIRED`
  (log 2431 onward), mapped to 500. The fixture must read/save the full membership;
  error mapping is a separate issue. The cross-tenant assignment probe returns
  governed `404 ENTITY_NOT_IN_SCOPE` rather than expected 403. The platform-API
  inventory has an additional expected-200/actual-405 request. None is claimed fixed.

## Tests and verification

Added 11 tests:

- Three in `IdentityRoleResolverPlatformGroupTest`: legacy owner edits cannot widen
  tenant scope; missing/invalid canonical scope grants nothing; both system org
  and tenant are necessary. Updated existing fixtures to carry canonical scope;
  the existing selected-tenant test covers adding the selected tenant's group and
  dropping home-only group roles while retaining platform roles.
- Seven in new `ApplicationAccessBindingScopeTest`: creation ignores spoofed
  ownership; replacement retains stored ownership; caller policy denial prevents
  writes; a foreign stored partition cannot be reowned; platform multi-tenant
  creation retains caller placement; group binding scope ignores legacy owner;
  only platform binds system groups and invalid scope never binds.
- One in `SecurityResourceImpersonationPathTest`: all six arbitrary-subject
  authority setters have exactly `@RolesAllowed("system")`.

JDK 21, offline 16-module `test-compile`: **passed**.
Pure unit selection: **30 tests, zero failures/errors/skips** (19 resolver,
7 binding, 4 REST annotation/path tests). `git diff --check`: **passed**.

The supplied offline repository initially lacked build extensions. Missing
third-party artifacts were copied from the existing local Maven cache, without
replacing existing entries or copying `com/end2endlogic` snapshots. No download or
artifact installation occurred. Mockito's initial self-attach stalled in the
sandbox; that run was stopped and the successful run used the explicit agent.

```sh
mvn -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-release \
  -pl quantum-system-rest -am test-compile

mvn -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-release \
  -pl quantum-system-rest -am \
  -Dtest=IdentityRoleResolverPlatformGroupTest,IdentityRoleResolverApplicationScopeTest,IdentityRoleResolverRolesRealmTest,IdentityRoleResolverDirectoryModeTest,ApplicationAccessBindingScopeTest,SecurityResourceImpersonationPathTest \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -DargLine=-javaagent:/private/tmp/claude-501/s/757144897756/scratchpad/m2-release/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar test
```

Logs: scratchpad `r16fw-compile.log`, `r16fw-unit.log`.
Mocks and annotation inspection do not establish persisted Mongo partition,
actual HTTP role enforcement, or full Enterprise acceptance. The orchestrator
must run the four named Enterprise fixtures (plus the trusted-claims subclass)
and the complete auth suite. Provider/OAuth and request-lifecycle implementations
were not changed; their HTTP/binary gates were not run in this bounded pure-unit pass.

## Files changed

- `quantum-morphia-repos/src/main/java/com/e2eq/framework/model/persistent/morphia/IdentityRoleResolver.java`
- `quantum-system-management/src/main/java/com/e2eq/framework/service/access/ApplicationAccessService.java`
- `quantum-system-rest/src/main/java/com/e2eq/framework/rest/resources/security/SecurityResource.java`
- `quantum-morphia-repos/src/test/java/com/e2eq/framework/model/persistent/morphia/IdentityRoleResolverPlatformGroupTest.java`
- `quantum-system-management/src/test/java/com/e2eq/framework/service/access/ApplicationAccessBindingScopeTest.java` (new)
- `quantum-system-rest/src/test/java/com/e2eq/framework/rest/resources/security/SecurityResourceImpersonationPathTest.java`
- `quantum-docs/src/docs/asciidoc/user-guide/auth.adoc`
- `quantum-docs/src/docs/asciidoc/user-guide/tenant-models.adoc`
- `AGENTS.md`
- `docs/verification/round-16-framework.md` (this report)
