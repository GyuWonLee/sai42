# BE3 선행 API 구현 현황

- 문서 작성·코드 확인일: 2026-10-28 KST
- 대상: `ec` 브랜치의 현재 작업 폴더. 새 API 코드와 SQL 변경에는 미커밋·미추적 파일이 포함되어 있다.
- 소스 루트: [Backend_/sai42/src/main/java/a509/sai42](../../Backend_/sai42/src/main/java/a509/sai42/)
- 범위: 추천 계산을 연결하기 전에 구현하는 조회·무효화·접수 7개 기능.

## 1. 구현 기준과 완료 판단

기준 문서는 [API 명세서](../사이42_API명세서_2026-10-27.md), [기능 명세서](../사이42_기능명세서_2026-10-27.md), [ERD](../사이42_통합ERD_최종v4_2026-10-27.md)다.

**BE3 코드 작성과 테스트 통과를 실제 운영 연동 완료와 구분한다.** 추천 그룹 산출·우선순위 계산·AI 매칭·분석 워커는 연결하지 않았다. 접수는 작업을 등록하거나 재사용하며 임의의 분석 성공 결과를 만들지 않는다. 대상 없는 `PUBLIC_ONLY` 요청만 명세의 결과 없는 성공 예외를 적용한다.

| 기능 | 코드 및 검증 현황 | 실제 사용 전 조건 |
|---|---|---|
| 분석 작업 상태 조회 | 기존 Controller·Service·Repository, 권한 및 PG16 조회 테스트 | 실제 권한 구현과 BE3 스키마 적용 |
| 추천 변경 이력 조회 | 신규 HTTP 조회, 세 사건 SQL 합성·커서·오류 비노출 테스트 | 실제 BE3 테이블·뷰·게시 번호 컬럼 적용 |
| 공고 분석 상세 조회 | 신규 공개 조회 API·HTTP·조립기·저장 결과 조회 및 테스트 | BE2 공고 어댑터, BE1 근거 조회 및 상세 근거 조립 연결 |
| 공고 분석 요약 일괄 조회 | 신규 HTTP·일괄 SQL·권한·비노출 테스트 | BE2 공고 확인·BE1 근거 조회 연결 |
| 분석 무효화 | 기존 모듈 공개 서비스, DB 함수 호출 및 단위 테스트 | 실제 원 변경 트랜잭션·소유 스키마·무효화 함수 연결 검증 |
| 내부 재분석 접수 | 신규 공개 서비스·원문 검사·접수 저장소, PG16 접수 테스트 | BE2 대상 조회 어댑터·문맥 설정·실제 DB 함수 적용 |
| 온디맨드 분석 요청 | 신규 HTTP·서비스, 실제 상태 반환·권한·취소·동시 접수 테스트 | BE2 공고 조회 어댑터·문맥 설정·실제 DB 함수 적용 |

## 2. 진입점과 패키지

HTTP 경로의 공통 접두사는 `/api/v1/companies/{companyId}`다.

| 기능 | 진입점 | 주요 구현 |
|---|---|---|
| 작업 상태 | `GET /analysis-jobs/{jobId}` | `analysis/job/controller/AnalysisJobController`, `AnalysisJobQueryService`, `AnalysisJobQueryRepository` |
| 변경 이력 | `GET /notices/{noticeId}/analysis/changes` | `recommendation/controller/RecommendationChangeController`, `RecommendationChangeQueryService`, `RecommendationChangeQueryRepository`, `AnalysisChangeCursorCodec` |
| 상세 | `GET /notices/{noticeId}/analysis` | `analysis/controller/AnalysisController`, `AnalysisQueryApi`, `AnalysisQueryService`, `AnalysisResponseAssembler`, `AnalysisQueryRepository` |
| 요약 일괄 | `POST /notice-analysis-summaries/batch` | `analysis/controller/AnalysisSummaryController`, 상세와 동일한 조회 서비스·저장소 |
| 무효화 | `AnalysisInvalidationService.invalidate(...)` | `analysis/invalidation/api`, `service`, `repository`. 신규 HTTP Controller는 없음 |
| 내부 접수 | `ReanalysisRequestService.request(...)` | `reanalysis/api`, `ReanalysisRequestServiceImpl`, `ReanalysisTargetResolver`, `ReanalysisAcceptanceService`, `ReanalysisAcceptanceRepository` |
| 온디맨드 | `POST /notices/{noticeId}/analysis-jobs` | `reanalysis/controller/OnDemandAnalysisController`, `OnDemandAnalysisService`, 공통 접수 서비스 |

