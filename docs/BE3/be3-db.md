# BE3 DB 생성 SQL 및 검증

작성일·보완일: 2026-10-26. BE3 물리 스키마·뷰·무결성·게시/무효화 SQL을 작성했다.

기준은 `docs/사이42_통합ERD_최종v4.md`, `docs/사이42_API명세서_2026-10-26.md`,
`docs/사이42_기능명세서_2026-10-26.md`다.
합의 요청서의 제안은 합의 완료로 취급하지 않는다.

## 작성 범위

| ERD | 테이블 | 컬럼 수 |
|---|---|---:|
| 101 | company_opportunity_analyses | 39 |
| 102 | eligibility_results | 12 |
| 103 | requirement_results | 9 |
| 104 | evaluation_preparation_results | 9 |
| 105 | analysis_evidence_links | 10 |
| 111 | analysis_jobs | 25 |
| 112 | analysis_filter_results | 9 |
| 113 | current_recommendations | 14 |
| 114 | recommendation_changes | 12 |
| 135 | analysis_job_items | 17 |
| 136 | analysis_job_dispatches | 13 |
| 137 | analysis_invalidations | 11 |
| 합계 | 12개 | 180 |

SQL 위치: `Backend_/sai42/src/main/resources/db/be3/`

1. `01_create_be3_tables.sql`: DOMAIN/검증 함수 선행 조건 검사, 컬럼·PK·UNIQUE·CHECK·인덱스.
2. `02_add_be3_internal_foreign_keys.sql`: BE3 내부 FK 17개. 명시 REFERENCES 16개에
   101→135의 `(analysis_job_item_id, analysis_job_id)` 일치 복합 FK 1개를 포함한다.
3. `03_add_be3_external_foreign_keys.sql`: BE1·BE2 테이블을 참조하는 FK 17개.
4. `04_create_be3_views.sql`: 현재 추천, 변경 비교, 분석 식별 뷰 3개.
5. `05_create_be3_integrity_functions.sql`: 불변성·소속/버전/근거 범위·작업 상태·JSON 참조 검사 함수와 advisory lock.
6. `06_install_be3_integrity_triggers.sql`: 위 무결성을 강제하는 트리거 24개.
7. `07_create_be3_publication_workflows.sql`: 상위 공고 체인 잠금, 분석 최종화·게시·교체와 품질 차단 함수.
8. `08_create_be3_invalidation_workflow.sql`: 4종 대상 역추적, 요청 ID 멱등 처리, 원장·분석·추천의 원자적 무효화.
9. `09_create_be3_reanalysis_acceptance.sql`: ERD 5장 `sp_accept_reanalysis_request`. 136 dispatch 멱등(DUPLICATE),
   같은 문맥·rules의 선후 비교(STALE_IGNORED), QUEUED 작업 병합(MERGED), 신규 작업(CREATED), basis 잠금 아래
   request_sequence MAX+1 발급, MODIFIED 접수 시 CURRENT→REVIEW_REQUIRED 전이, 대상 0건 PUBLIC_ONLY 작업의 결과 없는 성공 처리.
10. `10_create_be3_runtime_grant_installer.sql`: 검토된 비소유자 실행 역할에 BE3 권한을 설정하는 소유자 전용 함수.
    111·135 INSERT는 부여하지 않고 접수 함수 EXECUTE로 대체한다.

ERD 재대조(2026-10-26 2차)에서 반영한 수정: `v_analysis_identity`는 ERD 4.8대로 `security_invoker` 없이
소유자 권한으로 실행하는 트리거 보조 뷰로 되돌렸다. B-1의 "활성 관리자 후보"는 ERD 140 `ix_members_candidate`와
API 4.1(반려 후보도 `ADMIN_CANDIDATE` 유지·재신청 가능)에 맞춰 `company_role = ADMIN_CANDIDATE AND ended_at IS NULL AND
계정 ACTIVE`로 통일했다(`fn_be3_has_active_admin_candidate`). 기존 구현은 `connection_status`가
AFFILIATION_REQUIRED/IN_PROGRESS인 후보만 인정해 반려 후보 기업의 공개 분석을 막았다. 이 정의는 BE1과 확인이 필요하다.
136 dispatch 범위 검사는 기업 요청이 공고 fan-out 작업(111.company_id NULL)에 STALE_IGNORED로 매핑되는 경우를 허용하도록
해당 기업 항목의 존재로 검사한다.

