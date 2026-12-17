#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
api_dir="${PAPER_LIBRARIES:-/opt/minecraft/libraries}"
if [[ ! -d "$api_dir" ]]; then printf 'PAPER_LIBRARIES must point to Paper/Purpur 1.21.8 libraries\n' >&2; exit 1; fi
mapfile -t deps < <(find "$api_dir" -type f -name '*.jar' | sort)
classpath=$(IFS=:; printf '%s' "${deps[*]}")
mkdir -p build/classes dist
find build/classes -type f -delete
mapfile -t sources < <(find src/main/java -name '*.java' | sort)
javac -encoding UTF-8 --release 21 -cp "$classpath" -d build/classes "${sources[@]}"
cp -r src/main/resources/. build/classes/
version=$(sed -n 's/^version: //p' src/main/resources/plugin.yml)
jar --create --file "dist/DomMobLimit-${version}.jar" -C build/classes .
sha256sum "dist/DomMobLimit-${version}.jar"
