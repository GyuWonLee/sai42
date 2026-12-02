#!/bin/sh
set -eu
test "${CI_COMMIT_BRANCH:-}" = backend
test "${CI_COMMIT_REF_PROTECTED:-}" = true
test "${SAI42_CD_ENABLED:-}" = true
test -f "${SAI42_DEPLOY_KEY:?Set the protected file variable SAI42_DEPLOY_KEY}"
case "$CI_COMMIT_SHA" in *[!0-9a-f]*|'') exit 1;; esac
test "${#CI_COMMIT_SHA}" -eq 40
case "$CI_PIPELINE_ID:$CI_JOB_ID" in *[!0-9:]*|'') exit 1;; esac

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT HUP INT TERM
chmod 700 "$work"
install -m 600 "$SAI42_DEPLOY_KEY" "$work/deploy-key"
set -- Backend_/sai42/build/libs/*.jar
test "$#" -eq 1
test -f "$1"
cp "$1" "$work/app.jar"
hash=$(sha256sum "$work/app.jar" | cut -d ' ' -f 1)
printf '{"version":1,"project":"s15-final/S15P31A509","branch":"backend","protected":true,"commit":"%s","pipeline":"%s","job":"%s","jar_sha256":"%s"}\n' \
  "$CI_COMMIT_SHA" "$CI_PIPELINE_ID" "$CI_JOB_ID" "$hash" > "$work/metadata.json"
tar -C "$work" -cf - metadata.json app.jar | ssh -T \
  -i "$work/deploy-key" -o IdentitiesOnly=yes -o BatchMode=yes \
  -o StrictHostKeyChecking=yes -o ConnectTimeout=15 -o ServerAliveInterval=15 \
  -o "UserKnownHostsFile=$CI_PROJECT_DIR/infra/prod/ci_known_hosts" \
  sample-1f16ce3b@example.invalid