PK는 앱에서 발급하는 UUID이며 임의 기본값을 추가하지 않았다. FK는 전부
`ON DELETE RESTRICT ON UPDATE RESTRICT`이며, 존재하지 않는 참조 대상을 조용히 생략하지 않는다.
컬럼명·순서·타입·NULL 허용 여부는 ERD 12개 표와 대조했다.

DB 객체 수는 PK 12개, UNIQUE 제약 12개, 부분 UNIQUE 인덱스 3개,
일반 인덱스 30개로 전체 인덱스 57개다. 테이블 CHECK 87개, FK 34개다.
DOMAIN CHECK는 테이블 CHECK 집계와 별개다.
ERD의 `ix_coa_sort_basis`는 명시적으로 **정렬 정책 확정 후의 예시**이므로 생성하지 않았다.

공통 JSON 검증 함수의 반환값이 SQL NULL일 때 CHECK가 통과하지 않도록 `IS TRUE` 또는
기존 `COALESCE(..., false)`를 사용했다. 선택 JSON 컬럼의 SQL NULL은 허용하되 JSON null은 거절한다.

## 실제 적용 전 선행 조건

**현재 SQL은 `db/migration` 바깥의 적용 대기 초안이다. 자동 Flyway 실행·운영 적용 대상으로 등록하지 않았다.**

### 1. 상태 사전

ERD에 허용값이 없는 활성 기능 DOMAIN 세 종류가 있다.

| DOMAIN | 상태 |
|---|---|
| d_evaluation_preparation_results_preparation_status | 사용자가 미정이라고 확인 |
| d_analysis_evidence_links_evidence_role | 문서에 허용값 없음 |
| d_analysis_filter_results_application_status | 문서에 허용값 없음 |

실제 SQL은 이 DOMAIN을 임의로 만들거나 text로 우회하지 않고, 없으면 테이블 생성 전에 오류를 낸다.
나머지 공통 DOMAIN을 포함한 필요 목록 21종은 `01` 파일의 선행 조건에 명시했다.
확정된 공통 DOMAIN은 공통 담당자가 먼저 제공해야 한다.

### 2. JSON 검증 함수

다음 계약의 실제 구현이 필요하다. 이번 BE3 SQL은 공통 함수를 중복 생성하지 않는다.

- `fn_check_application_context_json(jsonb)`
- `fn_check_quality_decision_json(jsonb, boolean DEFAULT false)` — 인자 이름 `require_final`
- `fn_check_result_summary_json(jsonb)`

ERD가 요구하는 실제 내부 JSON 구조를 검증해야 한다. 객체 타입만 검사하는 테스트 대역으로
공통 함수 구현을 대체하거나 검증 완료로 판단하면 안 된다.

### 3. 외부 참조 대상

`companies`, `company_profile_revisions`, `company_profile_revision_evidence`,
`opportunity`, `opportunity_revision`, `processing_run`, `eligibility_rule`,
`requirement`, `evaluation_criterion`의 실제 스키마·참조 대상 키가 먼저 생성되어야 한다.

기초 스키마 테스트는 ID만 있는 대역을, 별도 워크플로 테스트 DB는 ERD에 있는 실제 컬럼명의 부분 스키마를 쓴다.
후자에는 users·company_members·company_evidence·user_supplements·company_documents·문서 추출/검수 경로·api_call과
BE2/공통 소유의 `v_operational_readiness`, `fn_quality_policy` 대역도 있다.
실제 소유 모듈의 전체 마이그레이션·품질 정책·권한까지 검증한 결과는 아니다.

### 4. 동작 규칙 및 배포 게이트

ERD 5.4에 따라 서비스 이전 합의가 완료되지 않은 트리거·프로시저 요구사항은 유지된다.
추가 구현으로 분석/자식 불변성, 기업·공고·dataBasis 일치, 작업 전이·집계,
게시·교체·이력의 원자성, 근거 역추적 무효화·멱등 처리, 후보 재검사,
보호된 쓰기 경로와 DB 역할 권한 설치, 관련 뷰를 반영했다.
세션 GUC 플래그로 보호 경로를 우회하지 않으며, 일반 실행 역할은 마이그레이션 소유자나 소유자 역할의 구성원이면 안 된다.

전체 누락 점검·구현 대응과 잔여 의존성은 [BE3 DB 점검표](be3-db-gap-audit.md)에 정리했다.
재분석 접수 원장 `sp_accept_reanalysis_request`는 구현했다. 다만 접수 대상(기업×공고) 전개와 ERD 111 문맥 정규화
v1 해시 계산은 BE3 서비스가 입력으로 넘기며, 함수는 같은 해시·다른 본문을 병합·비교하지 않고 거절한다.
공통 문맥 정규화 사전, 실제 JSON 검증 함수·미정 사전, 다른 담당 품질 정책과 전체 통합은 아직 완료되지 않았다.
보호 테이블에 직접 쓰기 권한을 열어 접수/무효화를 우회하지 않는다.

