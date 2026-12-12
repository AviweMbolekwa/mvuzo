#!/usr/bin/env bash
# Starts Mvuzo with its built-in PostgreSQL and demo data on http://localhost:8080
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
MVN="$(command -v mvn || echo "$HOME/.local/java-tools/apache-maven-3.9.9/bin/mvn")"
exec "$MVN" -q spring-boot:run "$@"
