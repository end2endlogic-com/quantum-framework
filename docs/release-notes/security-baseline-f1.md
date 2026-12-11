# Declared security baselines — F1

Security baselines are opt-in declarations and authoring diagnostics. Existing
applications keep the same authorization decisions and baseline logging is silent
with the default `quantum.security.baseline.enforcement=off`.

`warn` reports policy findings at startup, seed admission and policy save; `strict`
also reports only in this release. Neither mode refuses operations. Baselines do
not replace call-site defaults. Engine adoption and strict refusal are deferred.

Additive contracts: Policy.kind (missing/null reads as RULES), Policy.baseline,
response-only Policy.warnings, SecurityCheckResponse.decidedBy (RULE/DEFAULT).
No provider interface, response constructor, token or existing field is removed.
These Java producer models supply generated OpenAPI schemas; the checked-in
control-plane and CLI-auth contracts do not include these models. No checked-in
SDK representation of Policy or SecurityCheckResponse exists in this repository.
Consumers with closed JSON schemas must regenerate from their producer's OpenAPI
before opting into response warnings. No generated client is hand-edited here.

The CLI and test-jar lint helper are invoked explicitly by applications. No
baseline documents are seeded by this change.

The packaged CLI accepts `java -jar quarkus-run.jar policy lint <dir>`
without token credentials. It exits 0 with no ERROR findings, 1 on policy errors,
and 2 on invalid input. The legacy token invocation remains
`java -jar quarkus-run.jar -u <user> -p ... [opts]`, with credentials required.
