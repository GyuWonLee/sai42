# EC2 rootlesskit AppArmor 예외

Ubuntu의 사용자 네임스페이스 제한으로 rootless DinD 기동이 거부된 것을 확인한 뒤, 사용자 승인으로 이 프로필 하나를 제공 EC2에 적용했다. 대상은 `/usr/local/bin/rootlesskit`이며 동일 경로에서 실행되는 프로그램 전반에 적용된다. `flags=(unconfined)`와 `userns` 허용이 있으므로 일반 샌드박스 프로필로 이해하면 안 된다.

- 서버 파일: `/etc/apparmor.d/usr.local.bin.rootlesskit`, root:root0644.
- SHA256: `c17c1c7c8f9a33e3eb0f6899c035506219128d19db9c8ca5a3d1067709939225`.
- 개별 `apparmor_parser -a -K <파일>`로 로드. 기존 프로필 보존, AppArmor 활성·전역 제한 sysctl 유지, 전체 서비스 재시작 없음.
- Docker 관리 권한이나 job의 호스트 socket 접근을 추가하는 프로필은 아니다. Runner 설정과 별개이며, 이 프로필만으로 실제 Testcontainers CI가 연결되지는 않는다.

다른 호스트에는 자동 적용하지 않는다. 기존 파일/로드된 프로필 충돌을 확인하고 문법을 `sudo apparmor_parser -Q -K <파일>`로 검사한 뒤, 승인된 범위에서만 설치·개별 로드한다. bootstrap은 이 프로필을 자동 설치하지 않는다.

되돌릴 때는 의존하는 rootless 테스트/서비스를 먼저 종료하고, **이 작업에서 추가한 파일과 해시가 같은지 확인**한 뒤 아래 두 단계만 수행한다. 기존 또는 수정된 파일을 임의로 삭제하지 않는다.

```sh
sudo apparmor_parser -R -K /etc/apparmor.d/usr.local.bin.rootlesskit
sudo rm -- /etc/apparmor.d/usr.local.bin.rootlesskit
```

근거: [Rootless Containers AppArmor 안내](https://rootlesscontaine.rs/getting-started/common/apparmor/), [Docker Ubuntu24.04 설명](https://docs.docker.com/engine/security/rootless/troubleshoot/).
