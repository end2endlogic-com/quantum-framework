# Round 11-U: multi-role policies and admission errors

Base: framework `d246a543` (11-T). Framework-only changes; no Enterprise changes,
Auth data changes, push, merge, install or deployment. BRIEF.md is untouched.

## Changes and affected consumers

- PolicyRepo identity queries select policies by case-insensitive literal principalId,
  wildcard principalId, or case-insensitive literal nested rule identity. Both regex
  branches quote and anchor identities. Empty/blank identity collections do not query.
  Identity-based rule assembly now reuses the same filtering helper as the scoped
  path, keeping only requested identities. Full-load/cache scope checks are unchanged.
  This makes the single REALM_ACCESS multi-role policy effective with caching off;
  its user DENY no longer falls through to a built-in ALLOW. Existing method signatures
  and policy wire shapes are unchanged. No principalId index is defined in this checkout,
  so the conditional nested-identity index addition is not applicable.
- Borrowed-vocabulary declared-role validation applies only to ROLE or legacy-null
  principalType. Direct USER policies retain domain/action/use validation but their
  user IDs need not be declared roles. The previous
  `borrowedRoleCheckDoesNotDependOnThePrincipalType` test asserted the rejected behavior;
  replaced with direct-user acceptance, ROLE/null refusal, and invalid-action refusal.
- PolicyAdmissionRefusedException has a specific JAX-RS provider in quantum-rest-core.
  REST consumers now receive 400, not generic 500, using the existing RestError shape:
  status=400, statusMessage=diagnostic code, reasonMessage=exception explanation.
  Plain IllegalArgumentException and unrelated runtime exception handling are unchanged.
- Updated permissions and configuration documentation. No provider, token, OAuth,
  request lifecycle, delegation or cross-application admission contract changed.

## Verification

Tests first: 14 tests against the original implementation produced one failure
(other identities leaked into the result) and one error (direct USER admission),
`/tmp/r11u-red.log`.

Final focused offline reactor: **30 tests, zero failures/errors/skips**, exit 0,
`/tmp/r11u-final.log`:

| Suite | Count |
| --- | ---: |
| PolicyRepoMultiRoleTest | 2 |
| PolicyRepoBorrowedVocabularyTest | 13 |
| PolicyRepoApplicationScopeTest | 7 |
| PolicyStoreRoutingTest | 2 |
| PolicyBaselineEvaluationTest | 2 |
| PolicyAdmissionRefusedExceptionMapperTest | 1 |
| RunTimeExceptionMapperTest | 3 |

Multi-role tests verify user DENY at priority -1/final over a legacy user ALLOW,
admin ALLOW, repeated requests with caching enabled and disabled, full-load parity,
identity filtering, and application/realm scope exclusion. These tests use an
in-memory repository double; they do not establish real Mongo query behavior.
Mapper tests cover all four vocabulary diagnostic codes and the existing runtime
mapper tests retain unrelated exception behavior; live HTTP routing remains unverified.

Downstream reactor test compilation through quantum-framework and quantum-system-rest
passed, exit 0 (`/tmp/r11u-compile.log`). `git diff --check` passed.

PolicyRepoMultiRoleMongoIT compiled and was attempted. It could not connect:
`java.net.SocketException: Operation not permitted` (`/tmp/r11u-mongo.log`, exit 1).
No Mongo or live Auth battery pass is claimed. The test exercises the real stored
multi-role query, all three selection branches, case folding, literal regex/anchor
behavior, empty identities, and scoped/full-load parity in a disposable test database.
It honors quantum.test.mongo-uri, then MONGODB_CONNECTION_STRING, then local rs0.

## Commands

Focused verification:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-rest-core -am test -Dtest=PolicyRepoMultiRoleTest,PolicyRepoBorrowedVocabularyTest,PolicyRepoApplicationScopeTest,PolicyStoreRoutingTest,PolicyBaselineEvaluationTest,PolicyAdmissionRefusedExceptionMapperTest,RunTimeExceptionMapperTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Downstream compile:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework,quantum-system-rest -am test-compile -DskipTests
```

Mongo rerun outside the sandbox, with the battery's existing test Mongo environment:

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-morphia-repos -am test -Dtest=PolicyRepoMultiRoleMongoIT -Dsurefire.failIfNoSpecifiedTests=false
```

Then rerun the orchestrator's local Auth lifecycle battery against the rebuilt
candidate. The session's Code MCP workspace-status call was refused by the tool
approval policy; source inspection/review used local files. Planning tools were
not called, as directed by BRIEF.md.

## Commit blocker

The explicit-file `git add` failed creating
`framework/.git/worktrees/access-policy-gates/index.lock`: `Operation not permitted`.
No commit was created. All Round 11-U changes remain unstaged for the orchestrator
as the brief directs when Git is blocked. BRIEF.md was not staged or edited.
