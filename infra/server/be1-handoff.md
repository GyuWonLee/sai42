# BE1 개발·운영 연동 기준

2026-10-26 BE1 회신을 사용자가 전달한 합의 기준. 기본 CI 구성은 backend에 병합했다. 아래 59 후속 설정은 아직 완료/기동 검증한 코드가 아니다.

## 지금 사용할 수 있는 환경

- 로컬 PostgreSQL16(검증16.15)/pgvector0.8.7·Redis7.4.11: [Compose 실행 안내](../local/README.md). 비밀번호는 각자 설정하고 Git에서 제외한다.
- Java21 Dockerfile과 JAR 빌드 CI: [실행 결과](../ci/README.md). EC2에는 Docker·Runner·전용 경로/네트워크가 준비됐다.
- RDS·S3는 미지급. 앱·운영 DB·프록시는 아직 미배포. 개인 AWS 자원을 선생성하지 않는다.

## BE1과 확정한 계약

| 항목 | 확정 내용·반영 시점 |
|---|---|
| 기준 브랜치 | 운영 설정 사용 승인. BE1 완료 후10/28 backend 병합 예정 |
| 프로필 | 운영 컨테이너에 SPRING_PROFILES_ACTIVE=prod 필수. 기본 프로필에 의존하지 않음 |
| DB | BE1이 DB_HOST·DB_PORT·DB_NAME·DB_USERNAME·DB_PASSWORD로59에서 맞춤. 이전 DB_URL 계약은 최종안이 아님 |
| Redis | REDIS_HOST·REDIS_PORT·REDIS_PASSWORD. 운영은 외부 포트 없이 BE만 접근·noeviction·인증·자원 상한 적용 |
| Flyway | 59에 공통 migration 포함 예정. 앱 시작 시 실행, prod out-of-order=false |
| 계정 | FLYWAY_USERNAME/FLYWAY_PASSWORD는 DDL 소유 계정, DB_USERNAME/DB_PASSWORD는 앱 DML 계정. 비어 있으면 DB 계정 재사용은 로컬용. 운영은 두 계정 모두 명시 |
| 권한 | 실제 객체 생성 Flyway 역할에 ALTER DEFAULT PRIVILEGES 설정. [권한 준비안](db-privileges.md) 참조. RDS 지급 후 실제 역할/스키마로 적용·검증 |
| 상태 확인 | 8080의 GET /actuator/health/liveness는 재시작 판정, /actuator/health/readiness는 배포 성공 판정. 인증 없음·상세 숨김을 BE1이 제공 |
| 파일 저장소 | FILE_STORAGE_LOCAL_ROOT·FILE_SIGNING_SECRET은 local 전용 임시안. S3 지급 후 BE1이 버킷/리전/엔드포인트·구현 추가, 인증은 가능하면 IAM 역할 |
| 그 외 변수 | 59 최종 .env.example의 JWT_SECRET·CORS_ALLOWED_ORIGINS·GMS_*·AI_SERVICE_*·MAIL_*·공공API4종 사용. 와일드카드를 실제 변수명으로 만들지 않고 최종 파일 대조 |

## 59 병합 후 테스트 CI

현재 CI는 bootJar만 실행한다. 59의 Testcontainers PostgreSQL 통합 테스트가 병합되면 test 성공 후 패키징하도록 연결하고 JUnit 결과를 보존한다. Docker 없이 테스트를 건너뛰거나 실패를 허용해 성공 처리하지 않는다.

현재 Runner 관리 컨테이너만 host Docker socket을 사용하며 job에는 전달하지 않는다. Testcontainers는 job에서도 Docker API가 필요하므로 현재 구성에 test 명령만 더하면 충분하지 않다. 공식 DinD 방식을 기준으로 job별 Docker 서비스·연결/정리·자원 상한을 검증한 후 적용한다. job 전체 privileged 전환·호스트 socket 공유는 이번에 적용하지 않는다. rootless DinD도 서비스 권한 설정이 필요할 수 있으며 검증 없이 안전하다고 간주하지 않는다.

참고: [Testcontainers GitLab CI](https://java.testcontainers.org/supported_docker_environment/continuous_integration/gitlab_ci/), [GitLab 제한된 rootless DinD](https://docs.gitlab.com/runner/executors/docker/#use-rootless-docker-in-docker-with-restricted-privileged-mode).

## 배포 시 함께 맞출 사항

- 지급 RDS의 비공개 EC2 연결·PostgreSQL16/필요 확장·TLS/CA·백업/종료 권한 확인. SSH 권한만으로 VPC/SG 편집이나 IAM 역할 사용 가능 여부를 가정하지 않는다.
- FE 도메인과 CORS_ALLOWED_ORIGINS·쿠키/SameSite·프록시가 신뢰하는 IP 헤더를 맞춘다. 실제 FastAPI 실행 명령/포트·필수 변수는 별도 확인한다.
- S3의 company-documents·notice-attachments·affiliation-documents 논리 영역과 접근 제한·즉시 삭제·짧은 읽기 서명 URL을 BE 구현과 대조한다.
- 비밀값은 키 이름만 예제로 공유하고 실제 값은 승인된 비공개 경로로 받아 서버0600 파일에서 주입한다. Git/이미지/CI artifact에 넣지 않는다.
- BE1 설정과 지급 자원이 준비되면 운영 Compose·수동 기동/health·DB 권한을 검증한 뒤 배포 CI를 연결한다. Docker의 unhealthy 상태만으로 재시작되는 것은 아니므로 실제 재시작 담당을 배포 시 구성한다.
