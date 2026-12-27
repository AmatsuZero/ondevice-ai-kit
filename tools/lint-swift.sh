#!/bin/sh
set -eu

swiftlint=${1:-swiftlint}
expected_version=0.65.1
if [ "$("$swiftlint" version)" != "$expected_version" ]; then
    printf 'Expected SwiftLint %s\n' "$expected_version" >&2
    exit 1
fi

exec "$swiftlint" lint --strict --quiet --config .swiftlint.yml
