# 테스트·패키징 GitLab CI

테스트 소스(Java/Kotlin/Groovy)가 있으면 test_backend 성공 후 package_backend에서 JAR를 생성한다. 2026-10-28 backend에는 테스트 소스가 병합되어 테스트 후 패키징을 실행한다. 앱 실행·DB/Flyway·Docker 이미지 게시·서버 배포는 하지 않는다. 서버 Registry 제공 여부가 미확정이어도 JAR를 GitLab job artifact로 저장할 수 있다.

## 실행 조건

- backend 대상 MR 및 backend 브랜치 push(MR 병합 반영 포함)는 `.gitlab-ci.yml`의 `backend_changes`에 해당하는 변경이 있을 때만 파이프라인을 생성한다.
- 실행 대상: 백엔드 Java/Kotlin/Groovy 소스, 리소스(설정·SQL·테스트 자료 포함), Gradle 빌드/설정/래퍼/잠금 파일, buildSrc, Dockerfile/.dockerignore, 활성 CI, infra의 YAML·셸·conf·toml·SQL 및 rootlesskit AppArmor 프로필.
- 루트/백엔드 README, docs, infra의 Markdown 안내와 비활성 `.example` 파일만 변경하면 자동 파이프라인을 생성하지 않는다. 문서와 실행 대상 파일을 함께 변경하면 생성한다. 리소스·Gradle·buildSrc 안의 자료는 빌드/실행 입력이므로 확장자와 관계없이 실행 대상이다.
- backend 또는 infra 브랜치에서 수동 실행한 파이프라인.
- 다른 브랜치의 일반 push는 파이프라인을 만들지 않는다. 검증 전 원격 push나 MR을 자동 수행하지 않는다.

push는 이전 커밋, MR은 대상 브랜치와의 차이를 기준으로 GitLab이 변경 경로를 판단한다. 코드 변경이 남아 있는 MR에 문서 커밋을 추가하면 MR 전체 차이에 코드가 있으므로 CI가 다시 생성될 수 있다. 새 backend 브랜치의 최초 push도 GitLab의 changes 규칙에 따라 실행될 수 있다. 수동 실행에는 경로 제한을 적용하지 않는다. 새 빌드·배포 경로를 도입하면 `backend_changes`에도 추가한다.

