#!/bin/sh
set -eu
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT HUP INT TERM
curl -fsSL --retry 2 --connect-timeout 15 --max-time 120 -o "$work/uv.tar.gz" https://github.com/astral-sh/uv/releases/download/0.12.5/uv-x86_64-unknown-linux-gnu.tar.gz
printf '%s  %s\n' 68a509da24b06b4223a1c0175fb5eb5bc79342b76cbeff0cfe51ac3f5b17b6b2 "$work/uv.tar.gz" | sha256sum -c -
tar -xzf "$work/uv.tar.gz" -C "$work" --strip-components=1
"$work/uv" python install 3.12.12
python=$("$work/uv" python find 3.12.12)
"$python" -B -m unittest discover -s infra/frontend -p 'test_*.py' -v
