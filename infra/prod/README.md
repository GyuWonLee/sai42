# 운영 초기 배포 구성

기존 Runner와 별도의 `sai42-prod` Compose 프로젝트다. backend는 localhost8080에만 바인딩하고 Redis는 포트를 게시하지 않는다. 공개 HTTPS는 호스트 Nginx가 처리한다(`nginx.conf`).

고정 커밋으로 프로젝트 Dockerfile의 build target과 runtime target을 각각 빌드하고, 비밀값 없는 `.env`에 `BUILD_IMAGE`, `BACKEND_IMAGE` 이미지 태그를 지정한다. source archive·이미지 revision·실행 결과는 배포 기록으로 보존한다.

사전 생성할 보호 파일은 `/opt/sai42/shared/secrets/runtime067/` 아래 backend.env, migration.env, s3.env, redis.env, redis.conf다. 이 디렉터리는 root0700, env파일은 root0600, redis.conf는 컨테이너 redis 사용자999가 읽을 수 있도록 owner999/mode0400으로 관리한다. 실제 값은 이 저장소·명령행·이미지·빌드 로그에 넣지 않는다. RDS 공식 CA는 `/opt/sai42/shared/certs/rds-067.pem`에 둔다.

- backend.env: 앱 DB 계정, `SPRING_DATASOURCE_URL`의 verify-full/CA경로, JWT_SECRET, REDIS_PASSWORD, S3_BUCKET, AWS 전용 키. DDL 계정 비밀번호는 제외한다.
- migration.env: `PG_JDBC_URL`, `FLYWAY_PASSWORD`, 앱 권한 검증용 `DB_PASSWORD`. 일회성 migrator 컨테이너에서만 사용한다.
- s3.env: `S3_BUCKET`, `AWS_REGION`, S3 전용 키. 일회성 Java S3 검사에서만 사용한다.
- redis.env: `REDIS_PASSWORD`(healthcheck용). redis.conf의 requirepass에도 같은 값을 사용한다.

`migrate`는 Flyway validate/migrate 후 업무 객체의 명시 GRANT와 앱 권한 분리를 검사한다. BE3 미활성 객체(테이블·뷰·함수 목록은 `after-migration-grants.sql`과 `Migrate.java`에 동일하게 둔다)는 grant 대상에서 빼고 앱 역할 접근이 닫혀 있는지 검사하며, 두 목록이 다르면 migrate가 중단된다. BE3 2차 활성화는 운영 절차(`sp_configure_be3_runtime_role` 등)로만 한다. 기존 업무 객체가 있는데 Flyway 이력이 없으면 중단한다. Flyway clean/baseline/out-of-order는 비활성이다. 앱 runtime은 `SPRING_FLYWAY_ENABLED=false`로 기동한다. 매 후속 migration에도 이 grant 단계가 필요하다. BE2 함수 전용 쓰기 객체(`entity_evidence`, 파싱 저장 4개 테이블, `evidence_span`; 목록은 두 파일에 동일)는 공통 grant 뒤 `fn_be2_restrict_entity_evidence_privileges('sai42_app')`·`fn_be2_restrict_parse_privileges('sai42_app')`로 직접 쓰기를 다시 닫는다. `Migrate`는 앱 역할이 이 객체를 조회만 하고 BE2 저장 함수 실행만 되는지, `document`는 `extraction_status` 밖의 칸만 갱신되는지 검사한다. 약관 버전(`policy_document_versions`, 마이그레이션으로만 추가)은 앱이 조회만, 동의 이력(`user_consent_events`, 추가 전용)은 조회·추가만 하도록 공통 grant 뒤 REVOKE로 다시 닫고(목록은 두 파일에 동일), `Migrate`가 그 권한을 검사한다.

