# Opt-in baseline enforcement (1.4.3-SNAPSHOT)

`quantum.security.baseline.enforcement` still defaults to `off`. No baseline is
seeded by this release. Off preserves existing defaults, including the ALLOW
default for `@Authenticated` endpoints, and performs no baseline reporting.

`warn` leaves decisions unchanged and reports missing baselines and no-rule
divergences from call-site defaults. Metrics are
`quantum.security.baseline.missing` (app) and
`quantum.security.baseline.divergence` (app, defaultEffect, baselineEffect).
Warnings are deduplicated per application/realm and application/realm/capability,
respectively, for the lifetime of the process.

`strict` uses the application's declared baseline at every RuleContext call site.
The application comes from PrincipalContext, falling back to the service's
`quantum.security.session.application-id`. Resolution prefers the request realm
over `*` within that application, using policies in the configured policy-store
realm. Cache invalidation follows policy reloads.

Without a determining rule, responses identify `decidedBy: BASELINE` and
`baselineRef`. An ALLOW baseline contributes its declared scope to the existing
read/write filter machinery. Unresolved variables fail closed. A missing baseline
denies with `reason: NO_BASELINE`, including before provider delegation. Existing
built-in system identity rules and explicit endpoint/platform bypasses remain.

Strict startup requires the service application id, its baseline in the default
realm and a stored policy set without validator ERRORs. Strict seed admission
refuses erroneous combined policy sets before writes. Policy create/update/delete
refuse new ERROR findings with HTTP 409 and structured findings, including on inherited
field-pair and bulk update routes. Refusals include duplicate
baselines and removal of an application's last baseline. WARNINGs never refuse.

Before opting in, author and lint the application's baseline, use warn to inspect
no-rule differences, and update explain-response clients to accept the new BASELINE
enum value and optional baselineRef/reason fields. Strict may deny authenticated
endpoints that previously relied on the annotation's ALLOW default. Authentication,
JWT/provider interfaces and default configuration are unchanged.

The SHADOWED_RULE diagnostic now requires an intervening final rule to cover the
earlier rule's URI, application and realm without scripts or row filters. A final
billing rule no longer suppresses a warning about a later docs ALLOW overriding a
non-final docs DENY.