내부 접수와 무효화는 같은 애플리케이션의 모듈 공개 서비스로 제공한다. 명세의 내부 계약을 구현하기 위해 인증 없는 내부 HTTP 경로를 추가하지 않았다.

### 패키지 역할

```text
analysis/
  api/             공개 조회 Result·인터페이스, 공고·근거 소비 포트
  controller/      상세·일괄 HTTP 진입점
  model/           내부 AnalysisReadModel
  service/         권한·조회 흐름·문구 필터·응답 조립
  repository/      현재 포인터·조건·과업·평가·근거 링크 SQL
  job/             기존 작업 상태 조회
  invalidation/    기존 무효화 공개 서비스와 DB 호출
recommendation/
  controller/      변경 이력 HTTP
  dto/response/    AnalysisChangeEvent 및 사건별 중첩 record
  pagination/      범위가 결합된 커서
  service/         이력 권한·페이지 처리
  repository/      게시·무효화·실패 UNION ALL
reanalysis/
  api/             공개 Command·Result·접수 서비스·공고 소비 포트
  controller/      온디맨드 HTTP
  model/           내부 접수 입력·대상 스냅샷
  service/         원문 검증·대상 전개·DB 문맥 준비·접수 흐름
  repository/      기존 dispatch 조회 및 접수 DB 함수 호출
```

`AnalysisReadModel`과 원문 JSON은 외부에 직접 반환하지 않는다. 상세·요약은 공개 Result를 `ApiResponse`로 감싸며, `AnalysisResponseAssembler`가 필요한 필드만 조립한다. 변경 이력은 `ApiResponse<CursorPage<AnalysisChangeEvent>>`를 사용한다.

## 3. 기능별 동작

### 3.1 작업 상태와 변경 이력

- 작업 상태는 `MembershipQueryService`의 허용 `dataBasis`를 사용한다. 공고 fan-out 작업은 해당 기업의 항목 존재로 접근 범위를 확인한다. 리소스 접근 불일치는 404로 처리한다.
- 작업 수는 111의 저장 집계 값을 반환한다. 기업별로 임의 재집계하지 않는다. 내부 오류 메시지는 반환하지 않는다.
- 변경 이력은 기업 연결 사용자만 허용하고 `COMPANY_SHARED` 범위로 제한한다.
- 게시 사건은 114, 무효화 사건은 137과 연결된 실제 101 분석, 실패 사건은 최종 `FAILED`인 135 항목에서 읽는다. 부모 작업 실패를 모든 공고에 전파하거나 114에 가짜 사건을 저장하지 않는다.
- 세 원천을 합친 뒤 `occurredAt DESC, eventId COLLATE "C" DESC`로 정렬한다. 기본 크기는 20, 최대 100이며 기업·공고·basis가 다른 커서는 400이다.
- 실패 오류는 현재 `INTERNAL_ERROR`, `retryable:null`로 반환한다. 알려지지 않은 재시도 정책을 추정하지 않는다.
- 버전 번호는 연결된 항목의 고정 버전을 사용하고 없으면 null이다. 최신 프로필·공고 버전으로 대체하지 않는다. 실패의 `noticeVersionId`는 현재 null이며, 버전 번호에 맞는 BE2 조회 연결이 추가되기 전까지 임의로 채우지 않는다.

### 3.2 상세와 요약 일괄

- 기업 현재 연결과 `dataBasis`를 먼저 검사한다. 후보는 `PUBLIC_ONLY`, 회원·관리자는 `COMPANY_SHARED`다.
- 현재 분석은 113 포인터가 가리키는 `SUCCEEDED / PUBLISHED` 행이다. 최신 생성 행이나 미게시 초안을 현재 결과로 선택하지 않는다.
- 결과가 없으면 실제 최신 항목 상태 또는 `NOT_REQUESTED`, `NO_RESULT`를 반환한다. 후보의 `analysisRequestable`은 false다. 관심 범위 근거가 없을 때 `OUTSIDE_CURRENT_INTEREST_SCOPE`를 임의로 만들지 않는다.
- `INVALIDATED`는 기존 추천·조건·문구를 조립하지 않고 무효화 사유·시각을 반환한다.
- 기업 문구·값은 근거 접근 확인을 통과해야 한다. 확인 서비스 미제공·실패 시 비노출하며, 상태값 자체는 유지한다. 105 링크 부재를 공개 근거로 간주하지 않는다.
- `ref:null` 문구는 일반 안내 카탈로그가 연결되기 전까지 비노출한다. 현재 `companyEvidence` 상세 조립은 미연결 상태로 빈 배열이다.
- 비적용 조건은 `notApplicable:true`, `status:null`을 유지한다. 후보의 적용 조건 `suggestedAction`은 `VERIFY_AFFILIATION`으로 변환한다.
- 일괄 조회는 최대 100개, 빈 입력은 빈 목록이다. 입력 순서·중복을 유지하고 공고·분석·근거를 묶어서 조회한다. 존재하지 않는 공고가 있으면 공통 404로 거절한다.

