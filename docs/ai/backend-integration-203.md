# 최신 backend 로컬 통합 소비 계약 — 작업203

> 추가 최신화(2026-11-06, 작업245 후속): backend `2a14737`의 BE1 문서 확인 기능까지 통합하고 관련 Java 45시험 및 bootJar를 다시 통과했다. 운영 READ ONLY 조회에서 옛041800/051820/052200 및 후보061300 migration 이력과 챗봇 장부 테이블이 없음을 확인했다. 현재 원격참조68개 중061300은 챗봇 장부 변경만 사용하며 미게시 팀 예약은 확인 범위 밖이다. 서버 고정 Migrate/GRANT도 권한 보호 버전으로 교정돼 미활성 객체 앱 접근0을 확인했다. 이 근거는 챗봇 장부 병합·챗봇 endpoint 활성화를 대신하지 않는다.

> 현재 최신화(2026-11-06, 작업245): backend `c868afc`의 권한 보호·파싱 저장 변경을 챗봇 장부 변경에 통합했다. `NoticeParseResultStore` 실제 저장 구현은 최신 backend에서 제공하며 아래 미구현 설명은 과거203 시점 기록이다. 신규 챗봇 migration 후보는 `V202611071300_01`이며 아래 206의 `2200_01`보다 뒤로 재번호했다(SQL 내용 불변). 기존 번호의 운영 미적용 여부와 팀 예약 충돌은 병합 전 확인한다. 관리자 후보 체험 상한이 준비되기 전 `chat.ai.endpoint`는 연결하지 않으며 기업 문서 추출·색인도 기본 OFF를 유지한다.

> 게시 기준(2026-11-05, 작업206): backend `2304030a441860a988db895a4fe8d74e9f25ab1f` 위 BE MR(챗봇·파싱 소비). AI 런타임은 별도 AI MR이며 **AI MR 선행 병합**이 필요하다. 아래 본문은 작업203 통합(`07b6914`) 기록이고, 이 MR의 시험·검증 범위는 마지막 「시험과 검증 근거」를 따른다.

2026-11-05. 기준 backend `07b691411aac17bf70c9f492debb63cabacd7738`.
AI197 패키지204파일/변경130경로 + 챗봇186 37파일 중 중복8파일 제외29경로를 선별했다.
중복8개는 LF 정규화 내용이 같으며 원본 패키지 지문은 별도 run에 보존한다.
공통 CI·FE·infra와 기업 공개 수집 구현은 변경하지 않는다. chat gpt-6-luna 및 분석 모델 설정 불변.

## 파싱 수용과 저장 경계

- `DocumentParseApiClient`는 접수/상태/원결과/협조취소를 제공한다. 취소는 상관 필드를 검증하며 반환만으로 DB 취소 전이를 확정하지 않는다. 같은 키 재전송은 새 시도를 자동 생성하지 않는다.
- `DocumentProcessVerifier`가 상관 필드와 봉투 JCS SHA256을 검사한다. 원응답 바이트가 보존 기준이며 `ParsedDocumentLocations`는 보조 색인이다. 열린 locationKind/location을 그대로 보존한다.
- `ParseResultSink` 실제 구현체는 아직 없다. 원응답의 conversion.inputSha256/derivedSha256/locationBasis, warnings, ocrSources, coverage, documentStatus를 함께 영속 보존해야 한다. PARTIAL을 PARSED로 승격하지 않는다.
- 파생 HWPX 좌표는 원본 HWP 쪽이 아니다. 챗봇 location_json에 `locationBasis=DERIVED_HWPX`가 있으면 legacy page_no를 page로 덧붙이지 않는다. 저장 소유자가 이 메타데이터를 evidence_span으로 전달해야 한다. 원응답을 보존하는 것만으로 실제 evidence_span 연결 완료가 되지 않는다.
- 같은 parseResultId+resultContentSha256은 멱등, 같은 ID/다른 지문은 충돌로 거절한다. 시험용 파일 어댑터로 검증했으며 새 운영 테이블·상태·pointerSeq·무효화 정책은 정하지 않았다.

## 입력 봉인과 챗봇

- FINALIZED는 입력 봉인이다. AI 파싱·본문 근거 저장·사람 확인 완료를 뜻하지 않는다.
- NOTICE 대화에 사용 가능한 본문 근거를 고르지 못하면 모델 호출 대신 `evidenceReadiness=UNAVAILABLE`과 준비 상태 확인 안내를 반환한다. 자료 미준비를 공고 내용 없음/자격 미충족으로 바꾸지 않는다. SSE 본문 안내는 전달하며 이 부가 필드 자체의 별도 SSE 이벤트는 추가하지 않는다.
- 기업 문서는 업로드/파싱/추출/확인/프로필 반영을 기존 계약대로 구분한다. `NOT_SEPARATELY_RECORDED`는 파싱 완료가 아니다.
- 과거 assistant 답변의 근거가 이미 사용 불가이면 새 모델 문맥에서 제외한다. 문맥에 실제 사용한 과거 근거를 새 답변의 의존성으로 저장하고 생성 전/완료 전/이력·재전송/전송 직전에 재인가한다. 제외·갱신/생성 중 회수 시 오래된 근거가 재노출되지 않으며, 제외 이후 새 대화는 계속할 수 있다.
- 현재 프로필·근거 가용성 조회를 그대로 사용한다. KIPRIS/NTIS 재구현 없음. 조회 장애를 정상0건으로 바꾸지 않는다.

## 마이그레이션 후보와 배포 보류

