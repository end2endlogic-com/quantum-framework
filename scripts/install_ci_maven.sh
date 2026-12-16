#!/usr/bin/env bash
set -euo pipefail
# Resolver 1.9 reads the retry properties in .mvn/maven.config.
# A runner image upgrade must not silently change that transport.
archive="$RUNNER_TEMP/apache-maven-3.9.16-bin.tar.gz"
curl --fail --silent --show-error --location \
  https://archive.apache.org/dist/maven/maven-3/3.9.16/binaries/apache-maven-3.9.16-bin.tar.gz \
  --output "$archive"
echo "831a8591fe20c8243b1dbe7d71e3244f31d1665b0804b2e825e38cbbe5ce0cafb8338851f90780735568773e0a6cd07bbec107cda0b896b008b861075358b6f6  $archive" | sha512sum --check
tar -xzf "$archive" -C "$RUNNER_TEMP"
echo "$RUNNER_TEMP/apache-maven-3.9.16/bin" >> "$GITHUB_PATH"
