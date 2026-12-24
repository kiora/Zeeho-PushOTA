#!/usr/bin/env bash
set -eu
if [ "$#" -ne 1 ]; then echo "用法：bash tools/verify-ae7-loopback.sh <AE7 BIN>" >&2; exit 2; fi
base=$(cd "$(dirname "$0")/.." && pwd)
src=$base/app/src/main/java/com/sillage/zeeho/dashboardota
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
java -m jdk.compiler/com.sun.tools.javac.Main -encoding UTF-8 -d "$tmp" \
  "$base/tools/shared/org/json/JSONObject.java" "$base/tools/ae7-loopback/VerifyAe7.java" \
  "$src"/{DashboardTransport,OtaSession,NetworkAddress,Fe41Update,OtaWire,OtaPreparation,PackageVerifier,VehicleModel,Ae7Route}.java
java -cp "$tmp" com.sillage.zeeho.dashboardota.VerifyAe7 "$1"
