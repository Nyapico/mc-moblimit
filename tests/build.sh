#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
api_dir="${PAPER_LIBRARIES:-/opt/minecraft/libraries}"
mapfile -t deps < <(find "$api_dir" -type f -name '*.jar' | sort)
classpath=$(IFS=:; printf '%s' "${deps[*]}")
mkdir -p build/classes dist
find build/classes -type f -delete
mapfile -t sources < <(find src/main/java -name '*.java' | sort)
javac -encoding UTF-8 --release 21 -cp "$classpath" -d build/classes "${sources[@]}"
cp -r src/main/resources/. build/classes/
jar --create --file dist/DomMobLimitTest-1.0.0.jar -C build/classes .
sha256sum dist/DomMobLimitTest-1.0.0.jar
