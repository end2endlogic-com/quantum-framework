# Round 11-T: full-suite regressions

Scope: framework worktree at `39fc4648`; BRIEF.md and Enterprise are unchanged.
No push, install, deployment, or Auth data change.

## Causes and fixes

1. **Anonymous CRUD answered 403.** Removing BaseResource's role annotation
   exposed anonymous callers to SecurityFilter's policy DENY. SecurityFilter now
   rejects an unauthenticated non-`@PermitAll` request with UnauthorizedException
   (401) before principal resolution or policy evaluation. BaseResource remains
   policy-only: adding `@Authenticated` would also select this runtime's ALLOW
   no-match default, which is unnecessary for fixing the status. Signed-in
   callers keep their existing DENY default and policy 403s. Public login,
   registration and the existing hello exemption remain available. The auth guide
   documents the behavior. Consumers of protected routes without credentials now
   get 401 instead of 403; authenticated authorization contracts are unchanged.
2. **SystemApiBoundaryHttpTest used a tenant credential as its system fixture.**
   The supplied log shows `roles=[system,user]`, `realm=test-quantum-com`, and
   `scope=DEFAULT`, with no winning rule. The test seeded platform-operator with
   the test tenant's DomainContext/DataDomain. Built-in system rules use the
   system realm/domain (`SecurityUtils.getSystemSecurityBody`). The fixture now
   uses the startup-provisioned `system@system.com` identity, asserts its system
   realm/tenant, and names `quantum-system` on requests. It no longer creates or
   deletes a counterfeit platform credential. The original expected statuses,
   tenant-admin/superuser denials, and credential set/clear assertions remain.
   This is HTTP routing under `@TestSecurity`, not proof of a real bearer login;
   `SystemCredentialStartupLifecycleTest` remains the separate login coverage.
3. **ApplicationRoleUseTest had an incomplete manual test double.**
   `PermissionResource.platformPolicyAllowsInspection` calls
   `callerIsSystemPrincipal()` before platform roles. Git blame identifies
   `b5003311` (round-2 checkpoint), not a new round-11 change, as introducing that
   call. The non-CDI NoPlatformRoles double inherited an implementation requiring
   injected SystemPrincipalAuthority. It now explicitly answers false, matching
   PermissionResourceAuthorizationTest's existing fixture. The expected typed
   PERMISSION_INSPECTION_FORBIDDEN error and refusal-before-lookup check remain.
4. **Test Mongo URLs ignored the environment.** MigrationApplicabilityTest now
   resolves explicit `quantum.test.mongo-uri`, then nonblank
   `MONGODB_CONNECTION_STRING`, then its existing local replica-set default.
   Security runtime's test application.properties now uses the same environment
   substitution as other modules. Only test files changed for these URLs; no
   production Mongo configuration changed.

## Verification

- Before the fix, ApplicationRoleUseTest reproduced the reported NPE: 7 tests,
  1 failure (`/private/tmp/r11t-before.log`).
- Reactor `test-compile` through quantum-framework passed using the requested
  offline scratch repository (`/private/tmp/r11t-compile.log`).
- All 46 non-Quarkus runtime unit classes: **413 passed**. Includes the three new
  SecurityFilterAnonymousTest checks: anonymous refusal before resolution/policy,
  public PermitAll access, and authenticated DENY returning 403 with DENY default.
- DedicatedSecurityInputsTest: **7 passed**.
- ApplicationRoleUseTest, PermissionResourceAuthorizationTest and
  SystemApiAnnotationTest: **12 passed**. Final reactor log:
  `/private/tmp/r11t-tests-final.log`.
- Mockito self-attachment is blocked in this sandbox; the successful unit run
  used `-DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar`.
- HTTP/Mongo execution is **not verified here**. AuthenticatedPolicyHttpTest
  could not boot: socket bind failed with `Operation not permitted`; Mongo
  connection attempts are also blocked (`/private/tmp/r11t-auth-before.log`).
  Added HTTP checks retain real routing: anonymous unannotated route -> 401,
  anonymous PermitAll -> 200; SecurityAPITests additionally exercises anonymous
  login validation -> 400 and missing registration lookup -> 404.
- Existing CLI policy lint: exit 0, **0 errors**, 19 existing PRIORITY_BAND
  warnings (`/private/tmp/r11t-policy-lint.log`). No policies were changed.

## Exact rerun outside the sandbox

Use the isolated Mongo replica set already used for this battery; export
MONGODB_CONNECTION_STRING for that instance (port 27217). From this worktree:

```sh
mvn -q -o \
  -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s \
  -Dmaven.repo.local.tail="$HOME/.m2/repository" \
  -pl quantum-framework -am test \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=SecurityAPITests,SystemApiBoundaryHttpTest,ApplicationRoleUseTest,MigrationApplicabilityTest,RemotePrincipalSourceHttpTest,AuthenticatedPolicyHttpTest,AuthorizationLifecycleHttpTest,SystemCredentialStartupLifecycleTest
```

The original failure list is SecurityAPITests, SystemApiBoundaryHttpTest,
ApplicationRoleUseTest, MigrationApplicabilityTest and RemotePrincipalSourceHttpTest.
The remaining three classes cover anonymous/public HTTP compatibility, request
lifecycle compatibility, and the existing system startup/login behavior.

Policy lint command (existing CLI artifact and unchanged pack):

```sh
java -jar quantum-cli/target/quarkus-app/quarkus-run.jar policy lint \
  /Users/mingardia/dev/mrisys/end2endlogic/quantum/quantum-enterprise/.worktrees/service-token-policy-gate/quantum-auth-service/src/main/resources/identity/realm-access-policies
```

## Commit status

The final reactor test command exited 0 (432 tests passed; framework test sources
compiled). Local staging/commit was attempted but blocked by the filesystem
sandbox: creating `.git/worktrees/access-policy-gates/index.lock` returned
`Operation not permitted`. Changes are left unstaged for the orchestrating session
to commit. No commit SHA was created; BRIEF.md remains untouched.
