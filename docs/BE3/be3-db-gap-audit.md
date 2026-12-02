# BE3 DB 누락 점검 및 구현 대응

점검일: 2026-10-26. 기준: API/기능명세 2026-10-26, ERD 최종 v4 101~105·111~114·135~137 및 4·5·6.1장.
점검 당시 ERD 5.4에 따라 서비스 이전은 제안 단계로 기록했다.
SQL은 아직 `src/main/resources/db/be3`의 적용 대기 코드이며 운영·자동 Flyway 배포 완료가 아니다.

## 1. 이번에 추가한 DB 객체

| 항목 | 구현 위치 | 확인한 동작 |
|---|---|---|
| 현재 추천 뷰 | 04, v_current_recommendation_detail | 품질 허용·게시 상태·근거 범위·품질 전이 번호·유효기간을 다시 검사. `WHERE is_exposable`로 조회 |
| 변경 이력 뷰 | 04, v_recommendation_change_detail | 최초/교체 전후 그룹·자격·과업 적합성·프로필/공고 버전 |
| 분석 식별 뷰 | 04, v_analysis_identity | 분석의 기업·공고·근거 범위·최종 품질 전이. ERD 4.8대로 소유자 권한 뷰(security_invoker 없음) |
| 확정 분석·결과 불변성 | 05·06 | 성공 분석의 원입력/결과와 자식 5종 쓰기 거절. 운영 게시/유효성 메타데이터만 허용 |
| 고정 입력 | 05·06 | 분석 생성 뒤 입력·대상·문맥·버전·비교 키 변경 금지 |
| 소속·버전·근거 범위 | 05·06 | 분석-프로필-작업-항목, 항목별 결과-공고 버전, 근거-프로필/분석, 포인터/이력의 일치 |
| 작업 상태 전이·집계 | 05·06 | QUEUED→PROCESSING→종료, 진행 중 항목 추가 금지, 실제 항목 수/종료 수 집계와 전 항목 종료 시 부모 확정 |
| 이력 추가 전용 | 05·06 | dispatch·invalidation·recommendation_changes UPDATE/DELETE 거절 |
| 갱신 시각 | 05·06 | analysis_jobs·analysis_job_items·current_recommendations의 updated_at 자동 갱신 |
| JSON 출처 | 05·06 | 소유한 고정 입력/근거 JSON 안 api_call_id의 형식·존재를 재귀 검증 |
| 최초 포인터·다중 대상 잠금 | 05·07·08 | 공고 체인→정렬 기업→기업/공고/basis advisory lock→포인터→정렬 분석. 행이 없는 포인터도 직렬화 |
| 최종화·게시·교체 | 07, sp_finalize_analysis | 대상별 결과·근거·품질·최신 문맥/입력·후보 재검사, 이전 SUPERSEDED·새 게시·포인터·114 이력·항목/작업 완료를 원자 처리 |
| 품질 차단 | 07, sp_be3_block_revision_recommendations | 공고 품질 소유자 트랜잭션에서 상위 FOR UPDATE 후 현재 추천을 차단. 품질 복구만으로 과거 분석 재노출 금지 |
| 무효화 4종 | 08, sp_invalidate_analyses | 공고·문서·기업 보완값·회원 ID 기준 근거 역추적, 현재 PUBLISHED 대상만 DISTINCT 집계, 137·101·113 원자 변경 |
| 무효화 멱등성 | 08 | 요청 ID advisory lock, 같은 요청은 최초 count 반환, 같은 ID 다른 내용 거절. 반복 대상 재집계 0 |
| 재분석 접수 원장 | 09, sp_accept_reanalysis_request | dispatch ID advisory lock·DUPLICATE, 같은 문맥 hash·rules 안의 sourceVersions 선후 비교(STALE_IGNORED), QUEUED 작업 병합(MERGED, 같은 기업×공고 항목 멱등), CREATED, basis 잠금 아래 request_sequence MAX+1, MODIFIED 접수 시 현재 PUBLISHED 결과 CURRENT→REVIEW_REQUIRED, PUBLIC_ONLY 후보 재검사·대상 0건 SUCCEEDED, 같은 hash·다른 본문 거절 |
| 활성 관리자 후보 정의 | 05, fn_be3_has_active_admin_candidate | 140 ix_members_candidate 기준(ADMIN_CANDIDATE·ended_at NULL·계정 ACTIVE). 게시 직전·포인터 쓰기·접수 전개에서 같은 함수 사용 |
| 보호된 쓰기·DB 권한 | 05~10 | 비소유자 직접 게시 거절, 세션 플래그 우회 불가, 실제 역할 검증 후 최소 BE3 권한 부여. 111·135 INSERT는 접수 함수 EXECUTE로 대체 |