### 3.3 무효화와 접수

- 무효화 서비스는 기본 `REQUIRED` 트랜잭션으로 호출자의 원 변경 트랜잭션에 참여한다. DB 함수 실패는 `ANALYSIS_INVALIDATION_FAILED`로 변환한다. 원 변경과 함께 롤백되는 실제 모듈 통합은 별도 검증 대상이다.
- 내부 접수 Command는 신뢰된 producer와 원문 JSON을 함께 받는다. 알려진 메타데이터와 원문이 다르면 DB 처리 전에 거절한다.
- 기존 dispatch의 동일 본문·메타데이터는 현재 저장된 작업 상태와 `DUPLICATE`를 반환한다. 이 경로는 현재 대상·문맥 설정을 다시 요구하지 않는다. 같은 ID·다른 본문은 409다.
- 신규 접수는 BE1 대상 기업·프로필 공개 API와 BE2 공고 소비 포트를 사용해 스냅샷을 만든 뒤 DB 접수 함수로 전달한다.
- 문맥은 DB 함수가 기본값을 적용해 재구성한다. Java에는 canonical JSON·SHA-256 구현을 두지 않는다. 접수 함수가 PostgreSQL `jsonb::text`의 UTF-8을 SHA-256으로 해시한다.
- 온디맨드는 `COMPANY_SHARED`와 `ON_DEMAND_REQUESTED`를 서버에서 지정한다. 가짜 dispatch ID·producer는 만들지 않는다.
- 취소 여부는 서비스에서 검사하고 DB 공고 체인 잠금 안에서 다시 확인한다. 동일 버전·문맥·rules의 `QUEUED / PROCESSING` 작업을 재사용하며 실제 상태로 202를 반환한다.
- 대상 없는 즉시 성공 예외는 `PUBLIC_ONLY`에만 적용한다. 공유 범위의 대상 없는 신규 작업을 임의 성공 처리하지 않는다.

## 4. 연동 포트와 설정

다음 인터페이스는 **BE3가 정의한 소비 포트**다. BE1·BE2의 합의된 공개 API와 운영 어댑터가 이미 제공되었다는 의미가 아니다. 다른 모듈 Repository를 직접 사용하는 대역은 추가하지 않았다.

| 소비 포트 | 필요한 정보·검사 | 현재 동작 |
|---|---|---|
| `AnalysisNoticeSource` | 공고 일괄 존재·취소 확인, 고정 공고 버전의 조건·제출 항목·기준일 | 어댑터 없음. 필요한 조회는 500 `INTERNAL_SERVER_ERROR`로 거절 |
| `AnalysisEvidenceAccess` | AVAILABLE, 보완 ACTIVE, 문서 비삭제, 기업·고정 프로필 일치, 현재 접근 및 호출자 권한 | 어댑터 없음/실패 시 기업 문구·값 비노출. 실제 공유 술어 연결은 미완료 |
| `ReanalysisNoticeSource` | 기업별 대상 공고와 현재 확정 버전, 온디맨드 공고 스냅샷 | 어댑터 없음. 필요한 신규 접수는 거절 |

문맥 설정은 서버 `Environment`에서 다음 키로 읽는다. **제품 기본값은 지정하지 않았다.**

| 설정 | 용도 |
|---|---|
| `be3.analysis.application-role` | 문맥 v1의 허용 역할 상수 |
| `be3.analysis.application-scope` | 문맥 v1의 허용 참여 범위 상수 |
| `be3.analysis.rules-version` | 접수 시 고정하는 과업 적합성 규칙 설정 버전 |

필수 설정 누락은 성공으로 처리하지 않는다. `ApplicationContextGateway`는 `MANDATORY` 트랜잭션에서 role·scope를 transaction-local DB 설정으로 전달한다. 테스트의 `TEST_ROLE`, `SINGLE`, `test-rules-1`은 검증 벡터이며 제품 정책 확정값이 아니다.

