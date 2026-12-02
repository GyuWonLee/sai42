# 현재 적용 상태 (2026-10-26)

활성 .gitlab-ci.yml에 테스트 소스 존재 조건을 추가했다. 테스트가 있는 브랜치는 test 성공 후 package를 실행하고, 없는 현재 backend는 package만 실행한다. Runner의 고정 rootless 서비스 허용/TLS 볼륨 구성은 작업048에서 적용됐다. 검증 pipeline242577은 실제20개 통과·실패0·오류0·skip0, 테스트와 패키징 두 job 성공을 확인했다. 아래는 준비 과정의 당시 기록이다. .example은 참고용이며 현재 실행 기준은 루트 .gitlab-ci.yml이다.

# Testcontainers CI 준비

RDS·S3가 없어도 PostgreSQL 임시 컨테이너로 통합 테스트를 실행할 수 있다. 실제 BE 테스트 연결은 합의대로59 backend 병합 후 진행한다. 현재 활성 `.gitlab-ci.yml`과 EC2 Runner 설정은 변경하지 않았다.

`testcontainers.gitlab-ci.yml.example`은 비활성 전체 CI 교체안이다. test 성공 후 build를 실행하고 실패/성공 시 JUnit·HTML 결과를 저장한다. 실패 허용/테스트 skip 설정을 추가하지 않는다. 실제59 통합 후 실행 테스트 수·skipped 수와 보고서를 확인해야 한다.

## Runner 변경 준비안 — 아직 적용하지 않음

현재 config.toml의 runners.docker에 아래 항목을 합치는 방안이다. 다른 설정·토큰은 유지한다. rootless Docker 서비스만 privileged이고 Java job은 privileged=false다. `/certs/client`는 Docker 서비스와 job이 TLS 인증서를 공유하는 Runner 전용 동적 볼륨이며 운영 경로가 아니다.

```toml
privileged = false
services_privileged = true
allowed_services = ["docker:29.9.2-dind-rootless@sha256:ae083cc7de51e7a8e5a597f8fb774ca7914c408a95fc0f1477826a913479518a"]
allowed_privileged_services = ["docker:29.9.2-dind-rootless@sha256:ae083cc7de51e7a8e5a597f8fb774ca7914c408a95fc0f1477826a913479518a"]
volumes = ["/cache", "/certs/client"]
service_memory = "3g"
service_cpus = "2"
```

같은 이름의 기존 항목은 중복 추가하지 않고 교체한다. job의 기존2CPU/3GiB·동시1·작업별 네트워크·JDK 이미지 제한은 유지한다. 서비스는 별도2CPU/3GiB이므로 동시에 약6GiB+Runner/호스트 여유를 고려한다. rootless 내부에는 cgroup 위임이 없을 수 있으며, 바깥 서비스 컨테이너 상한으로 전체 테스트 DB를 제한한다. 호스트 socket·운영 디렉터리·운영 네트워크를 job에 주지 않고 Docker API도 호스트에 공개하지 않는다.

서비스 privileged 역시 호스트 격리 위험이 남는다. 정확히 고정한 공식 이미지로만 제한하며, 로컬 성공을 EC2 커널/AppArmor/GitLab 서비스 연결 성공으로 확대하지 않는다. 적용 시 EC2에서 TLS·컨테이너 생성/동적 포트 접근·Ryuk 정리·서비스 종료 후 자원 회수를 확인한다. 무TLS2375·Ryuk 비활성화로 오류를 우회하지 않는다.

