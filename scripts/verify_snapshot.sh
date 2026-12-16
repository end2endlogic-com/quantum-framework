#!/usr/bin/env bash
# Select classes before Quarkus discovers and bootstraps their test profiles.
set -euo pipefail
cd "$(dirname "$0")/.."
list="$PWD/.github/regression-tests.txt"
case "${1:-}" in
  ci) selection=("-Dsurefire.excludesFile=$list") ;;
  regression) selection=("-Dtest=$(paste -sd, "$list")" -Dsurefire.failIfNoSpecifiedTests=false) ;;
  *) echo "Usage: $0 ci|regression" >&2; exit 2 ;;
esac
: "${MONGODB_CONNECTION_STRING:?Set the disposable replica set connection string}"
mvn -B -ntp -Pprivate-snapshot -pl '!quantum-docs' clean verify "${selection[@]}" \
  -Dgpg.skip=true -Dquarkus.mongodb.devservices.enabled=false \
  -Dquarkus.http.test-port=0 -Dquarkus.http.test-ssl-port=0 \
  -Dquarkus.mongodb.connection-string="$MONGODB_CONNECTION_STRING" \
  -Dquantum.test.mongo-uri="$MONGODB_CONNECTION_STRING" \
  -Dquantum.review.mongo-uri="$MONGODB_CONNECTION_STRING"
python3 scripts/check_snapshot_reports.py "$1"
