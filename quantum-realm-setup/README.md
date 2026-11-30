# quantum-realm-setup

An application sets a realm up **itself**: its migrations, its seed packs and its own setup steps run once
per realm and application version, and a receipt is recorded in the realm. No other service calls the
application back to do it (this replaces System Manager's `POST /internal/realms` callback).

Opt in by depending on this module. There is no switch.

## When a realm is set up

- **At startup**, for the realms the application declares: `quantum.realm-setup.realms`, else
  `quantum.application-registration.realms`. The system realm and patterns are skipped. A realm that fails
  is logged; the application still starts and the realm's first request retries.
- **On the first signed-in request** into any other realm, before its migration check
  (`RealmSetupRequestFilter` calls `RequestRealmSetup`). That filter runs after `SecurityFilter` and sets up
  only the realm `SecurityFilter` built the caller's context in, so a caller is authorized for the realm
  first: naming another registered realm in `X-Realm` sets nothing up. The name was admitted before that
  (`RequestRealmAdmission`: a registered realm, not a reserved name). Anonymous requests and the system
  realm never trigger setup. `quantum.database.migration.enabled=false` turns off the migration check
  only, not setup.

Concurrent first requests run setup once; the others wait (`quantum.realm-setup.wait-seconds`, default
120) and share its result.

## What setup does

1. `MigrationService.ensureRealmMigrated(realm)`: creates and migrates the realm's database, or checks it.
2. `SeedStartupRunner.applySeeds(realm)`: applies the pending seed packs.
3. Every `RealmSetupStep` bean, in ascending `order()`: the application's own work. Each runs as this
   service's system identity in the realm (its user, roles and data domain; the same at startup and on a
   request) with rules off, as migrations run: the realm holds no policies yet, and setup is privileged work
   that starts only from startup configuration or after the caller was authorized for the realm. Governed
   repositories therefore write into the realm. A step writing one tenant's records opens its own context.
4. A receipt in the realm's `realmSetupReceipt` collection: application id
   (`quantum.application-registration.application-id`, else `quarkus.application.name`), version
   (`quantum.realm-setup.version`, else `quarkus.application.version`) and the steps that ran.

A receipt for another version does not count, so an upgrade sets each realm up again on its first request.
Steps must be idempotent: two instances may both run them, and a failure runs every step again.

```java
@ApplicationScoped
public class PlannerRealmRecords implements RealmSetupStep {
    @Inject PlannerRealmService realms;
    public String name() { return "planner-realm-record"; }
    public void setUp(String realm) { realms.ensureRecorded(realm); }
}
```

## Failure

A failed step answers the request with a typed 503 and records nothing:

```json
{"code": "REALM_SETUP_FAILED", "realm": "acme", "step": "planner-realm-record",
 "message": "Realm acme could not be set up in this service; retry the request"}
```

The cause is logged, never returned. Without this module an unmigrated realm is refused with the typed 409
`REALM_NOT_MIGRATED`, as before.

## Moving off the realm callback

Move the work of the application's `POST /internal/realms` handler into a `RealmSetupStep`, delete the
handler (the path then answers 404), and add this module.

## Known gap

Admission proves the realm is registered, not that this application is installed in it. Checking the
install in Auth before setup is a follow-up (auth-system-decoupling plan, R9).

Tests: `RealmSetupServiceTest` here; `RealmSetupRequestFilterTest` and `MigrationCheckRequestFilterTest`
(quantum-security-runtime); `SeedDiscoveryStrictTest` (quantum-seed-core);
`RealmSetupOnFirstRequestTest` end to end (quantum-framework).