기존 테이블/제약/FK/인덱스는 01~03에 유지한다. 인덱스는 총 57개다.
`ix_coa_sort_basis`는 ERD가 정책 확정 후의 예시라고 명시하므로 임의 생성하지 않았다.
일반 뷰는 별도 인덱스를 갖지 않고 기반 테이블 인덱스를 사용한다. 성능 효과를 측정한 주장은 하지 않는다.

## 2. 구현한 함수의 내부 계약

- `sp_*`는 PostgreSQL SQL 함수이며 `SELECT`로 호출한다. 스스로 COMMIT하지 않는다.
- UUID는 호출 BE3 코드가 발급하며, target_item_ids_json은 UUID 문자열 배열로 저장한다.
  현재 구현은 해당 공고 버전의 자격·과업·평가항목 전체를 고정 대상으로 삼고 누락/추가 결과를 거절한다.
  일부 항목만 분석하는 기능을 추가하면 대상 선정 정책·고정 입력 버전을 명시적으로 확장해야 한다.
- MET(비적용 제외) 자격과 DIRECT/PARTIAL/INDIRECT 과업 결과에는 연결 근거가 있어야 한다.
  평가 준비 상태 사전이 미정이므로 준비 상태별 긍정/부정 의미를 임의 하드코딩하지 않았다.
- 근거의 availability_status, 프로필/기업 소속, 공개 범위, 보완값 삭제, 원본 문서 삭제를 게시 전에 재검사한다.
- 작업 집계의 구현 정책: 전 항목 종료 후 FAILED가 하나라도 있으면 부모 FAILED,
  모두 CANCELLED면 CANCELLED, 그 외 SUCCEEDED. 부모 실패 코드는 ANALYSIS_ITEM_FAILED다.
  ERD의 허용 전이/완료 선행 조건을 지키며, 혼합 종료 상태의 세부 집계 정책을 변경할 때는 회귀 테스트도 변경한다.
- `sp_be3_block_revision_recommendations`는 **차단 부분의 전용 함수**다. 품질 기록/변경과 재분석 outbox 생성은
  BE2/공통 소유의 원 업무에서 같은 트랜잭션으로 연결한다. ERD의 전체 sp_block_recommendations를 완성한 것으로 부르지 않는다.
- `sp_invalidate_analyses`를 원 변경 전에 같은 트랜잭션에서 호출한다. 원 변경이 취소되면 원장·차단도 함께 롤백된다.
  회사/문서를 먼저 잠근 뒤 무효화 함수를 뒤늦게 호출하면 전체 잠금 순서를 깨므로 금지한다.
- 기존 접수 원장은 불변이므로 무효화 원장의 count를 나중에 UPDATE하지 않는다. 무효화 이력은 137에만 남기며 114에 덧붙이지 않는다.
- SQLSTATE 40001은 잠금 도중 대상 집합이 늘어난 경우다. BE 호출자는 전체 원 업무 트랜잭션을 제한 재시도한다.
  SQLSTATE 23514 중 같은 무효화 ID/다른 본문은 서비스가 409 업무 오류로 변환해야 한다.
- 실행 계정은 마이그레이션 소유자·그 역할의 구성원·superuser가 아니고 public CREATE 권한이 없어야 한다.
  BE3 모든 보호 객체를 동일한 신뢰된 마이그레이션 소유자가 소유해야 한다.
  일반 실행 역할에 113·114·136·137 직접 DML을 부여하지 않는다. 보호 함수 EXECUTE를 검토 후 부여한다.
- security_invoker와 DB 실행 역할은 FE 사용자별 권한을 대체하지 않는다. 현재 기업 소속·dataBasis 필터와
  시간 경과에 따른 자격/일정 유효성 검사는 BE 서비스에서도 수행한다.
