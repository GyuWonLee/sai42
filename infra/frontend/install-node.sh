#!/bin/sh
set -eu
version=v24.18.0
test "$(uname -m)" = x86_64
archive="node-$version-linux-x64.tar.gz"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT HUP INT TERM
curl --fail --silent --show-error --location --proto '=https' --tlsv1.2 "https://nodejs.org/dist/$version/$archive" -o "$work/$archive"
curl --fail --silent --show-error --location --proto '=https' --tlsv1.2 "https://nodejs.org/dist/$version/SHASUMS256.txt" -o "$work/SHASUMS256.txt"
(cd "$work" && awk -v file="$archive" '$2 == file { print }' SHASUMS256.txt > selected.sha256 && test -s selected.sha256 && sha256sum -c selected.sha256)
mkdir -p .node
tar -xzf "$work/$archive" --strip-components=1 -C .node
.node/bin/node --version
