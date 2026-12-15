# Round 11-Z and addition

## Causes and bounded fixes

- Anonymous login/public requests: `SecurityFilter` already skipped principal admission, but `MigrationCheckRequestFilter.resolveMigrationRealm` still admitted `X-Realm` through `RequestRealmAdmission`. Anonymous requests now check the configured default/system schemas without selecting a datastore from headers. The anonymous public principal also uses the system realm rather than an unadmitted header. Handlers retain the original selectors and validate them (conflicting login selectors remain 400). Authenticated selection/admission is unchanged.
- Deleted credential: `PrincipalContextResolver.findCredential` threw an `IllegalStateException` in signed-claims mode when the token subject no longer existed. Both modes now produce `PRINCIPAL_UNKNOWN`. The local filter converts that typed refusal through `RemotePrincipalResolutionException`, returning the existing 401 `{code,message}` envelope without store/subject details.

No provider signatures, token formats, role data, policies or public response fields changed. Clients holding a deleted identity's legacy token receive 401 instead of 500 and must reauthenticate with an existing identity. No deployment or data changes were performed.

## Regression coverage

- `MigrationCheckRequestFilterTest.anonymousSelectorsNeverChooseAMigrationDatastore`: configured schemas still checked; no header admission.
- `SecurityFilterAnonymousTest`: updated the anonymous context expectation from the untrusted header to the system realm.
- `AuthenticatedPolicyHttpTest.anonymousPermitAllWithRealmAndTenantSkipsAdmissionAndPolicy`: real HTTP filter chain, real migration filter and realm admission bean; asserts no directory, membership or credential lookups and no migration check on the header's realm. Persistence/authority services remain mocked, not the filters.
- `PrincipalContextResolverRefusalTest.deletedCredentialIsUnknownForBothTokenModes`: removed credential gives typed 401 in identity and signed-claims modes.
- `PrincipalContextResolverParityTest.deletedCredentialUsesTheTypedHttpRefusalOnTheSignedPath`: same token claims after removing the fixture credential reach the filter's 401 conversion.
- `SecureResourceTest.deletedCredentialRejectsTheSameUnexpiredToken`: Mongo-backed create/sign-in, successful authenticated HTTP request, profile/credential removal, then the identical token must get 401 `PRINCIPAL_UNKNOWN`. Does not replace or weaken existing expectations.
- Existing `SecurityAPITests.testAuthentication` retains the anonymous conflicting-realm 400 assertion unchanged.

## Verification

- PASS: offline `mvn -q -pl quantum-framework -am test-compile -DskipTests` with the requested local repository/tail; log `/private/tmp/r11z-compile.log`.
- PASS: 91 focused unit tests: MigrationCheckRequestFilterTest (14), SecurityFilterAnonymousTest (4), PrincipalContextResolverRefusalTest (56), PrincipalContextResolverParityTest (17). Mockito was supplied with `-DargLine=-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar` because self-attachment is blocked here.
- HTTP attempt: combined runtime selection reported 128 tests, 0 assertion failures, 4 startup errors, 33 skipped (the 91 unit tests passed). CrossApplication A/B could not bind the HTTP server: `SocketException: Operation not permitted`. RemotePrincipalSourceHttpTest hit `PRINCIPAL_SOURCE_AUDIENCE_CONFIGURED` during boot; AuthenticatedPolicyHttpTest inherited that boot failure, and AuthorizationLifecycleHttpTest was skipped. These are not HTTP passes. Log `/private/tmp/r11z-http.log`.
- The Mongo-backed SecurityAPITests and new SecureResourceTest compiled but were not executed: the sandbox cannot start the HTTP server. Re-run outside the sandbox. Provider ABI/OAuth probes were not rerun; no provider or OAuth interface changed.
- `git diff --check` passed. BRIEF.md was neither edited nor staged. The concurrent 11-Y fixture commit was left intact.

## Commit status

The sandbox refused `git add` and `git commit` while creating
`framework/.git/worktrees/access-policy-gates/index.lock` (`Operation not permitted`).
This candidate remains unstaged for the orchestrating session to commit; no commit
SHA was produced. No push was attempted.

## Mongo rerun

From this worktree, with `MONGODB_CONNECTION_STRING` pointing to the isolated test Mongo used for the battery:

```sh
mvn -q -pl quantum-framework -am test \
  -Dtest=SecurityAPITests,SecureResourceTest,AuthenticatedPolicyHttpTest,SecurityFilterAnonymousTest,MigrationCheckRequestFilterTest,PrincipalContextResolverRefusalTest,PrincipalContextResolverParityTest,AuthorizationLifecycleHttpTest \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -DargLine="-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar --add-opens=java.base/java.lang.invoke=ALL-UNNAMED" \
  -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s \
  -Dmaven.repo.local.tail="$HOME/.m2/repository" -o
```

Run `RemotePrincipalSourceHttpTest`, `CrossApplicationAHttpTest`, and
`CrossApplicationBHttpTest` each in a fresh Maven invocation using the same command
and replacing `-Dtest=...` with the single class name. This separates their test
profiles; if the remote profile still refuses configured audiences, report that
existing configuration conflict rather than weakening admission.

HTTP acceptance remains required against Mongo before rollout. No push, merge or deployment is part of this candidate.
