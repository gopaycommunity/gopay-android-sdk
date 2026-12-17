#!/usr/bin/env bash
# Fetches the Android runtimes Robolectric runs the unit tests on into ~/.m2/repository before the
# tests start. Robolectric fetches them from Maven Central while the tests run, one attempt per
# test, and a 429 there fails the tests (it failed the Maven Central publication of 3.2.0). It uses
# the copy in ~/.m2/repository when the jar is there. Used by both GitHub workflows and the
# Bitbucket test step, which cache that directory.
set -euo pipefail

# The runtimes as android-all-instrumented versions: API 34 for @Config(sdk = [34]) and API 35, the
# newest Robolectric 4.14.1 knows, whose resources it loads for every test. They change with the
# Robolectric version in sdk/build.gradle.kts; a stale list only means Robolectric fetches the
# runtimes itself. The CI caches are keyed on this file.
versions=(14-robolectric-10818077-i7 15-robolectric-12650502-i7)

# On GitHub a warning and an error are annotations on the run; Bitbucket prints them as they are.
warning() { if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::warning::$1"; else echo "Warning: $1"; fi; }
error() { if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::error::$1"; else echo "Error: $1" >&2; fi; }

staging=""
trap '[ -z "$staging" ] || rm -rf "$staging"' EXIT

for version in "${versions[@]}"; do
  name="android-all-instrumented-$version"
  path="org/robolectric/android-all-instrumented/$version"
  dir="$HOME/.m2/repository/$path"
  if [ -f "$dir/$name.jar" ]; then
    echo "$name.jar is in the local Maven repository."
    continue
  fi
  # curl retries a 429 with a growing delay and honours Retry-After; Google's mirror of Maven
  # Central is the second source. Robolectric checks the same SHA-512 files.
  [ -z "$staging" ] || rm -rf "$staging"
  staging=$(mktemp -d)
  for file in "$name.pom" "$name.pom.sha512" "$name.jar" "$name.jar.sha512"; do
    for repo in https://repo1.maven.org/maven2 https://maven-central.storage-download.googleapis.com/maven2; do
      if curl -fsSL --retry 6 --retry-max-time 300 -o "$staging/$file" "$repo/$path/$file"; then
        continue 2
      fi
      warning "could not fetch $file from $repo."
    done
    error "could not fetch $file."
    exit 1
  done
  for file in "$name.pom" "$name.jar"; do
    echo "$(cat "$staging/$file.sha512")  $staging/$file" | sha512sum --check --quiet
  done
  # The jar goes last: Robolectric takes the artifact as fetched once the jar is there.
  mkdir -p "$dir"
  mv "$staging/$name.pom" "$staging/$name.pom.sha512" "$staging/$name.jar.sha512" "$dir/"
  mv "$staging/$name.jar" "$dir/"
  echo "Fetched $name.jar."
done