위 미정 계약과 잔여 동작·실제 소유 모듈 통합 검증 후 Flyway 버전 파일로 편입한다.
파일명은 합의 요청서의 `V{yyyyMMddHHmm}_03__{내용}.sql` 제안과 병합 시점 최신 번호를 확인한다.
FK는 ERD 6.1처럼 전체 대상 테이블·참조 키 생성 후 후단 마이그레이션으로 등록한다.
이미 병합·적용된 마이그레이션을 수정하지 않는다.

## 실행 및 검증

실제 사전·함수·외부 테이블이 준비된 **신규 검증 DB**에서 실행할 때는 오류 시 중단하고
해당 파일의 변경을 모두 롤백하도록 `-v ON_ERROR_STOP=1 -1` 옵션을 사용한다.

```powershell
psql -X -v ON_ERROR_STOP=1 -1 -f Backend_/sai42/src/main/resources/db/be3/01_create_be3_tables.sql
psql -X -v ON_ERROR_STOP=1 -1 -f Backend_/sai42/src/main/resources/db/be3/02_add_be3_internal_foreign_keys.sql
psql -X -v ON_ERROR_STOP=1 -1 -f Backend_/sai42/src/main/resources/db/be3/03_add_be3_external_foreign_keys.sql
```

이후 실제 소유 모듈의 뷰·품질 함수·의존 컬럼이 준비된 상태에서 `04`~`10` 파일도 같은 옵션으로 번호순 적용한다.
보호 함수는 `CALL` 프로시저가 아닌 **반환값이 있는 SQL 함수**로 구현했다.
승인된 실행 역할의 이름으로 마이그레이션 소유자가 `SELECT sp_configure_be3_runtime_role('역할명');`를 실행한다.
역할을 자동 생성하거나 인증 정보를 저장하지 않는다. BE1/BE2 소유 테이블 읽기 권한은 각 소유자가 제공한다.

BE 서비스는 `SELECT * FROM sp_accept_reanalysis_request(dispatchRequestId,producer,companyId,dataBasis,trigger,changeType,
changedResourceType,changedResourceId,changedResourceVersion,sourceProfileVersion,sourceNoticeVersionNo,
applicationContextJson,applicationContextHash,rulesVersion,requestedAt,requestPayloadJson,newJobId,targetsJson);`로
재분석 요청을 접수한다. `targetsJson`은 `[{itemId, companyId, opportunityId, targetNoticeVersionNo, targetProfileVersion}]`이며
반환값은 `(accepted_job_id, accepted_job_status, accepted_disposition)`이다. ON_DEMAND_REQUESTED·SCHEDULED_DAILY_REFRESH는
dispatchRequestId·producer 없이 호출한다. BE3 접수는 outbox 선점 트랜잭션 밖의 BE3 별도 트랜잭션에서 커밋한다.
`SELECT sp_finalize_analysis(analysisId,pointerId,changeId,eventKey);`로 게시하고,
`SELECT sp_invalidate_analyses(id,reason,targetType,targetId,companyId,producer,occurredAt,dataBasis);`로 무효화한다.
UUID는 앱이 발급한다. 세 함수는 자체 COMMIT 없이 호출자의 트랜잭션에서 동작한다.
무효화는 **원 변경의 행 잠금을 잡기 전에 먼저 호출**하고 같은 트랜잭션에서 삭제/권한 회수/취소를 수행한다.
원 변경이 실패하면 무효화도 롤백된다. 호출 전 사용자 권한 검사는 BE1·BE2·BE3 서비스가 담당한다.

연결 DB는 개발자가 명시적으로 선택한다. 이 SQL에 운영 접속 정보나 파괴적 초기화 명령은 없다.

재현 가능한 독립 검증은 저장소 루트에서 다음으로 실행한다.

```powershell
python Backend_/sai42/scripts/verify_be3_schema.py
```

Python이 설치되지 않은 PC에서는 `uv run --no-project --python 3.13 python -I Backend_/sai42/scripts/verify_be3_schema.py`로 실행한다.
Python 3 표준 라이브러리, 실행 중인 Docker, 로컬 `postgres:17` 이미지가 필요하다.
스크립트는 `--pull=never`, `--network=none`, 호스트 포트·볼륨 없이 일회용 컨테이너를 생성하며
검증 후 제거한다. 기존 DB/컨테이너/볼륨은 변경하지 않는다.
태그가 가리키는 실제 이미지 ID와 PostgreSQL 버전을 결과에 기록한다.