- `sp_accept_reanalysis_request`의 대상 전개(어느 기업×공고를 항목으로 만들지)와 `application_context_hash`는 BE3 서비스 입력이다.
  함수는 요청 본문의 해시를 신뢰하지 않는 대신 같은 hash·rules_version의 기존 작업 본문과 비교해 다르면 23514로 거절한다.
  stale 판정은 비교 키(company, data_basis, opportunity)의 최신 접수 항목 스냅샷(target_profile_version, target_notice_version_no)과
  sourceVersions의 두 정수를 비교하며, NULL인 source 차원은 비교하지 않는다. 일부 대상만 stale이면 나머지만 접수하고 전부 stale이면
  최신 항목의 작업으로 STALE_IGNORED를 반환한다. 병합 대상 항목의 버전이 같으면 멱등 처리하며,
  더 최신 입력이면 item ID는 유지하고 각 버전의 최대값과 새 request_sequence를 기록한다.
  부모/항목 모두 QUEUED, 분석 입력 없음, 신뢰된 소유자 실행이라는 조건에서만 갱신한다.
  이미 PROCESSING이면 기존 작업을 병합 대상으로 선택하지 않으며 처리 중 스냅샷도 변경할 수 없다.
  REMOVED는 상태를 바꾸지 않고(이미 무효화) 작업만 만든다. 대상 0건의 CREATED 작업은 같은 호출에서 QUEUED→PROCESSING→SUCCEEDED로 닫는다.

## 3. 남은 의존성·미구현 사항

완료되지 않은 항목을 임의 기본값·항상 true인 함수·직접 테이블 쓰기로 우회하지 않는다.

| 항목 | 현황·이유 | 다음 담당/필요 계약 |
|---|---|---|
| DOMAIN 3종 | preparation_status, evidence_role, application_status 허용값 없음. 첫 항목은 사용자가 미정으로 확인 | BE3·공통·제품 규칙 확정. 확정 DOMAIN 선행 생성 |
| 공통 JSON 검증 함수 | 실제 내부 JSON 필수 키/타입/버전 계약과 함수 구현이 없음. 이번 테스트는 명시적 대역 | BE 공통 기반과 BE3가 실제 함수 계약 제공 |
| 문맥 정규화·해시 | 접수 함수는 서버가 계산한 hash를 받는다. 누락 기본값·집합 배열 키·숫자/NULL/생략 처리의 v1 사전과 고정 테스트 벡터는 아직 없음 | 공통/BE3의 정규화 스키마·고정 테스트 벡터 확정 후 BE3 서비스에 구현 |
| 접수 대상 전개 | 기업 변경 요청의 영향 공고 목록, 공고 요청의 기업 fan-out(COMPANY_SHARED 대상 기업 범위, PUBLIC_ONLY 후보 기업)은 서비스가 `targets`로 전달 | BE1 MembershipQueryService(후보 존재)·CompanyProfileQueryService, BE2 NoticeQueryService 인터페이스 |
| 활성 후보 정의 확인 | 반려(REJECTED) 후보를 활성 후보로 보는 정의를 적용했다. BE1 소속 처리와 다르면 함수 한 곳만 바꾼다 | BE1 확인 |
| v_operational_readiness·fn_quality_policy·133 seed | BE2/공통 소유 계약. 테스트는 대역이며 production 파일에 중복 구현하지 않음 | 소유자 분담 확정·실제 마이그레이션 제공 |
| 전체 품질 전이 연동 | source quality 기록·전이 seq 갱신·추천 차단·필요한 재분석 전달을 한 트랜잭션으로 묶는 소유자 함수는 없음 | BE2/공통 원 업무에서 BE3 차단 함수 연결 |
| 다른 담당 테이블·권한 | 전체 실물 마이그레이션 대신 테스트용 부분 스키마 사용 | 실제 소유자 DDL·SELECT 권한 제공 후 통합 검증 |
| 기존 데이터 이관 | 신규 빈 DB에 대한 검증. v3 데이터 정리·backfill·기존 고아/중복/의미 검사는 미실행 | 배포 전 별도 이관 마이그레이션·검증 |
| Flyway 편입·런타임 역할 활성화 | 자동 실행 경로 바깥이며 실제 실행 역할명도 설정하지 않음 | 모든 선행 계약/기능 검증 후 버전 파일 편입·소유자 실행 |

133·134 테이블 전체를 BE3 단독 소유로 변경하지 않았다. P1 메모·알림·읽음/숨김 관련 DB를 이 작업에서 활성화하지 않는다.