rootless daemon의 내부 소켓은 `/run/user/1000/docker.sock`이다. job은 TLS2376으로 접속하되 Ryuk가 내부 소켓을 마운트할 때는 `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/run/user/1000/docker.sock`을 사용한다. 이는 호스트 소켓을 job에 전달하는 설정이 아니다. 근거: [Testcontainers Docker host detection](https://java.testcontainers.org/features/configuration/#customizing-docker-host-detection).

근거: [GitLab 제한된 rootless DinD](https://docs.gitlab.com/runner/executors/docker/#use-rootless-docker-in-docker-with-restricted-privileged-mode), [Testcontainers GitLab CI](https://java.testcontainers.org/supported_docker_environment/continuous_integration/gitlab_ci/).

## 2026-10-26 로컬 검증 결과

Docker Desktop Linux29.6.2 위에서 rootless DinD29.9.2·TLS2376, Java21과 BE와 같은 Spring Boot4.1.1 의존성 BOM을 사용한 별도 Java 검증 성공. host socket 없음·TLS 검증·rootless 확인·중첩 포트 접근·PostgreSQL16 JDBC 쿼리·DB 컨테이너 삭제 6개 통과. Ryuk 활성 유지. job 비특권/인증서 읽기 전용/포트 미공개/서비스3GiB 상한 확인. 종료 후 검증 프로젝트 자원 정리.

최초 시도에서 rootless 소켓 override 누락으로 Ryuk가 종료되어 중단했고, 해당 변수 추가 후46초에 성공했다. 기존 앱/DB 검사를 반복한 것이 아니라 새 Docker 연결 방식의 검증이다. BE의 contextLoads/Flyway 테스트·EC2·GitLab Runner 실행은 아직 검증하지 않았다. CI 예제도 아직 GitLab CI Lint/실행 대상이 아니며 적용 전에 최종59 설정과 함께 확인한다.

## EC2 사전검증과 해결 결과

2026-10-26 제공 Ubuntu EC2에서 동일 구성을 실행했으나 rootlesskit이 userns 생성 단계에서 거부됐다. 커널 기록은 `profile=unprivileged_userns`, `capname=sys_admin`, 실행 경로 `/usr/local/bin/rootlesskit`이며 `kernel.apparmor_restrict_unprivileged_userns=1`이다. Java/DB 단계까지 실행되지 않았다. 임시 Docker 자원은 정리했고 Runner 설정/컨테이너·UFW·기존 자원 보존을 확인했다.

이후 사용자 승인으로 rootlesskit 경로용 [AppArmor 프로필 하나](../server/apparmor/README.md)를 설치·개별 로드했다. 새 EC2 프로젝트에서 TLS/rootless·중첩 포트·PostgreSQL16 JDBC·DB 삭제 등6항목 성공, Gradle51초. 기존 Runner 설정/컨테이너·UFW·기존 자원·전역 userns 제한을 유지했고 임시 컨테이너/네트워크/인증서 볼륨을 정리했다. 승인된 프로필은 향후 테스트용으로 유지한다.

이번 성공은 EC2에서 별도 Compose/Java로 확인한 결과다. GitLab Runner의 서비스/인증서 볼륨 연결·59의 실제 BE 테스트는 아직 별도 검증이 필요하다. 59 병합 전 현재 활성 CI는 변경하지 않는다. [Docker Ubuntu24.04 설명](https://docs.docker.com/engine/security/rootless/troubleshoot/), [RootlessKit 경로용 프로필](https://rootlesscontaine.rs/getting-started/common/apparmor/).

## CI 예제 문법 확인

2026-10-26 GitLab 프로젝트 CI Lint에서 예제 전체를 검증해 `Syntax is correct`와 test_backend/package_backend 두 job을 확인했다. 편집기 내용을 복사해 로컬 예제와 동일함도 대조했다. 예제 SHA256은 `f3b7733ca3a6bab26790d038c1bf3135b8b8483cface812bb30c169b51a708c7`. 기본 브랜치 simulation·파이프라인 실행·원격 파일 저장은 하지 않았다.

확인 시 backend는63b7966, 59는93bbe96으로 아직 미병합이다. 59에 DB_HOST/PORT/NAME·분리 Flyway계정·health 설정과 공통 migration2개가 추가됐지만 통합/실제 테스트 성공을 의미하지 않는다. 병합 시 최종 소스와 이 예제를 대조하고 Runner 변경·실제 테스트→패키징을 검증한다.

