# Round 11-X: multi-role query and public login admission

Supersedes 11-W. Framework-only candidate based on f59dc50c. No Auth data,
provider interfaces, push/pop behavior, Enterprise source, push or deployment changed.
BRIEF.md is untouched.

## Changes

- **Query choice (a):** PolicyRepo uses Morphia 3.0.2 Query.disableValidation()
  only on its internal identity-selection query. Rule is codec-backed rather than
  Morphia-mapped, so the valid stored rules.securityURI.header.identity path cannot
  pass Morphia mapping validation. The DB still selects principal matches, wildcard
  principals, and nested rule identity matches. Inputs remain quoted, anchored and
  case-insensitive. Only requested rule identities are assembled; application/realm
  scope filtering is unchanged. No global validation setting changes.
- **Round 11-V:** retained the carried-over SecurityFilter early anonymous context
  for unauthenticated @PermitAll requests. It precedes authenticated realm/application/
  tenant admission; the public handler validates selectors. Protected anonymous routes
  still return 401; authenticated policy denials remain 403. The existing
  SecurityAPITests conflicting-login 400 and protected-route 401 assertions remain.
- **Kept:** 11-U direct USER policy admission and PolicyAdmissionRefusedException
  HTTP 400 mapping, and all 11-T changes.
- **Guidance:** auth.adoc and permissions.adoc now consistently allow multiple role
  identities in one policy, retaining one broad rule per role.

## Tests and files

PolicyRepoMultiRoleTest extracts its cache-on/off decision check for reuse by
PolicyRepoMultiRoleMongoIT. The latter saves real policies, runs the actual query,
checks user DENY at -1/final and admin ALLOW with both cache settings, checks literal
case-insensitive matching, and compares scoped/full-load results. No expectation
was weakened. SystemApiBoundaryHttpTest adds an authenticated system create/read
of an Application through HTTP and removes only that uniquely named test row.
AuthenticatedPolicyHttpTest and SecurityFilterAnonymousTest retain the added public
endpoint realm/tenant-header checks. SeedLoaderIntegrationTest is included in the
external rerun to exercise actual seed loading.

Focused offline reactor passed: **34 tests, 0 failures, 0 errors, 0 skipped**:
PolicyRepoMultiRoleTest (2), PolicyRepoBorrowedVocabularyTest (13),
PolicyRepoApplicationScopeTest (7), PolicyStoreRoutingTest (2),
PolicyBaselineEvaluationTest (2), PolicyAdmissionRefusedExceptionMapperTest (1),
RunTimeExceptionMapperTest (3), SecurityFilterAnonymousTest (4).
Log: /tmp/r11x-focused.log.

Downstream test compilation through quantum-framework and quantum-system-rest
passed (exit 0), /tmp/r11x-compile.log. git diff --check passed.

The pre-fix Mongo attempt could not reach Mongo: SocketException: Operation not
permitted (/tmp/r11x-mongo-red.log). This is an environment blocker, not a reproduced
query-validation failure. The final Mongo run was also blocked at fixture insertion with the same socket
error (/tmp/r11x-mongo-final.log); the reactor stopped before HTTP/seed suites.
A separate runtime HTTP attempt also failed to bind its HTTP server with
SocketException: Operation not permitted (/tmp/r11x-http.log): 25 tests reported,
2 startup errors and 23 skipped, no accepted HTTP result.
Real Mongo, seed loading and HTTP acceptance remain
external verification gates; no live Auth acceptance is claimed.

## Exact external Mongo/HTTP rerun

Use the existing disposable replica-set test environment with
MONGODB_CONNECTION_STRING set by the operator. The Mongo IT honors it (or
quantum.test.mongo-uri); do not point these fixture suites at live Auth data.
The explicit -Dtest includes the Mongo IT despite its IT suffix.

```sh
mvn -q -o -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s -Dmaven.repo.local.tail=$HOME/.m2/repository -pl quantum-framework -am test -Dtest=PolicyRepoMultiRoleMongoIT,SecurityAPITests,AuthenticatedPolicyHttpTest,AuthorizationLifecycleHttpTest,RemotePrincipalSourceHttpTest,SystemApiBoundaryHttpTest,SeedLoaderIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false -DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar
```

Then the orchestrator should rerun its local Auth lifecycle battery against its
rebuilt candidate to establish real Auth seed/startup and request acceptance.
The sandbox cannot establish those results. Code MCP workspace status was refused
by tool approval policy; review used local source. No planning tools were called.

## Commit blocker

Explicit-file git add failed creating
framework/.git/worktrees/access-policy-gates/index.lock: Operation not permitted.
No commit was created; all changes remain unstaged for the orchestrator, as the
brief directs. BRIEF.md was neither edited nor staged.
