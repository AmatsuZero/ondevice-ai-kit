#!/usr/bin/env bash
#
# Copyright (c) 2026 AmatsuZero. All rights reserved.
# SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
#

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IDEA_COPYRIGHT_DIR="$REPO_ROOT/.idea/copyright"

mkdir -p "$IDEA_COPYRIGHT_DIR"
cp "$REPO_ROOT/config/copyright/idea/AmatsuZero.xml" "$IDEA_COPYRIGHT_DIR/AmatsuZero.xml"
cp "$REPO_ROOT/config/copyright/idea/profiles_settings.xml" "$IDEA_COPYRIGHT_DIR/profiles_settings.xml"
echo "Installed IntelliJ / Android Studio copyright profile into .idea/copyright/"

if [[ "${1:-}" == "--with-hook" ]]; then
  git -C "$REPO_ROOT" config core.hooksPath .githooks
  chmod +x "$REPO_ROOT/.githooks/pre-commit"
  echo "Configured git core.hooksPath=.githooks"
else
  echo "Tip: pass --with-hook to enable the pre-commit copyright check hook (.githooks/pre-commit)."
fi
