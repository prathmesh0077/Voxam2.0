#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
npm --prefix frontend ci
npm --prefix frontend test
npm --prefix frontend run build
"${VOXAM_MVN:-mvn}" -f backend/pom.xml clean package
