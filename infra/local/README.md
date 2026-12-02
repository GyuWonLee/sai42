# 로컬 PostgreSQL·Redis

개발자 PC에서 사용하는 두 서비스다. Spring Boot는 IDE에서 별도로 실행한다. 운영 EC2 배포용 Compose와 RDS 설정은 별도로 준비한다.

## 버전과 접속

- PostgreSQL 16 계열 + pgvector 제공 프로젝트 이미지. Redis 7.4.11 Alpine 공식 이미지. 2026-10-26 조회한 멀티 아키텍처 manifest digest로 고정했다. Docker Desktop의 Linux containers 엔진이 필요하다.
- DB `127.0.0.1:5432`, Redis `127.0.0.1:6379`. 다른 PC로는 공개하지 않는다. 포트 충돌 시 `.env`의 포트를 변경한다. PostgreSQL 네트워크 접속은 SCRAM 비밀번호 인증을 사용한다. 컨테이너 안의 로컬 접속은 초기 이미지의 trust 규칙이 적용될 수 있으므로 비밀번호 거부 검증은 서비스 DNS `postgres`를 통해 수행한다.
- PostgreSQL 이미지에는 pgvector가 포함되며 새 DB 초기화 시 `vector` 확장을 생성한다. 실제 확장 버전은 아래 SQL로 확인한다. 지급 RDS와의 확장 버전 일치는 지급 후 확인한다.

## 실행

저장소 루트에서 PowerShell로 실행한다.

```powershell
Copy-Item infra/local/.env.example infra/local/.env
# infra/local/.env를 열어 DB_PASSWORD와 REDIS_PASSWORD에 서로 다른 로컬 전용 값을 지정한다.
docker compose --env-file infra/local/.env -f infra/local/compose.yaml config --quiet
docker compose --env-file infra/local/.env -f infra/local/compose.yaml up -d --wait --wait-timeout 120
docker compose --env-file infra/local/.env -f infra/local/compose.yaml ps
```

기존 `.env`가 있으면 복사해 덮어쓰지 않는다. 비밀번호가 비어 있으면 Compose가 시작 전에 실패한다. `.env`는 Git에서 제외된다. `docker compose config`를 `--quiet` 없이 실행하거나 `docker inspect`를 공유하면 비밀값이 출력될 수 있다.

## 백엔드 연결 계약

아래 이름은 인프라 제안이며 BE1의 최종 환경변수 계약과 대조 후 맞춘다. 현재 앱 설정을 자동으로 변경하거나 DB 연결을 구현하지 않는다.

| 변수 | 로컬 값·의미 |
|---|---|
| DB_HOST / DB_PORT | 127.0.0.1 / 5432 |
| DB_NAME | sai42 |
| DB_USERNAME / DB_PASSWORD | .env의 로컬 DB 계정·비밀번호 |
| REDIS_HOST / REDIS_PORT / REDIS_PASSWORD | .env의 Redis 접속정보 |

JDBC URL은 `jdbc:postgresql://127.0.0.1:5432/sai42` 형식이다. 포트·DB 이름을 바꾸면 해당 값도 맞춘다. 앱을 컨테이너로 옮기면 localhost 대신 서비스 이름을 사용하는 별도 배포 설정이 필요하다.

DB_USERNAME은 개발 DB 초기화 계정이므로 로컬에서는 superuser다. 운영은 관리·Flyway·앱 계정을 분리한다. 업무 테이블과 Flyway 이력은 BE1 마이그레이션으로 생성하고 이 Compose에 복제하지 않는다. Flyway·Spring 연동 성공은 별도 확인 대상이다.

## 동작 확인

```powershell
docker compose --env-file infra/local/.env -f infra/local/compose.yaml exec redis sh -ec 'export REDISCLI_AUTH="$REDIS_PASSWORD"; redis-cli ping; redis-cli CONFIG GET maxmemory maxmemory-policy'
```

PostgreSQL은 아래 대화형 방식으로 확인한다.

```powershell
docker compose --env-file infra/local/.env -f infra/local/compose.yaml exec postgres sh
```

컨테이너 셸 안에서:

```sh
psql -U "$POSTGRES_USER" -d "$POSTGRES_DB"
```

psql 안에서:

```sql
SELECT version();
SELECT extversion FROM pg_extension WHERE extname = 'vector';
SELECT '[1,2,3]'::vector <-> '[1,2,4]'::vector;
```

Redis는 인증 없이 `PING`하면 `NOAUTH`여야 한다. 키 TTL은 서비스가 키 용도별로 설정해야 한다. `noeviction`은 만료를 막지 않으며 메모리 상한에 도달하면 새 쓰기가 실패한다. BE는 해당 오류를 처리해야 한다.

## 데이터와 자원

- PostgreSQL·Redis는 서로 다른 named volume을 사용한다. `down`은 컨테이너·네트워크만 정리하고 데이터를 유지한다. 기존 자료를 보존하려면 볼륨 삭제 옵션을 사용하지 않는다.
- PostgreSQL 초기화 계정·DB 이름·비밀번호·확장 초기화는 빈 볼륨에서만 적용된다. 기존 볼륨에 대해 `.env`만 바꿔도 DB 계정은 자동 변경되지 않는다.
- Redis는 AOF everysec로 기록한다. 정상 재시작 시 보존을 기대하되 장애 시 마지막 약 1초의 쓰기가 손실될 수 있다. 인증용 데이터의 운영 재시작 정책은 BE1과 별도로 합의한다.
- 개발 기본 상한은 PostgreSQL 1 CPU/1GiB, Redis 0.5 CPU/512MiB이며 Redis 데이터 상한은 256MiB다. 운영 용량 산정이나 부하 검증 결과가 아니다.
- 로그는 서비스당 파일 10MB, 최대 3개로 제한한다.

```powershell
docker compose --env-file infra/local/.env -f infra/local/compose.yaml down
```

## 확인한 검증 범위

2026-10-26 Docker Linux 엔진 29.6.2 / Compose v5.3.1에서 격리된 임시 프로젝트로 검증했다. 실제 버전은 PostgreSQL 16.15, pgvector 0.8.7, Redis 7.4.11이다.

- 정적 검사 15개: Compose 파싱, 필수 비밀번호 누락 차단, SCRAM 설정, localhost 바인딩, 이미지 digest, healthcheck, 분리 볼륨·자원 상한·파일 마운트, Redis 정책, 비밀파일 제외 등.
- 실행 검사 25개: 정상 기동, PostgreSQL 네트워크 비밀번호 인증·잘못된 비밀번호 거부, 공개 포트 PostgreSQL 프로토콜, vector 거리 계산, Redis 인증·무인증/잘못된 비밀번호 거부·TTL 만료·메모리 초과 쓰기 거부·기존 키 보존, 컨테이너 재생성 후 DB/Redis 데이터·TTL 보존, 검증 자원 정리·기존 자원 보존 등.
- 검증용 컨테이너와 신규 볼륨은 정리했다. 실행 명령은 위 안내를 따라 각자 로컬 `.env`를 준비한 뒤 사용한다.

Spring/Flyway 연동, Windows/macOS의 다른 Docker 버전, ARM 실행, 운영 EC2·RDS·부하·추천 품질은 이번 검증에 포함되지 않았다. 초기 실행 실패 시 factory reset이나 기존 볼륨 삭제를 먼저 하지 않는다.

참고: [pgvector Docker 안내](https://github.com/pgvector/pgvector#docker), [Redis 메모리 정책](https://redis.io/docs/latest/develop/reference/eviction/), [PostgreSQL 이미지 초기화 규칙](https://hub.docker.com/_/postgres).
