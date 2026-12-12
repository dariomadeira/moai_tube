#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

GRADLE_JAVA_ARG=()
if command -v mise >/dev/null 2>&1; then
  JDK17_HOME="$(mise where java@temurin-17 2>/dev/null || true)"
  if [[ -n "$JDK17_HOME" && -d "$JDK17_HOME" ]]; then
    export JAVA_HOME="$JDK17_HOME"
    GRADLE_JAVA_ARG=("-Dorg.gradle.java.home=$JDK17_HOME")
  fi
fi

echo "Compilando y empaquetando moai_tube..."
if [[ -x "./gradlew" ]]; then
  ./gradlew "${GRADLE_JAVA_ARG[@]}" :plugin:packagePlugin --no-daemon
else
  gradle "${GRADLE_JAVA_ARG[@]}" :plugin:packagePlugin --no-daemon
fi

echo ""
echo "Artefactos generados en dist/:"
find dist -type f | sort | while read -r f; do
  printf "%-40s %10s bytes\n" "$f" "$(stat -c%s "$f")"
done