기존186 파일 `V202611041800_01__add_chat_execution_ledger.sql`은 과거 로컬 chat186에 적용한 시험 기록이 있다. 해당 소스·DB는 변경하지 않았다. 원격 이력에는 이 파일이 없고 로컬 문서에는 commit/push/배포 없음으로 기록돼 있으나, 운영 DB 적용 여부를 직접 확인한 것은 아니다.

새 통합본만 내용 불변인 `V202611051820_01__add_chat_execution_ledger.sql`을 사용한다. 확인한 최신 사용 번호 `202611051810_02` 다음의 **로컬 후보**다. 조회한 docs/infra에서 별도 최신 팀 예약 문서를 찾지 못했으므로 팀 전체 번호 예약 확정으로 보지 않는다.

> 2026-11-05 BE1 회신(작업206): 접미어 `_01` 유지(참조 테이블 115·116이 BE1 `_01`), 당시 후보는 **`V202611052200_01`**이었다. ERD 153·154로 등록(BE1 확인). 이어서 BE1 요청으로 메시지 FK 조회 인덱스 2개를 추가해 **옛 041800_01과 내용이 더는 같지 않다**(가산 인덱스만 차이). 245의 현재 후보·미적용 확인 조건은 상단을 따른다.

적용 전제: 대상 환경에 옛041800_01이 한 번도 적용되지 않았고, 팀 예약번호가 후보와 충돌하지 않아야 한다. 이 두 조건을 배포 소유자가 확인할 때까지 배포 결정만 보류한다. 옛 파일이 이미 적용된 환경은 지문/이력을 유지한 별도 이관 계획이 필요하며 새 파일을 그대로 실행하면 안 된다. outOfOrder 전역 완화 없음.

새 PostgreSQL의 빈 DB와 최신 backend까지 적용한 DB에서 outOfOrder(false)·validate·후속1개 적용·재적용0을 확인했다. 공유/운영 적용 완료는 아니다.

## 시험과 검증 근거

### 이 MR에 포함된 시험 (개인 경로·외부 AI·키 없이 실행)

- DB: `ChatTestDatabase`가 기본으로 자체 PostgreSQL Testcontainers(`postgres:16-alpine`)를 띄운다. Docker가 없는 로컬은 `CHAT_TEST_JDBC_URL`(옵션 없는 loopback URL만 허용)·`CHAT_TEST_DB_USER`·`CHAT_TEST_DB_PASSWORD`로 격리 DB를 지정할 수 있다. 매 시험 UUID 새 스키마만 쓰고 기존 스키마를 초기화하지 않는다.
- `ConversationPersistenceTest`(26): 실제 Flyway 전체 적용 + 대화 저장·멱등·예산·재인가. `ChatMigrationOrderTest`(2): 클래스패스 migration에서 챗봇 파일만 뺀 기준선 → 후속 1개 적용·validate·재적용0, 빈 DB 전체 적용, outOfOrder(false). 후보 버전이 실제 최신 최대 버전보다 커야 통과한다.
- `LocalAiHttpContractTest`(3): 기본은 시험 소유 loopback HTTP 대역(`PortableParseServer`)과 합성 fixture로 인증/동일키 재시도/봉투 봉인·변조 거절/해시 불일치/PARTIAL/실패/협조취소/파일 sink 멱등·충돌 거절을 확인한다. Python 서버·SDK·모델이 필요 없다. 선택적으로 `NOTICE_AI_TEST_URL`·`NOTICE_AI_TEST_FILES_URL`·`NOTICE_AI_TEST_TOKEN`(loopback만)을 주면 실제 로컬 Python API smoke로 실행한다.
- `SavedHwpResultContractTest`(1): `src/test/resources/ai/parse-portable/`의 **합성** HWP 변환·PARTIAL 봉투를 Java 검증기·sink로 수용한다. 실제 HWP SDK 시험이 아니다.
- 그 밖에 `ChatPersistenceErrorsTest`·`ChatSourcesCurrentPolicyTest`·`ChatToolsTest`·`PythonChatProviderTest`·기존 파싱 클라이언트/위치/JCS 시험.

작업206 자체 검증(Windows, JDK21, Gradle9.7.1 offline): 위 conversation·integration.ai.parse 11개 클래스 **57통과/실패0/skip0**, bootJar 통과. Docker 엔진이 없어 DB는 로컬 격리 PostgreSQL16 override로 실행했고 **기본 Testcontainers 경로는 로컬 미실행**이다(원격 CI 확인 필요). 외부 AI 환경변수 없이 실행했다. `@IntegrationTest`인 기존 `NoticeDocumentParseRunnerTest`와 `Be2MigrationOrderTest`도 Docker가 필요해 이번에 로컬 실행하지 않았다.

### 과거 로컬 근거 (작업203, 이 MR의 시험이 아님)

작업203 통합본(`07b6914`)에서 실제 BE 클라이언트→실 Python API(합성 파서) HTTP, 실제 HWP SDK 1건→현행 파서→HTTP/투영 33항목, 저장 PARTIAL 결과 소비, 최종 jar 챗봇 HTTP 22항목, Java 관련 고유 90개를 개인 로컬 도구·DB로 확인했다. 이 도구들은 개인 경로·DB에 묶여 있어 게시하지 않았고, 그 결과를 이 MR의 재검증 성공으로 세지 않는다.

서버/Session0/Linux SDK·운영권·사람 검수·추천 품질·소유 저장/BE3 실연결·원격CI·배포는 이 계약으로 완료되지 않는다.
