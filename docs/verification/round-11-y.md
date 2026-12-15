# Round 11-Y: application policy guidance and Mongo/HTTP regression

Framework-only follow-up to 22a73be7. No production source or provider contracts
changed. BRIEF.md and Auth data are untouched; no push, merge or deployment.

## Changes

- `permissions.adoc`: author one policy per application with one broad rule per
  role; each rule names the role in its security header identity. ORDERS now has
  one policy containing operations and viewer rules. The read-only viewer keeps
  its explicit VIEW/LIST restriction. Updated the persistence/enforcement section
  formerly at line 2329 as well as the static-role table and rules of thumb.
- `auth.adoc`: agrees with that authoring model. A concrete `principalId` is an
  optional single-identity shortcut; the persisted model still requires the field,
  so multi-role examples use `"*"`. This is documentation, not a schema change.
- Added `MultiRolePolicyLookupTest` in quantum-framework: three actual callers
  (`user`, `admin`, `superuser`), one stored wildcard-principal application policy,
  with user DENY and admin/superuser ALLOW. Each caller runs with realmCache off
  and on, executes real `getPoliciesForIdentities`, compares
  `getEffectiveRulesForIdentities` with `getEffectiveRules`, checks RuleContext's
  decision, and calls `POST /system/permissions/check`. Assertions identify the
  matched fixture rule, so an unrelated default ALLOW cannot satisfy the test.
  The HTTP call also exercises a warmed cache after the direct engine check.
  Cache configuration is restored and fixture records are deleted after each test.
- Retained `PolicyRepoMultiRoleMongoIT` for its separate nested-query, literal and
  case-insensitive identity regression coverage. No existing test was weakened.

## Verification

- Offline reactor compiled the new test and ran `PolicyRepoMultiRoleTest`:
  **2 tests, 0 failures, 0 errors, 0 skipped**.
- Mongo/HTTP startup then failed with `java.net.SocketException: Operation not
  permitted`. Stopped the run (exit 130); `/tmp/r11y-test.log`. The three new
  Mongo/HTTP tests are **not runtime verified** in this sandbox.
- Separate offline `-pl quantum-framework -am test-compile` completed with exit 0;
  `/tmp/r11y-compile.log`.
- Combined ORDERS example parsed as JSON and its two header identities checked.
- `git diff --check` passed.

## Exact external rerun

Use the existing disposable replica-set test environment with
`MONGODB_CONNECTION_STRING` supplied by the operator, not live Auth data.

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework -am test -Dtest=MultiRolePolicyLookupTest,PolicyRepoMultiRoleMongoIT,PolicyRepoMultiRoleTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

The unchanged Round 11-X seed/login/lifecycle acceptance rerun remains:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework -am test -Dtest=SecurityAPITests,AuthenticatedPolicyHttpTest,AuthorizationLifecycleHttpTest,RemotePrincipalSourceHttpTest,SystemApiBoundaryHttpTest,SeedLoaderIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Helixor Code workspace status was refused by the session approval policy. Local
source review was used; no MCP planning tools were called.

## Commit blocker

Explicit-file `git add` was refused while creating
`framework/.git/worktrees/access-policy-gates/index.lock` (`Operation not
permitted`). No commit was created. The five changed/new files remain unstaged
for the orchestrating session, as directed by BRIEF.md.
