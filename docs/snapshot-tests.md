# Snapshot verification

Every push to `1.4.3-SNAPSHOT` runs two required jobs in parallel on separate
hosted runners. Each has its own disposable single-node MongoDB replica set.
The development publisher runs only when both pass. Central follows on its
own queue.

| Category | Selection |
| --- | --- |
| CI | All default Surefire tests except the named regression classes. Includes the access authority, required application, realm switch and token reader checks. |
| Regression | Invitation and membership variants, lifecycle and bootstrap scenarios, remote directory and system configurations, seed behavior and CLI integration. |

New tests enter CI by default. To move a whole suite, add its fully qualified
class name on one line in `.github/regression-tests.txt`. Remove the line to
move it back. Use concrete names only. Surefire filters classes before Quarkus
discovers test profiles. A method-level tag would still incur discovery cost.
Renamed or fully skipped regression suites fail the report check.

For a local run use JDK 21, Maven 3.9.16 and a disposable Mongo replica set.
Set `MONGODB_CONNECTION_STRING` to that fixture and run either command from
the repository root. Each command cleans the reactor, so save reports before
switching groups. Use separate checkouts and databases for concurrent runs.

```bash
bash scripts/verify_snapshot.sh ci
bash scripts/verify_snapshot.sh regression
```

To compare with the unsplit build, run the existing Maven clean verify command
without test selection. Compare the combined Surefire reports by module, suite
and test case, including skips. The split covers the same snapshot tests as
before. Docs and opt-in integration profiles remain outside this workflow.
