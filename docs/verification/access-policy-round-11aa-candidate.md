# Round 11-AA: borrowed-area wildcards

## Change and compatibility

`PolicyRepo` admits a concrete area with wildcard functionalDomain when the application owns that area or borrows domains in it through `Application.uses`. Application-specific area `*` and unlisted areas are refused with `POLICY_WILDCARD_OUTSIDE_APPLICATION`. Borrowed role checks remain in place. `ApplicationDeclarationValidator` admits the same borrowed-area form.

The implementation expands borrowed-area wildcards during stored-policy loading, in the shared merge path used by both `getEffectiveRules` and `getEffectiveRulesForIdentities`, including scoped and legacy overloads. Each expansion names one listed domain and one owner-registered action. `VocabularyReference` has no separate action subset: borrowing a domain grants its owner's registered actions. A concrete rule action intersects that set. Unlisted domains and undeclared actions have no expanded rule. Shared `applicationId: "*"` catalog rows do not confer area ownership. Existing concrete-domain admission for those rows remains unchanged.

The stored policy retains one broad rule per role. Expansion preserves identity, body, filters, excluded fields, scripts, effect, priority and finalRule. Existing policy-cache reload semantics apply to vocabulary changes. Platform/global policies and owned-area wildcard matching retain their existing loading behavior. No provider ABI, token, wire format, role data or policy pack changed. Clients can now submit the borrowed-area wildcard; application-specific global/unlisted-area wildcard submissions are refused.

Files: PolicyRepo.java, ApplicationDeclarationValidator.java, their tests, new PolicyRepoBorrowedWildcardMongoIT.java, permissions.adoc and appendix/configuration.adoc.

## Verification

- Tests first: the new declaration test failed against the original implementation (`ApplicationDeclarationValidatorTest.borrowedAreaWildcardUsesDeclaredVocabulary`); `/private/tmp/r11aa-red.log`.
- PASS: 93 unit/conformance tests, zero failures/errors/skips: ApplicationDeclarationValidatorTest (35), PolicyRepoBorrowedVocabularyTest (17), PolicyRepoMultiRoleTest (2), PolicyRepoApplicationScopeTest (7), PolicyConformanceVectorTest (26), RuleContextPrioritizationAndMatchingTest (2), RuleContextReloadKeepsContributedRulesTest (2), PolicyBaselineEvaluationTest (2). `/private/tmp/r11aa-tests.log`.
- PASS: offline reactor test compilation through quantum-framework; `/private/tmp/r11aa-compile.log`. The final focused test run recompiles the modified models/repos and their tests.
- Mongo attempt: PolicyRepoBorrowedWildcardMongoIT compiled, but failed before its assertions with MongoTimeoutException caused by `SocketException: Operation not permitted` opening the local test Mongo socket. One test, zero assertion failures, one infrastructure error. `/private/tmp/r11aa-mongo.log`. This fixture uses real policy persistence/selection and in-memory vocabulary repositories; it does not prove live vocabulary provisioning.
- Policy lint: existing built quantum-cli/target/quarkus-app/quarkus-run.jar against Enterprise's unchanged realm-access-policies directory exited 0, zero errors, 21 existing priority-band warnings. This is pack lint, not execution of the new declaration validator. `/private/tmp/r11aa-lint.log`.
- `git diff --check` passed. BRIEF.md is unchanged. No push, merge, deployment or Auth data changes.

Two old test expectations were changed because they explicitly required the now-authorized rejection: borrowedOnlyApplicationCannotWriteWildcards now tests only global/unlisted areas; wildcardDomainOverABorrowedAreaIsRefusedEvenWhenTheApplicationOwnsOtherAreas now accepts the borrowed form with and without owned vocabulary. New coverage checks foreign-role refusal, domain/action exclusion through actual RuleContext decisions in both cache modes, per-domain action sets, concrete-action intersection, stored rule immutability, and preservation of row/body/field constraints.

## Reproduction and Mongo rerun list

Focused non-Mongo verification:

```sh
mvn -q -pl quantum-morphia-repos -am test \
  -Dtest=PolicyRepoBorrowedVocabularyTest,PolicyRepoMultiRoleTest,PolicyRepoApplicationScopeTest,ApplicationDeclarationValidatorTest,PolicyConformanceVectorTest,RuleContextPrioritizationAndMatchingTest,RuleContextReloadKeepsContributedRulesTest,PolicyBaselineEvaluationTest \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -DargLine="-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar" \
  -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s \
  -Dmaven.repo.local.tail="$HOME/.m2/repository" -o
```

Outside the sandbox, with the isolated test replica set configured through `MONGODB_CONNECTION_STRING`, run the exact Mongo list: `PolicyRepoBorrowedWildcardMongoIT`, `PolicyRepoMultiRoleMongoIT`, `MultiRolePolicyLookupTest`.

```sh
mvn -q -pl quantum-framework -am test \
  -Dtest=PolicyRepoBorrowedWildcardMongoIT,PolicyRepoMultiRoleMongoIT,MultiRolePolicyLookupTest \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -DargLine="-javaagent:$HOME/.m2/repository/org/mockito/mockito-core/5.21.0/mockito-core-5.21.0.jar --add-opens=java.base/java.lang.invoke=ALL-UNNAMED" \
  -Dmaven.repo.local=/private/tmp/claude-501/s/757144897756/scratchpad/m2-r11s \
  -Dmaven.repo.local.tail="$HOME/.m2/repository" -o
```

## Commit status

`git add` was refused while creating `framework/.git/worktrees/access-policy-gates/index.lock`: `Operation not permitted`. No commit SHA was produced. The changes remain unstaged for the orchestrating session to commit; BRIEF.md was not included. No push was attempted.