## 5. SQL 변경과 적용 상태

SQL은 [db/be3](../../Backend_/sai42/src/main/resources/db/be3/)에 있다. **`db/migration`으로 편입하거나 운영 DB에 적용하지 않았다.**

| 파일 | 현재 반영 내용 | 검증 범위 |
|---|---|---|
| `00_create_be3_context_functions.sql` | pgcrypto, 문맥 구조 검사·DB 재구성. 01 이전 선행 함수 | PG16 문맥 거절값·고정 텍스트/해시 벡터 |
| `01_create_be3_tables.sql` | 101 `analysis_version`, 게시 번호 제약, 102 비적용/NULL 배타 조건 | 전체 스키마 재검증은 미완료 |
| `04_create_be3_views.sql` | 현재·변경 비교 뷰에 게시 번호 추가 | 전체 뷰·권한 재검증은 미완료 |
| `05_create_be3_integrity_functions.sql` | 게시와 같은 성공 UPDATE에서만 번호 부여 허용, 성공 후 불변성 유지 | 전체 트리거 재검증은 미완료 |
| `07_create_be3_publication_workflows.sql` | 잠금 안의 이전 번호 조회·증가·NULL/최댓값 거절, SATISFIED 근거 검사 유지 | 게시·교체·무효화 이후 번호의 전체 흐름 재검증은 미완료 |
| `09_create_be3_reanalysis_acceptance.sql` | 외부 해시 인자 제거, DB 해시, 취소 잠금 재검사, 진행 작업 재사용, PUBLIC_ONLY 예외 제한 | 실제 접수 함수의 PG16 최소 fixture 테스트 |
| `10_create_be3_runtime_grant_installer.sql` | 변경된 접수 함수 시그니처 반영 | 실제 운영 역할 권한 재검증은 미완료 |

기존 [DB 검증 기록](be3-db-validation.json)은 이전 버전의 결과다. 새 API 테스트 40개가 공유 DOMAIN·JSON 함수·모든 소유 테이블·게시 최종화 전체를 검증한 것은 아니다. 마지막 추가 패치로 제안했던 취소 공고 최종화 방어와 기존 구현 현황 문서 갱신은 적용되지 않았으며, 적용 여부를 코드 기준으로 구분한다.

## 6. 확인한 테스트 기록

2026-10-28에 현재 `build/test-results/test/TEST-*.xml`을 확인했다. 마지막 실행 기록은 **2026-10-27 17:52 KST**, 총 **40개, 실패 0, 오류 0**이다. 이번 문서화 작업에서 테스트를 재실행한 기록은 아니다.

| 테스트 클래스 | 개수 | 주 검증 대상 |
|---|---:|---|
| `AnalysisHttpContractTest` | 4 | 경로·202 PROCESSING·NULL 필드·100개 초과 422 |
| `AnalysisQueryRepositoryTest` | 3 | 포인터·고정 버전·basis 격리·미분석 상태·근거 링크 |
| `AnalysisQueryServiceTest` | 7 | 무효화 비노출·후보 권한·문구 필터·NULL 직렬화·일괄 처리·어댑터 부재 |
| `AnalysisInvalidationServiceTest` | 3 | 무효화 호출·실패 처리 |
| `AnalysisJobQueryRepositoryTest` | 2 | 실제 PG16 작업 조회·fan-out 범위·오류 비노출 |
| `AnalysisJobQueryServiceTest` | 4 | basis·권한·없는 작업·인증 오류 |
| `OnDemandAnalysisServiceTest` | 4 | 후보 거절·실제 PROCESSING·취소·필수 설정 부재 |
| `ReanalysisAcceptanceRepositoryTest` | 7 | 문맥·DB 해시·4종 disposition·재사용·동시 최초 접수·취소 경합·빈 공유 대상 |
| `ReanalysisRequestServiceTest` | 2 | 원문/Command 일치·중복의 의존성 재조회 방지 |
| `AnalysisChangeQueryTest` | 2 | 커서 범위·권한 거절 |
| `RecommendationChangeQueryRepositoryTest` | 2 | 혼합 사건 정렬·커서·부모 실패 오확산 및 범위 누출 방지 |
| 합계 | **40** | HTTP·서비스·PG16 조회/접수 회귀 테스트 |

재현 위치는 `Backend_/sai42`이며 Docker/Testcontainers와 Java 21 환경이 필요하다.

```powershell
.\gradlew.bat test --tests '*Analysis*Test' --tests '*RecommendationChange*Test' --tests '*Reanalysis*Test' --tests '*OnDemand*Test'
```

