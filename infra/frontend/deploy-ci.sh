#!/bin/sh
set -eu
test "${CI_COMMIT_BRANCH:-}" = frontend
test "${CI_COMMIT_REF_PROTECTED:-}" = true
test "${SAI42_CD_ENABLED:-}" = true
test -f "${SAI42_DEPLOY_KEY:?protected deploy key required}"
case "$CI_COMMIT_SHA" in *[!0-9a-f]*|'') exit 1;; esac
test "${#CI_COMMIT_SHA}" -eq 40
case "$CI_PIPELINE_ID:$CI_JOB_ID" in *[!0-9:]*|'') exit 1;; esac
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT HUP INT TERM
chmod 700 "$work"
install -m 600 "$SAI42_DEPLOY_KEY" "$work/key"
test -f frontend/dist/index.html
tar -czf "$work/site.tar.gz" -C frontend/dist .
hash=$(sha256sum "$work/site.tar.gz" | cut -d ' ' -f 1)
printf '{"version":1,"project":"s15-final/S15P31A509","branch":"frontend","protected":true,"commit":"%s","pipeline":"%s","job":"%s","artifact_sha256":"%s"}\n' "$CI_COMMIT_SHA" "$CI_PIPELINE_ID" "$CI_JOB_ID" "$hash" > "$work/metadata.json"
tar -C "$work" -cf - metadata.json site.tar.gz | ssh -T -i "$work/key" -o IdentitiesOnly=yes -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=15 -o ServerAliveInterval=15 -o "UserKnownHostsFile=$CI_PROJECT_DIR/infra/frontend/ci_known_hosts" sample-1f16ce3b@example.invalid