테스트 파일:

- `src/test/resources/db/be3/owner_contract_fixtures.sql`: 공통 DOMAIN·함수·다른 담당 테이블 대역.
  미정 DOMAIN에는 `TEST_ONLY`만 허용하며, 실제 상태값 제안이 아니다.
- `src/test/resources/db/be3/schema_contract_tests.sql`: 정상 삽입, 제약 거절, 100개 기업 전개 검증.
- `src/test/resources/db/be3/owner_workflow_fixtures.sql`: 뷰·트리거에 필요한 소유 모듈 컬럼/품질 정책 대역.
- `src/test/resources/db/be3/workflow_contract_tests.sql`: 실제 BE3 뷰·무결성·원자 게시/무효화·재분석 접수(4종 disposition,
  해시 충돌 거절, MODIFIED 전이, 빈 PUBLIC_ONLY 작업, fan-out 매핑)·DB 역할 검증.
- `scripts/verify_be3_schema.py`: 선행 조건 오류, 적용·롤백, ERD와 시스템 카탈로그 대조,
  두 세션의 최초 포인터 UNIQUE 충돌·동시 게시 교체·동시 무효화 ID 재요청·게시/품질 차단 경합,
  정리·결과 기록. 기초 스키마와 워크플로를 별도의 검증 DB에서 시험한다.

`Backend_/sai42/.gitignore`는 현재 `scripts/`와 `src/test/`를 로컬 파일로 제외한다. 합의 요청서 15번(테스트 커밋·CI 필수)이
확정되면 제외를 해제하고 테스트 SQL·검증 스크립트를 함께 커밋한다.

검증 결과: `docs/BE3/be3-db-validation.json`.
PostgreSQL **17.11**에서 기초 동작 검사 **215개**와 워크플로 검사 **108개**,
컬럼 대조·FK 34개 VALIDATE 상태, 사전/함수 누락 거절, 외부 FK 중간 실패 시 전체 롤백,
동시 최초 포인터 생성 중 하나의 `23505` 거절, 게시 교체·무효화 멱등 경합·품질 차단을 검증한다.
추가 검사 개수·성공 여부·현재 SQL 해시·컨테이너 정리 여부는 JSON 결과를 기준으로 확인한다.

결과 상태는 `PASS_WITH_TEST_CONTRACTS`다. **실제 공통 계약이나 전체 서비스가 검증됐다는 뜻은 아니다.**

## 재분석 접수 보완 — 2026-10-26

- 같은 dispatch ID의 중복 판정은 메타데이터뿐 아니라 저장한 원문 `request_payload_json` 전체도 비교한다.
  같은 ID/다른 본문은 23514 오류이며 서비스에서 409로 변환한다.
- 같은 대기 항목에 더 최신 버전이 병합되면 item ID를 보존하고 공고/프로필 스냅샷을 각각 더 최신 값으로 갱신한다.
  basis 잠금 아래 새 `request_sequence`도 발급한다. 같은 버전이면 불필요하게 순서를 증가시키지 않는다.
- 갱신은 부모/항목이 모두 QUEUED이며 아직 분석 입력이 없을 때 신뢰된 접수 경로에만 허용한다.
  PROCESSING 이후에는 스냅샷을 변경하지 않는다.
- 분석 입력은 부모 작업과 항목을 PROCESSING으로 선점한 뒤 생성하며, 알려진 항목 스냅샷의 버전과 일치해야 한다.
- target 스냅샷은 변경을 유발한 sourceVersions보다 오래될 수 없다. PUBLIC_ONLY의 대상 없는 성공 처리는 유지한다.
- 온디맨드 요청은 companyId가 있는 COMPANY_SHARED만 허용한다. 필수 문맥/해시/규칙/일시도 접수 전에 검증한다.

회귀 테스트에서 본문 변경을 DUPLICATE로 허용하던 기존 실패를 먼저 재현한 뒤 수정했다.
동시 접수의 최신 버전 보존·같은 dispatch ID 중복 처리를 두 세션으로 추가 검증했다.
검증 결과에는 API·기능·ERD·Git 문서의 SHA-256도 기록한다.
현재 Git의 로컬 테스트/검증 스크립트 제외 정책은 유지했다. 이 파일들은 작업 폴더에 있지만 Git 추적 대상은 아니다.
