#!/usr/bin/env bash
# 제공된 Ubuntu 호스트의 최초 설정. ubuntu 계정에서 sudo 권한으로 실행한다.
set -euo pipefail
trap 'echo "Bootstrap failed at line $LINENO" >&2' ERR

if [ "$(id -un)" != ubuntu ]; then
  echo 'Run as the existing ubuntu user; do not change system directory permissions.' >&2
  exit 1
fi
sudo -n true
. /etc/os-release
if [ "$ID" != ubuntu ] || [ "$VERSION_CODENAME" != noble ] || [ "$(dpkg --print-architecture)" != amd64 ]; then
  echo 'This bootstrap was prepared for Ubuntu 24.04 amd64 only.' >&2
  exit 1
fi
if command -v docker >/dev/null 2>&1; then
  echo 'Docker already exists. Inspect it instead of replacing it.' >&2
  exit 1
fi
for task_path in /etc/docker/daemon.json /etc/apt/sources.list.d/docker.list /opt/sai42; do
  if sudo -n test -e "$task_path"; then
    echo "Existing path requires review: $task_path" >&2
    exit 1
  fi
done
for task_package in docker.io docker-compose docker-compose-v2 docker-doc docker-buildx podman-docker containerd runc; do
  if dpkg-query -W -f='${Status}' "$task_package" 2>/dev/null | grep -q 'install ok installed'; then
    echo "Existing package requires review: $task_package" >&2
    exit 1
  fi
done
sudo -n ufw status | grep -q '^Status: active'
systemctl is-active --quiet ssh

task_key=$(mktemp)
task_config=$(mktemp)
trap 'rm -f "$task_key" "$task_config"' EXIT
curl --fail --silent --show-error --location --connect-timeout 15 --max-time 60 https://download.docker.com/linux/ubuntu/gpg -o "$task_key"
task_fingerprint=$(gpg --batch --show-keys --with-colons "$task_key" | awk -F: '$1=="fpr" && !seen {print $10; seen=1}')
if [ "$task_fingerprint" != 9DC858229FC7DD38854AE2D88D81803C0EBFCD88 ]; then
  echo 'Unexpected Docker signing key; no repository added.' >&2
  exit 1
fi
# 없는 상위 디렉터리만 만들고 기존 디렉터리의 권한은 유지한다.
if ! sudo -n test -d /etc/apt/keyrings; then sudo -n install -d -m 0755 /etc/apt/keyrings; fi
if sudo -n test -e /etc/apt/keyrings/docker.asc; then
  sudo -n cmp -s "$task_key" /etc/apt/keyrings/docker.asc || { echo 'Existing Docker signing key differs.' >&2; exit 1; }
else
  sudo -n install -m 0644 "$task_key" /etc/apt/keyrings/docker.asc
fi
printf '%s\n' \
  'Types: deb' \
  'URIs: https://download.docker.com/linux/ubuntu' \
  'Suites: noble' \
  'Components: stable' \
  'Architectures: amd64' \
  'Signed-By: /etc/apt/keyrings/docker.asc' > "$task_config"
if sudo -n test -e /etc/apt/sources.list.d/docker.sources; then
  sudo -n cmp -s "$task_config" /etc/apt/sources.list.d/docker.sources || { echo 'Existing Docker repository differs.' >&2; exit 1; }
else
  sudo -n install -m 0644 "$task_config" /etc/apt/sources.list.d/docker.sources
fi

sudo -n env DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l apt-get -o DPkg::Lock::Timeout=60 -o Acquire::Retries=3 update
task_docker_version=$(apt-cache policy docker-ce | awk '/Candidate:/ {print $2}')
task_cli_version=$(apt-cache policy docker-ce-cli | awk '/Candidate:/ {print $2}')
if [ -z "$task_docker_version" ] || [ "$task_docker_version" = '(none)' ] || [ -z "$task_cli_version" ] || [ "$task_cli_version" = '(none)' ]; then
  echo 'No Docker candidate in the official repository.' >&2
  exit 1
fi
printf 'SELECTED_DOCKER_VERSION=%s\nSELECTED_CLI_VERSION=%s\n' "$task_docker_version" "$task_cli_version"
sudo -n env DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l apt-get -o DPkg::Lock::Timeout=60 -o Acquire::Retries=3 install -y --no-install-recommends \
  "docker-ce=$task_docker_version" "docker-ce-cli=$task_cli_version" containerd.io docker-buildx-plugin docker-compose-plugin

printf '%s\n' '{"log-driver":"local","log-opts":{"max-size":"10m","max-file":"3"},"live-restore":true}' > "$task_config"
sudo -n dockerd --validate --config-file "$task_config"
if ! sudo -n test -d /etc/docker; then sudo -n install -d -m 0755 /etc/docker; fi
# 설치 중 다른 운영자가 호스트를 변경했을 수 있으므로 쓰기 전에 다시 확인한다.
if sudo -n test -e /etc/docker/daemon.json; then
  echo 'A daemon config appeared during install; stop without replacing it.' >&2
  exit 1
fi
sudo -n install -m 0644 "$task_config" /etc/docker/daemon.json
sudo -n systemctl enable docker.service containerd.service
sudo -n systemctl restart docker.service
sudo -n docker info --format 'Docker={{.ServerVersion}} OSType={{.OSType}} LoggingDriver={{.LoggingDriver}}'
sudo -n docker compose version

for task_path in /opt/sai42 /opt/sai42/releases /opt/sai42/shared /opt/sai42/shared/config /opt/sai42/shared/certs /opt/sai42/state; do
  if sudo -n test -e "$task_path"; then echo "Path appeared during install: $task_path" >&2; exit 1; fi
  sudo -n install -d -m 0750 -o ubuntu -g ubuntu "$task_path"
done
sudo -n install -d -m 0700 -o ubuntu -g ubuntu /opt/sai42/shared/secrets

for task_network in sai42-internal sai42-edge; do
  if sudo -n docker network inspect "$task_network" >/dev/null 2>&1; then
    echo "Network appeared during install: $task_network" >&2
    exit 1
  fi
done
sudo -n docker network create --driver bridge --internal \
  --label io.sai42.owner=infra --opt com.docker.network.bridge.host_binding_ipv4=127.0.0.1 sai42-internal
sudo -n docker network create --driver bridge \
  --label io.sai42.owner=infra --opt com.docker.network.bridge.host_binding_ipv4=127.0.0.1 sai42-edge

printf '\nFINAL_SERVICE_STATE\n'
systemctl is-active docker containerd ssh
systemctl is-enabled docker containerd
sudo -n ufw status verbose
sudo -n ss -lntup
sudo -n docker network inspect sai42-internal sai42-edge \
  --format '{{.Name}} internal={{.Internal}} ipam={{json .IPAM.Config}} options={{json .Options}}'
sudo -n docker ps --format '{{.Names}} {{.Image}} {{.Ports}}'
dpkg-query -W -f='${Package}=${Version}\n' docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