[접수 fixture](../../Backend_/sai42/src/test/resources/db/be3/api_acceptance_fixture.sql)는 Git 공유용 테스트 리소스다. 외부 소유 테이블의 최소 구조를 제공하며 실제 00·09 함수와 잠금 보조 함수를 실행한다. 공유 품질 정책·전체 트리거·운영 권한 검증 대역으로 간주하지 않는다. HTTP 테스트는 사용자 ID를 테스트용 resolver로 주입하며 JWT 필터 전체 통합 테스트는 아니다.

## 7. 남은 작업과 담당 경계

| 작업 | 협의·구현 주체 |
|---|---|
| 공고 존재·버전·메타데이터·대상 열거 공개 계약 | BE2 제공, BE3 소비 포트/어댑터 연결 협의 |
| 현재 근거 가용성과 고정 프로필·호출자 권한 조회 계약 | BE1 제공, BE3 최종화/조회 술어 연결 협의 |
| application_role·application_scope 실제 상수 | API-TBD-021에 따라 BE3 주도, BE1·BE2 협의 |
| rulesVersion을 부여할 실제 서버 설정 묶음 | BE3. 접수 설정과 후속 계산기 설정을 동일 버전으로 고정 |
| 일반 안내 카탈로그·105 없는 문구 출처·companyEvidence 조립 | BE3, BE1·BE2 공개 응답 계약과 함께 연결 |
| 미정 DOMAIN 3종·실제 요약 JSON 검사·대표 재합성·전체 게시 계약 | BE3 중심으로 소유 모듈과 확정 및 구현 |
| 새 SQL 전체·실제 소유 스키마·runtime 역할·원 변경 트랜잭션 통합 검증 | BE1·BE2·BE3 공동. 검증 후 BE3 마이그레이션 편입 |
| 추천 로직·AI 매칭·분석 워커 연결 | 사용자 계획대로 후속 구현 |

특히 `sp_finalize_analysis`의 취소 공고 최종화 방어, 게시 번호 경합·불변성, 조회와 최종화의 동일 근거 술어는 운영 연결 전 재검토·통합 검증해야 한다. 현재 API 조회/접수 테스트만으로 이 항목들을 완료 처리하지 않는다.

## 8. 대상 조회 계약 합의 후 코드와의 차이 (2026-10-28)

API 10.1의 reanalysis-target-query-contract 절을 기준으로 한다. BE3가 원인·원문을 검증해 INTEREST_SCOPE(명시 관심 조건 필수) 또는 EXPLICIT_NOTICES(명시 ID, 빈 집합 정상 0건)로 전달하고 BE2는 추측하지 않는다. 기업 변경의 미지정/빈 배열은 관심 조건 자동 전개, 공고 신규·정정은 변경 공고 검증 후 명시 조회다. 식별 실패/장애는 전체 관심 공고로 대체하거나 정상 0건으로 숨기지 않는다. 원문 JSON은 내부 정규화와 별개로 보존한다.

ACTIVE 공고별 최신 FINALIZED 1건과 003 revision_no를 선택한다. 정상 선택/제외(명시 ID 없음·취소·확정 버전 없음)와 예외를 분리하고 후보 밖 전체 공고를 제외로 만들지 않는다. 명시 공고는 관심으로 재제한하지 않되 기업 대상·basis 정책을 유지한다. BE1 관심 조회 메서드/DTO와 BE2 조회 DTO 세부는 협의/제공 대기다.

BE3는 dispatchRequestId 중심 구조화 로그로 제외를 추적하고 작업 생성 전 analysisJobId는 선택값으로 둔다. 135는 실제 실행 대상만 저장하며 영구 감사 저장소/보존 기간은 별도 합의한다. 온디맨드는 공고 없음 404, 취소/ACTIVE의 FINALIZED 없음 409를 BE3가 연결한다. 단건 DTO는 버전 없음도 표현해야 한다.

현재 ReanalysisNoticeSource.targets(companyId,basis,affectedNoticeIds) 및 버전 필수 TargetNotice는 합의된 범위·조건 DTO/선택·제외 결과/선택적 버전 구조로 개정해야 한다. 이번 문서 반영은 코드 수정·통합 검증 완료가 아니다. 기존 COMPANY_SHARED 0건 QUEUED 동작을 확정 정책으로 취급하지 않는다. 0건 접수는 API-TBD-029, DTO·감사는 API-TBD-030으로 남긴다.