## 4. 검증 증거와 범위

`Backend_/sai42/scripts/verify_be3_schema.py`로 PostgreSQL 17의 일회용 컨테이너에서 다음을 실행한다.

- ID-only 소유자 대역을 사용하는 기초 DB: 기존 215개 물리 스키마 검사, 12개/180컬럼/34 FK/57 인덱스 대조.
- ERD 컬럼 부분 스키마와 명시적 품질/JSON 대역을 사용하는 별도 DB: 실제 BE3 뷰 3개·트리거 24개·게시/무효화 함수 적용.
- 일반 역할의 직접 쓰기/GUC 위장 차단, 실행 역할 권한 설치, 조회 유효성·근거 소속·상태 전이·불변성 검사.
- 게시/교체/이력·작업 완료 원자성, 원 변경 실패 시 무효화 롤백, 문서/보완값/회원 역추적, 공고 취소의 양 basis 무효화.
- 재분석 접수: CREATED/DUPLICATE/MERGED/STALE_IGNORED, dispatch ID 재사용 거절, 같은 hash·다른 본문 거절, 기업 외 대상·미지 스냅샷 거절,
  MODIFIED 접수 후 REVIEW_REQUIRED 결과의 목록 노출 유지, 후보 없는 PUBLIC_ONLY 0항목 SUCCEEDED, 내부 트리거 무dispatch 접수,
  공고 fan-out 작업과 기업 dispatch 매핑, 접수 원장 append-only, 실행 역할의 111·135 INSERT 불가.
- 두 실제 DB 세션으로 최초 포인터 UQ, 같은 무효화 ID 재요청, 같은 포인터 게시 교체, 게시 잠금과 품질 차단 경합 검증.
- 추가 접수 회귀: 같은 메타데이터/다른 원문 본문 거절, 최신 병합 스냅샷·순서 보존, 갱신된 버전 재전달의 STALE_IGNORED,
  sourceVersions보다 오래된 target 거절, 처리 전 분석 입력 거절, 접수 스냅샷과 실제 분석 버전 일치,
  PUBLIC_ONLY 온디맨드 거절, 누락된 basis·잘못된 해시 거절.
- 동시 재분석 접수 두 세션: CREATED 뒤 MERGED 시 하나의 항목에 최신 스냅샷/새 순서 보존,
  같은 전달 ID는 CREATED/DUPLICATE로 나뉘고 원장·작업이 중복 생성되지 않음.

최신 결과·개수·SQL 해시·이미지 ID는 [검증 JSON](be3-db-validation.json)을 기준으로 확인한다.
다른 담당의 실제 전체 스키마·품질 전이 함수·서비스 권한·HTTP API를 검증했다고 해석하지 않는다.
아직 전체 BE3 DB가 배포 준비를 마친 것은 아니며, 상태는 `PASS_WITH_TEST_CONTRACTS` / `production_ready=false`다.

## 5. 수정된 물리 DB 구현 재검토

API·기능·ERD v4 기준으로 추가된 재분석 접수 함수까지 다시 점검했다.
반려 후 관리자 후보 유지 정의, 뷰 소유자 권한, 함수 번호 09/10 및 기존 사용자 변경은 유지했다.

| 발견한 수정 소요 | 반영 |
|---|---|
| 동일 dispatch ID의 원문 변경이 중복으로 통과 | 원문 JSON 전체 비교 추가. 실제 실패 회귀 재현 후 수정 |
| 더 최신 버전 병합을 성공으로 반환하지만 기존 스냅샷 유지 | 아직 실행하지 않은 항목에만 최신 스냅샷과 MAX+1 순서를 반영 |
| 접수된 입력 버전과 다른 프로필/공고로 분석 가능 | 처리 선점과 스냅샷 일치 검사 추가 |
| 빈 대상/중복 경로에서 필수 입력이 검증되지 않을 가능성 | basis·문맥·해시·규칙·일시·양수 source 버전 선행 검증 |
| PUBLIC_ONLY 온디맨드가 DB 접수로 생성될 가능성 | API 8.4에 맞게 거절 |

로컬 테스트 제외는 현재 Git 정책을 유지했다. 검증 JSON과 SQL·설명서는 Git 추적 파일이며,
추가한 회귀 테스트와 검증 실행기는 로컬 파일이다. 이 차이를 테스트가 커밋됐다고 표현하지 않는다.