`s3-smoke`는 빌드된 Java 저장소 구현으로 세 영역의 새 무작위 파일만 저장·조회·삭제하고, 덮어쓰기 거부·서명 GET 실접속·소속서류 서명 거부를 검사한다. 검사 파일은 finally에서 정리한다. 서명 URL 원문은 출력하지 않는다.

순서는 compose config 검사 → 고정 소스 이미지 빌드 → `run --rm migrate` → `run --rm s3-smoke` → `up -d redis backend` → localhost readiness UP 및 운영 보안/비특권·읽기전용/포트 검사다. 실패해도 DB migration을 역실행하지 않으며, 기존 서버/Runner/UFW를 보존한다.

초기 검증 시 `SAI42_SCHEDULING_ENABLED=false`를 사용해 외부 연동 준비 전 자동 업무 실행을 막는다. 운영 작업 활성화와 실제 FE 출처·AI/API/메일 연결은 별도 확인 후 적용한다. 이 구성의 내부 readiness 성공을 공개 서비스·자동 CD 전체 완료로 표시하지 않는다.

## GitLab 자동 배포

`backend` 보호 브랜치의 push/web 파이프라인에서 `SAI42_CD_ENABLED=true`일 때만 deploy_backend를 실행한다. MR은 테스트·패키징만 실행한다. 테스트·배포 설정 검증 성공 후 package_backend의 JAR 하나를 SHA256 manifest와 함께 전송한다. CI 컨테이너는 서버 Docker socket이나 DB/AWS 키를 받지 않는다.

- `SAI42_DEPLOY_KEY`: GitLab CI/CD 변수, File 형식, Protected, 환경 production, 변수 확장 끔. 서버의 전용 공개키에 대응하는 개인키이며 Git/문서에 넣지 않는다.
- `SAI42_CD_ENABLED`: 값 true, Protected, 환경 범위 `*`. job 생성 조건에서 읽으므로 production으로 한정하지 않는다.
- `backend`는 보호 브랜치여야 한다. 배포 키를 비보호 MR/브랜치에 제공하지 않는다.

서버 `/usr/local/libexec/sai42-cd-receive`는 고정된 root 소유 controller다. 전용 sai42-deploy SSH 키는 해당 명령만 실행하며 포트 포워딩/대화형 쉘을 허용하지 않는다. `ci_known_hosts`에 고정한 서버 키와 대조한다. 서버 운영 파일은 `/opt/sai42/shared/config/cd-v1`에서 복사하므로 이 저장소의 controller/Compose 수정은 서버 설치에도 별도로 반영해야 한다.

수신 controller는 manifest/JAR 크기·해시·경로를 검증하고, 불변 release를 만든 뒤 migrate/GRANT → S3 실제 검사 → backend 교체 → readiness를 확인한다. 상태는 `/opt/sai42/state/current.json`, 개별 결과/보호 로그는 release 안에 보존한다. 교체 후 실패하면 이전 앱 release 복구를 시도하고 DB migration은 역실행하지 않는다. 비호환 schema 변경은 별도 배포 계획이 필요하다.

2026-10-28 현재 버전의 제한 SSH 전송·재배포·readiness와 입력 검증10개는 성공했다. GitLab 실제 CD 성공 여부는 해당 파이프라인의 deploy_backend 결과로 확인한다.


### BE3 활성 권한의 재배포 승인 기준

기존 트래픽과 워커를 권한 회수 전에 정지·배출한다. 그 뒤 공통 grants와 미활성 검사를 수행하고, 승인된 활성 릴리스에 한해 소유자가 일반 업무 권한과 원장 권한을 각각 재적용한다. 실제 LOGIN으로 허용·거절과 PUBLIC·상속·열 ACL을 검사한 뒤 트래픽과 워커를 개방한다.

중간 실패 시 트래픽을 자동 개방하지 않는다. 롤백에서도 복구 대상 릴리스의 권한 계약을 같은 방식으로 검사한다. 서버 설치본, 실행자와 원장의 단계별 바이트 상한은 운영 활성화 전에 확정한다.
