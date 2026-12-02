#!/bin/sh
# Build sai42-hwp2hwpx.jar (HWP5 -> HWPX converter) from pinned upstream sources. Needs curl, unzip, sha1sum, JDK 17.
# Usage: build.sh [output.jar]  (default ./sai42-hwp2hwpx.jar in the calling directory)
# Upstream (all Apache-2.0, see LICENSE-Apache-2.0.txt): kr.dogfoot:hwplib 1.1.11, kr.dogfoot:hwpxlib 1.0.9,
# github.com/neolord0/hwp2hwpx @ 62d95b980a4e3a6766877dd3fb6f7f45f4afcf3d (2026-10-26).
# The jar the AI server runs is pinned by SHA-256 in notice_ai/integration_api/hwp_oss.py (JAR_SHA256);
# a rebuilt jar differs in timestamps, so update that pin together with the installed file.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
out=$(cd "$(dirname "${1:-sai42-hwp2hwpx.jar}")" && pwd)/$(basename "${1:-sai42-hwp2hwpx.jar}")
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
get() { curl -fsSL -o "$1" "$2"; }
get hwplib.jar https://repo1.maven.org/maven2/kr/dogfoot/hwplib/1.1.11/hwplib-1.1.11.jar
get hwpxlib.jar https://repo1.maven.org/maven2/kr/dogfoot/hwpxlib/1.0.9/hwpxlib-1.0.9.jar
echo "7d7a8887220640738110875d29adc086cffc2012  hwplib.jar" | sha1sum -c -
echo "e10a0d019d0d7d3b449e7fd2b78cf1fcdb28b011  hwpxlib.jar" | sha1sum -c -
get src.zip https://github.com/neolord0/hwp2hwpx/archive/62d95b980a4e3a6766877dd3fb6f7f45f4afcf3d.zip
unzip -q src.zip
find hwp2hwpx-*/src/main/java -name '*.java' > sources.txt
mkdir classes fat
javac --release 17 -nowarn -encoding UTF-8 -cp hwplib.jar:hwpxlib.jar -d classes @sources.txt
javac --release 17 -encoding UTF-8 -cp classes:hwplib.jar:hwpxlib.jar -d classes "$here/Hwp2HwpxCli.java"
(cd fat && jar xf ../hwplib.jar && jar xf ../hwpxlib.jar && rm -f META-INF/MANIFEST.MF)
cp -r classes/. fat/
mkdir -p fat/META-INF/licenses
cp "$here/LICENSE-Apache-2.0.txt" fat/META-INF/licenses/Apache-2.0-hwplib-hwpxlib-hwp2hwpx.txt
printf 'Main-Class: Hwp2HwpxCli\n' > manifest.txt
jar cfm "$out" manifest.txt -C fat .
sha256sum "$out"