2026-10-28 [파이프라인 #246332](https://lab.ssafy.com/s15-final/S15P31A509/-/pipelines/246332)에서 테스트 101개가 실패·오류·건너뜀 0개로 통과하고 패키징에 성공했다. 아래 최초 패키징 기록은 2026-10-26 당시 상태다. 이 결과는 운영 DB/S3 연동·배포 검증이 아니다.

작업 태그는 `sai42-build`, 제한 시간은 15분이다. Java 21 공식 이미지를 기존 Dockerfile과 같은 digest로 사용한다. Gradle wrapper·의존성 캐시를 재사용하고 캐시 키는 wrapper/build.gradle 변경에 따라 달라진다. JAR artifact의 expire_in은 7일이다. 현재 프로젝트의 최신 성공 artifact 유지 설정에 따라 최신본은 더 오래 보존될 수 있다. 테스트 소스가 없을 때 빌드 성공은 테스트 성공이 아니다. 테스트 소스가 있으면 PostgreSQL Testcontainers를 격리 rootless DinD/TLS로 실행하고 JUnit·HTML 보고서를 7일 보관한다. 테스트 실패 시 패키징은 실행하지 않는다. 앱 기동·배포 성공은 별도다.

## Runner 등록 상태 (2026-10-26)

GitLab CE 18.11.5 프로젝트에 전용 Runner **#2253 sai42-build**를 등록했다. 프로젝트 고정·태그 없는 작업 거부·15분 제한을 적용했다. Runner를 재개하고 infra 수동 빌드 1회에 성공했다. 현재 일시정지가 해제되어 이후 조건에 맞는 작업을 받을 수 있다.

| 설정 | 준비 방향 |
|---|---|
| 범위 | S15P31A509 프로젝트 전용, 다른 프로젝트에 공유하지 않음 |
| 이름/태그 | sai42-build / sai42-build |
| 태그 없는 작업 | 실행 안 함 |
| 동시성 | 전체/이 Runner 1개 |
| 실행기 | Docker executor, privileged=false |
| 작업 자원 | 최대 2 CPU·3GiB, Gradle heap 1GiB·worker 2 |
| 작업 네트워크 | 작업별 별도 네트워크, 운영 sai42-internal에 연결하지 않음 |
| 작업 볼륨 | 캐시만. host Docker socket·운영 디렉터리·비밀값 미전달 |
| 이미지 | CI에서 지정한 Java 21 이미지로 제한 |

`config.toml.example`은 token이 빈 검토용 예제다. 실제 config는 서버의 `/opt/sai42/runner/config/config.toml`에 root:root 0600, 상위 config 디렉터리는 0700으로 저장했다. 인증 토큰은 Git·채팅·빌드 로그에 넣지 않는다. 로컬 전송용 토큰·PEM 복사본은 정리한다.

관리 이미지는 공식 `gitlab/gitlab-runner:alpine-v18.11.4`의 digest를 `compose.yaml`에 고정했다. 서버와 같은 메이저/마이너의 공개 태그를 확인해 선택했다. 관리 프로세스에는 0.5 CPU·256MiB를 적용하며 작업 컨테이너의 2 CPU·3GiB 제한과 별개다. 공식 이미지가 `/home/gitlab-runner`에 익명 볼륨을 하나 생성한다. 호스트 bind는 config와 Docker socket 두 개뿐이다.

서버의 `/opt/sai42/runner/compose.yaml`은 이 예제와 같다. 관리 명령은 `sudo docker compose -f /opt/sai42/runner/compose.yaml ps`와 `... restart`를 사용한다. config를 출력하거나 토큰이 포함될 수 있는 verify/log 출력을 공유하지 않는다. 인증 연결·설정 확인과 Docker executor의 실제 JAR 빌드를 검증했다.

Runner 관리 프로세스는 Docker 작업 컨테이너를 만들기 위해 호스트 Docker 제어 권한을 가진다. 작업 컨테이너에는 그 소켓을 넘기지 않는다. 같은 EC2를 빌드와 서비스에 함께 쓰는 초기 구성의 한계는 남으므로 프로젝트 전용·동시성/자원 제한을 적용하고, 신뢰하지 않는 외부 기여의 작업을 자동 실행하지 않는다.

## 확인한 실행 결과와 다음 단계

- [파이프라인 #242265](https://lab.ssafy.com/s15-final/S15P31A509/-/pipelines/242265), [job #718277](https://lab.ssafy.com/s15-final/S15P31A509/-/jobs/718277): infra의 `ac8b4eefbd16c08dec35e9a73e7421ac8fe18120` 기준, 수동1회·재시도0회, Passed. job 1분36초, Gradle 빌드1분1초.
- 실제 체크아웃·공식 Java21 이미지·bootJar·로컬 캐시 저장·artifact 업로드(201) 성공. 첫 실행의 캐시 없음 경고는 정상이며 새 캐시를 생성했다. 후속 캐시 재사용은 아직 측정하지 않았다.
- [JAR 목록](https://lab.ssafy.com/s15-final/S15P31A509/-/jobs/718277/artifacts/browse/Backend_/sai42/build/libs/): `sai42-0.0.1-SNAPSHOT.jar`, 73,558,672바이트. 실제 다운로드 후 ZIP CRC·Boot launcher·앱 클래스·의존성 포함 확인. SHA256 `1990670986fc91a4b0e9935103aeea0b3f46bbce8ac6f3912d8eae826f5393a8`.
- 위 최초 패키징 이후 인프라 MR 및 조건부 테스트 CI가 backend에 병합됐다. 운영 배포는 BE 설정·지급 자원 연동을 확인한 뒤 진행한다.

위 JAR 다운로드 확인은 최초 패키징 기록이다. 최신 테스트 실행 결과는 상단의 2026-10-28 기록을 따른다. 문서만 변경하는 커밋은 자동 CI 대상이 아니며, 앱 기동·운영 DB/S3·배포 검증은 별도로 수행한다.
