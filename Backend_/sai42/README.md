# 사이42 백엔드 (sai42)

Spring Boot 4.1 · Java 21 · PostgreSQL 16 · Redis 7 · Flyway. 한 애플리케이션 안에서 모듈을 나눠 개발한다.

- 기준 문서: `docs/사이42_API명세서_2026-11-07.md`(API 명세), `docs/사이42_통합ERD_최종v4_2026-11-07.md`(통합 ERD), `docs/사이42_기능명세서_2026-11-03.md`(기능 명세)
- 로컬 DB·Redis: `infra/local/README.md` (저장소 제공 Compose)

## 1. 로컬 실행

1. 저장소 루트에서 로컬 Compose로 PostgreSQL·Redis를 띄운다(`infra/local/README.md`).
2. `Backend_/sai42/.env.example`을 `Backend_/sai42/.env`로 복사하고 값을 채운다.
   - `DB_*`, `REDIS_*`는 `infra/local/.env`와 같은 값
   - `JWT_SECRET`, `FILE_SIGNING_SECRET`, `EMAIL_VERIFICATION_SECRET`은 직접 생성한 32바이트 이상 무작위 값(예: `openssl rand -base64 48`)
     - 환경마다 다르게 만들고, 공유하거나 커밋하지 않는다. 운영 값은 인프라가 서버에서만 관리한다
     - 없거나 짧거나 `.env.example`의 예시 값(`Your_...`)이면 앱이 시작되지 않는다(공개된 값은 위조에 쓰일 수 있음)
   - 메일(`MAIL_*`)·공공데이터(`OPEN_DATA_PORTAL_SERVICE_KEY`)는 없어도 시작된다. local은 인증 메일 대신 발급 응답의 `devCode`로 코드를 받고, 공공데이터 키가 없으면 가입이 502로 끝난다
   - 형식은 `KEY=VALUE` 한 줄씩, 따옴표·`export` 없이
3. **local 프로필**로 실행한다. 작업 디렉터리는 `Backend_/sai42`여야 `.env`를 읽는다.
   - 터미널: `./gradlew bootRun --args='--spring.profiles.active=local'`
   - IntelliJ: Active profiles `local`, Working directory `Backend_/sai42`
4. 확인: `GET http://localhost:8080/actuator/health/liveness`, Swagger UI `http://localhost:8080/swagger-ui.html`

### 프로필

| 프로필 | .env 읽기 | Flyway out-of-order | Swagger | 비고 |
|---|---|---|---|---|
| local | O (`Backend_/sai42/.env`) | true | O | `X-Dev-User-Id` 임시 인증 사용 가능 |
| dev | X (인프라 주입) | true | O | `FLYWAY_USERNAME`·`FLYWAY_PASSWORD`로 마이그레이션 계정 분리 |
| prod | X (인프라 주입) | false | X | 기본 프로필이 없으므로 `SPRING_PROFILES_ACTIVE=prod` 필수 |
| test | X | true | X | Testcontainers. `.env` 없이 실행 |

### 테스트

```sh
./gradlew test
```

Docker가 켜져 있어야 한다(Testcontainers PostgreSQL). 테스트 전용 테이블은 `src/test/resources/db/testmigration`에 둔다.

## 2. 패키지와 모듈 규칙

```
a509.sai42
├── common          공통(응답·오류·인증·로그·멱등·outbox)
├── integration     외부 연동(ai·storage·preview·support는 공통, procurement는 company·notice, 그 밖의 기업 정보 API는 company가 사용)
├── auth · user · company · conversation · collection   BE1: 회원·인증·기업·대화·운영자·기업 수집 작업
├── notice                                              BE2: 공고 수집·구조화·저장·준비
└── analysis · recommendation · reanalysis              BE3: 자격 판정·추천·재분석
```

> 테이블·마이그레이션·클래스 이름의 `be1`·`be2`·`be3`는 위 구분을 뜻한다.

- 다른 모듈의 데이터는 그 모듈이 `{module}/api` 패키지에 공개한 인터페이스로만 조회·요청한다.
- 다른 모듈의 Repository·엔티티를 주입하거나 반환받지 않는다. 입출력은 DTO(record)로 주고받는다.
- 다른 모듈 테이블과 JPA 연관관계(`@ManyToOne` 등)를 만들지 않고 ID 값으로만 참조한다.
- 트랜잭션 전파는 인터페이스 메서드마다 적는다. 무효화는 원 변경과 같은 트랜잭션(REQUIRED), 일괄 `REQUIRES_NEW` 금지.
- `@Transactional`은 같은 클래스 안의 자기 호출에 적용되지 않는다. 트랜잭션이 필요한 메서드는 다른 빈에서 호출한다.

## 3. DB 마이그레이션(Flyway)

- 위치: `src/main/resources/db/migration`
- 파일명: `V{yyyyMMddHHmm}_{담당코드}__{내용}.sql` — 담당 코드 `00` 공통, `01` BE1, `02` BE2, `03` BE3
  - 예: `V202610271000_02__create_notice_tables.sql`
- backend에 병합된 마이그레이션은 수정하지 않고 새 파일로 바꾼다. MR 전에 backend 최신을 받아 같은 버전이 없는지 확인하고, MR 설명에 파일명을 적는다.
- 다른 담당 테이블을 참조하는 FK는 테이블을 먼저 만들고 별도 마이그레이션에서 `ALTER TABLE ... ADD CONSTRAINT`로 등록한다(ERD v4 6.1).
- `ddl-auto=validate`: 엔티티와 스키마가 다르면 앱이 시작되지 않는다.
- 공통 함수 `fn_touch_updated_at()`이 있다. `updated_at`이 있는 테이블은 트리거만 추가한다.

```sql
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON notice FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();
```

## 4. 공통부 사용법

### 응답·오류

```java
return ApiResponse.ok(data);                                   // 성공
return ApiResponse.ok(new CursorPage<>(items, nextCursor, hasNext));  // 목록
throw new BusinessException(CommonErrorCode.STATE_CONFLICT);   // 실패 → API 명세 3.3 형식
```

- 모듈 전용 오류 코드는 `ErrorCode`를 구현한 모듈 enum으로 만든다(예: `notice/NoticeErrorCode`).
- 보안 필터 단계 401·403도 같은 형식이다. 만료 토큰은 `TOKEN_EXPIRED`.

### 인증

```java
@GetMapping("/api/v1/...")
ApiResponse<...> get(@CurrentUser UUID userId) { ... }
```

- 권한은 JWT가 아닌 RDB로 판단한다. 기업 권한은 `company`의 권한 확인 메서드로 검사한다(5장).
- local·test에서는 `X-Dev-User-Id: {UUID}` 헤더로 로그인한 것처럼 호출할 수 있다(dev·prod에서는 동작하지 않음).
- 인증 없이 열어야 하는 경로는 `SecurityConfig`에 추가한다.

로그인 흐름(API 명세 6.1·6.2·6.21, 프런트엔드 연동 기준)

1. `POST /api/v1/auth/email-verifications` → `/{challengeId}/confirmations`로 `emailVerificationProof`를 받는다(local은 응답 `devCode`).
2. `POST /api/v1/auth/signup`(헤더 `Idempotency-Key`) 또는 `POST /api/v1/auth/login` → 본문 `accessToken`, `Set-Cookie: sai42_refresh`.
3. API 호출은 `Authorization: Bearer {accessToken}`(15분). 프런트엔드는 메모리에만 두고 localStorage에 저장하지 않는다.
4. 만료되면 `POST /api/v1/auth/token/refresh`(본문 없음, 쿠키 자동 전송, `credentials: include`). 동시에 여러 번 부르면 한 번만 성공하고 세션이 폐기되므로 프런트엔드는 refresh 호출을 하나로 묶는다(single-flight).
5. `POST /api/v1/auth/logout`은 refresh를 폐기한다. 이미 받은 access 토큰은 만료(최대 15분)까지 유효하므로 프런트엔드가 즉시 버린다.

- refresh 쿠키: HttpOnly, SameSite=Lax, Path=`/api/v1/auth`, Secure(local만 끔), 최대 14일(회전해도 늘지 않음). 계정당 세션 5개, 넘으면 가장 오래된 세션 폐기.
- 로그인 세션·호출 제한은 Redis에 있다. Redis 장애면 로그인·토큰 재발급·로그아웃·인증 메일·가입이 `503 TEMPORARILY_UNAVAILABLE`이다(일반 API 호출은 Redis를 보지 않음).

### 호출 제한

```java
rateLimiter.check(List.of(new RateLimiter.Rule("user", userFp, "document-upload", 10, Duration.ofMinutes(1))));
```

- `common.ratelimit.RateLimiter`: 고정 윈도 카운터(ERD 11.6). 넘으면 `429 TOO_MANY_REQUESTS` + `Retry-After`가 자동으로 나간다.
- 식별자(`userFp` 등)는 원문 대신 목적별 HMAC을 넣는다. 인증 쪽 예는 `auth.AuthRateLimits`.
- 클라이언트 IP는 `request.getRemoteAddr()`를 쓴다(Nginx가 전달한 IP로 바뀌어 있음). `X-Forwarded-For`를 직접 읽지 않는다.

### 엔티티

```java
@Entity
class Notice extends BaseEntity<UUID> {            // created_at만 있으면 CreatedOnlyEntity
    @Id private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "d_notice_status")   // DOMAIN 컬럼은 이름을 꼭 적는다
    private NoticeStatus status;

    protected Notice() {}
    Notice(...) { this.id = IdGenerator.newId(); }  // 앱 발급 UUID v7
    @Override public UUID getId() { return id; }
}
```

- DOMAIN 컬럼에 `columnDefinition`이 없으면 `ddl-auto=validate`에서 `Types#DISTINCT` 오류로 시작에 실패한다.
- 시각은 `Instant`(UTC). 날짜 경계 계산만 `Asia/Seoul`.
- 낙관적 잠금이 필요한 테이블은 `version` 컬럼 + `@Version`.

### 멱등(Idempotency-Key)

컨트롤러(트랜잭션 밖)에서 실행기를 호출하고, 업무 서비스(@Transactional) 안에서 `complete`를 호출한다.

```java
IdempotencyScope scope = IdempotencyScope.of(userId, "POST", request.getRequestURI(), idempotencyKey);
String fileSha256 = RequestHasher.sha256(file.getInputStream());          // 파일 저장 전에 계산
String hash = RequestHasher.builder().add("body", body).addFileHash("file", fileSha256).build();

return idempotencyExecutor.execute(scope, hash,
    claim -> service.create(claim, ...),             // 안에서 idempotencyService.complete(claim, "TYPE", id, 201)
    replay -> queryService.getCurrent(userId, replay.resourceId()));   // 권한 재검사 + 현재 상태
```

### outbox 발송

업무 변경과 같은 트랜잭션에서 outbox 행을 INSERT하고, 발송기는 `OutboxDispatcher`를 상속한다.

```java
@Component
class NoticeOutboxDispatcher extends OutboxDispatcher {
    NoticeOutboxDispatcher(OutboxSupport support, ReanalysisRequestService reanalysis) {
        super(support, "notice_outbox_events");
    }
    @Override protected OutboxDelivery deliver(OutboxMessage message) { /* 재분석 접수 → analysisJobId, disposition */ }
    @Scheduled(fixedDelayString = "${sai42.outbox.dispatch-interval:5s}") void dispatch() { dispatchBatch(); }
    @Scheduled(fixedDelayString = "${sai42.outbox.recover-interval:60s}") void recover() { recoverExpiredLeases(); }
}
```

### 외부 API 호출

```java
RestClient client = restClientBuilder.baseUrl("https://apis.data.go.kr").build();  // 타임아웃·마스킹 로그 자동 적용
UUID callId = apiCallRecorder.start(ApiCallRequest.of("G2B", "BidPublicInfoService", "getBidPblancListInfoServc", params, scope));
try {
    ... 호출·해석 ...
    apiCallRecorder.complete(callId, new ApiCallOutcome.Success(200, resultCode, null, total, returned, null));
} catch (RestClientException e) {
    apiCallRecorder.complete(callId, externalApiFailures.toFailure(e));
    throw externalApiFailures.unavailable();   // 502, 응답에 URL·원문을 넣지 않음
}
```

- RestClient 예외 메시지에는 인증키가 든 URL이 섞인다. 예외를 그대로 로그에 남기지 말고 `ExternalApiFailures`를 거친다.
- 새 외부 API 키 이름은 `sai42.logging.mask.additional-query-params`에 추가하면 로그·기록에서 가려진다.

### 파일 저장소

```java
String key = FileStorage.newKey(StorageArea.NOTICE_ATTACHMENTS, "pdf");
// 업로드 intent(영역·키·시각)를 DB에 먼저 기록한 뒤 저장
StoredFile stored = fileStorage.store(StorageArea.NOTICE_ATTACHMENTS, key, inputStream, contentType);
URI url = fileStorage.createSignedReadUrl(StorageArea.NOTICE_ATTACHMENTS, key, Duration.ofMinutes(5));  // AI 전달용
```

- 삭제는 DB 접근 차단을 먼저 커밋한 뒤 `delete`를 호출하고, 실패하면 재시도 작업으로 남긴다.
- S3 지급 전까지 모든 환경이 local(로컬 폴더) 구현이다.

### 로그

- 모든 로그 줄에 `[req=… job=… event=… dispatch=…]`가 붙는다.
- 스케줄러·워커는 작업 ID를 넣는다: `try (MdcScope scope = MdcScope.with(MdcKeys.JOB_ID, jobId)) { ... }`
- 비밀번호·토큰·인증 코드·문서 원문·민감 증빙은 로그에 남기지 않는다.

## 5. `company` 제공 인터페이스 (`company.api`)

다른 모듈은 `company` 테이블을 직접 읽지 않고 아래 인터페이스를 주입받아 쓴다. 모든 메서드는 `REQUIRED`·`readOnly`로 호출자 트랜잭션에 참여한다.

### 권한 확인 (`MembershipQueryService`)

API마다 아래 중 하나를 명시적으로 호출한다. 권한은 JWT가 아니라 DB의 계정 상태와 현재 기업 연결로 판단한다.

| 메서드 | 통과 | 사용 예 |
|---|---|---|
| `requireAuthenticated(userId)` | ACTIVE 계정 전체 | 공개 공고 목록·상세, 내 정보 |
| `requireOwner(userId, ownerUserId)` | 리소스 소유자 본인 | 본인 저장 목록 조회·해제 |
| `requirePublicViewer(userId, companyId)` | 그 기업의 회원·관리자·관리자 후보 | 기업 공개 프로필, 추천·분석 조회 |
| `requireConnectedMember(userId, companyId)` | 그 기업의 회원·관리자 | 준비·체크리스트, 새 저장, 분석 요청 |
| `requireCompanyAdmin(userId, companyId)` | 그 기업의 관리자 | 가입 승인, 관심 분야 수정 |
| `requireOperator(userId)` | 서비스 운영자(`service_role OPERATOR`) | 운영자 소속 확인·이의제기 처리 |

실제 구현은 `DbMembershipQueryService`(모든 프로필)다. 매 요청 계정 상태(043)와 현재 활성 연결(140)을 읽어 판정하며 잠금은 잡지 않는다.

```java
@PostMapping("/api/v1/companies/{companyId}/preparations")
ApiResponse<...> start(@CurrentUser UUID userId, @PathVariable UUID companyId, ...) {
    membershipQueryService.requireConnectedMember(userId, companyId);
    ...
}

@GetMapping("/api/v1/companies/{companyId}/recommendations")
ApiResponse<...> list(@CurrentUser UUID userId, @PathVariable UUID companyId) {
    PublicViewerAccess access = membershipQueryService.requirePublicViewer(userId, companyId);
    return ApiResponse.ok(recommendationService.list(companyId, access.dataBasis()));  // dataBasis는 이 값만 사용
}
```

| 거절 | 상황 |
|---|---|
| 401 `AUTHENTICATION_REQUIRED` | 계정 없음·탈퇴·정지 |
| 403 `COMPANY_ACCESS_DENIED` | 다른 기업, 가입 승인 대기, 기업 연결 없음 |
| 403 `AFFILIATION_VERIFICATION_REQUIRED` | 같은 기업의 관리자 후보가 회원·관리자 기능에 접근 |
| 403 `ROLE_NOT_ALLOWED` | 같은 기업 일반 회원이 관리자 기능에 접근 |

그 밖의 조회:

- `findCurrentMembership(userId)`: 사용자의 현재 기업 연결(없으면 empty). 데이터 반환 전에는 require* 를 따로 호출한다.
- `hasActiveAdminCandidate(companyId)`: 활성 관리자 후보 존재 여부. 활성 후보 = `ADMIN_CANDIDATE`·연결 미종료·계정 ACTIVE(소속 확인 반려 후보 포함).
- `findAnalysisTargetCompanyIds(dataBasis)`: PUBLIC_ONLY는 활성 후보가 있는 기업, COMPANY_SHARED는 연결된 회원이 있는 기업.

### 기업 프로필 (`CompanyProfileQueryService`)

- `findLatestProfile(companyId, dataBasis)`: 근거 범위별 최신 확정 프로필. 없으면 empty(정보 준비 중). `profileVersion`은 재분석 요청의 `companyProfileVersion`과 같은 값이다.
- `findLatestProfileVersion(companyId, dataBasis)`: 프로필 버전만 조회.
- `findPerformanceRecords(companyId, dataBasis)`: 조달 계약·낙찰, R&D 과제 등 최신 수행 이력. 미수집과 정상 0건을 구분하지 못하므로 분석 입력 고정에는 아래 스냅샷 조회를 쓴다.
- PUBLIC_ONLY는 공개 원천 데이터만 담는다. 항목 키는 `ProfileFields`(항목 사전 v2, `ProfileFields.VERSION`)이며 추가만 하고 이름은 바꾸지 않는다.
- 같은 항목도 범위(`ProfileItem.scope`, ERD 051·054 `scope_json`)가 다르면 다른 항목이다. 예: 회계연도별 매출 `{"consolidation": "OFS", "fiscalYear": 2025}`, 증서별 인증 `{"certNo": ..., "certType": ...}`. 범위가 없는 항목은 빈 맵이다. 같은 항목의 모든 범위 값은 `snapshot.items(field)`로 받는다. `item(field)`는 범위가 없는 항목만 돌려주며, 범위 있는 값만 있으면 빈 값이다(첫 범위 값으로 대신하지 않음). 항목 순서는 표시 순서 → field → 범위 키이고, 같은 (field, scope)는 버전당 1개다. `missingInformation`은 값이 하나도 없는 항목 키만 담는다(특정 연도 누락은 담지 않음). v2에서 추가한 키 11개는 협의 중이다(`ProfileFields` 주석).
- `profileFieldsVersion`은 그 버전을 확정할 때 쓴 항목 사전 버전이다(053 고정본, 같은 revision은 항상 같은 값). `ProfileItem.resolutionStatus`는 `RESOLVED` 또는 `CONFLICT`(같은 범위·기준의 공공 값과 회원 값이 다름, 회원 보완 반영 후 발생)이고, 공공 출처끼리 다른 값은 출처 우선순위로 정해 `RESOLVED`다. `missingFields`는 값이 하나도 없는 공공 수집 항목과 이유다: `SOURCE_NOT_PROVIDED`(출처가 값을 비워 보냄), `NOT_COLLECTED`(미수집·수집 중), `COLLECTION_FAILED`(최종 실패), `NO_RECORD`(정상 조회했지만 자료 없음). `sources`는 `SourceCoverage.source`와 같은 이름이다.

분석 입력 고정용(모두 `revisionId` 기준. 확정 시 저장한 고정본을 그대로 반환하므로 같은 버전은 항상 같은 결과):

- `findProfile(companyId, dataBasis, revisionId)`: 특정 확정 버전. `profileHash`(053) 포함.
- `findPerformanceSnapshot(companyId, dataBasis, revisionId)`: 그 버전에 고정된 수행 이력 + 출처별 수집 상태(`SourceCoverage`, ERD `d_collection_state`). 목록이 비어도 `SUCCEEDED`인 출처만 정상 0건이다. 스냅샷은 `basisAt`(프로필 기준 시각)을 담고, `PARTIAL`이면 `incompleteScopes`(`year:{YYYY}`·`period:{시작일}/{종료일}`·`document:{UUID}`)가 필수다.
- `findEvidenceAvailability(companyId, dataBasis, revisionId, 056 ID 목록)`: 근거별 현재 사용 가능 여부. 조회 허용 범위 밖(없는 ID, 다른 기업·버전, dataBasis 정책 밖)은 `NOT_FOUND`, 범위 안인데 연결 자료(보완 항목·문서)를 지금 쓸 수 없으면 `BLOCKED`. 055 원천 상태는 `sourceStatus`로 따로 준다.
- 수행 이력 금액은 `amountScope`로 판단한다. `COMPANY_SHARE`는 기업 귀속 금액(지분율 재적용 금지), `TOTAL_CONTRACT`는 전체 계약 금액, `UNKNOWN`은 금액 비교에 쓰지 않는다.
- 최종화 경합 잠금 순서는 ERD 5.3을 따른다(기업 행은 `FOR UPDATE`). 조회 메서드는 잠금을 잡지 않으므로 잠금 후 다시 확인한다. 자세한 순서는 `CompanyProfileQueryService` 주석과 `docs/backend/service-rules.md`.
- 실제 값은 `ProfileFinalizer`가 수집 관측(049)으로 확정한다(대표값 정책 `resolution-v1`). PUBLIC_ONLY는 항상, COMPANY_SHARED는 연결된 회원이 있을 때만 만들고 `profileVersion`은 기업 전체에서 하나씩 증가한다. 출처별 수집 상태의 이름은 `{출처}_{도메인}`(예: `NTS_BUSINESS_STATUS`, `G2B_SANCTION`)이고, 미수집 사유는 `IN_PROGRESS`·`NOT_REQUESTED`·`SOURCE_DISABLED`, 실패 사유는 작업 오류 코드다.
- 자동 확정(`ProfileFinalizeWorker`, 10초마다): 마지막 확정 이후 끝난 수집 작업이 있고, 빠른 출처(국세청·금융위·나라장터 업체·제재·국민연금)에 진행 중 작업이 없으며, 마지막 작업이 끝나고 `sai42.profile-finalize.quiet-period`(기본 10초)가 지난 기업을 확정한다. 느린 출처(낙찰·NTIS·특허)는 끝날 때마다 다음 버전을 만든다.
- 공개 정보 정기 갱신(`ProfileRefreshScheduler`): 매일 03:30(KST)에 연결 회원이 있는 기업 중 출처·도메인별 마지막 성공 수집이 주기를 넘은 곳만 수집 작업(mode `REFRESH`, 범위 trigger `SCHEDULED`)을 등록한다. 주기는 국세청 휴·폐업·나라장터 제재 7일, 나라장터 낙찰·NTIS·KIPRIS 30일, 나라장터 업체·금융위 90일, 국민연금은 매월 17일 이후 1회이며 DART는 제외한다. 설정은 `sai42.profile-refresh`(`enabled`, `cron`, `zone`, `max-companies`(하루 최대 기업 수, 기본 200), `nps-day`(기본 17), `interval-days`(도메인별 주기 덮어쓰기))이고 local·test는 `enabled: false`다. 같은 날 다시 실행해도 도메인마다 하루 한 번만 등록한다.
- 확정과 같은 트랜잭션에서 재분석 요청(`company.profile.changed.v1`, trigger `COMPANY_PROFILE_CHANGED`)을 `company_outbox_events`에 남긴다. 근거 범위의 첫 버전은 `ADDED`, 이후 `MODIFIED`이고 `changedResource`는 `{type: COMPANY_PROFILE, id: revisionId, version: revisionNo}`다. 직전 버전과 `profileHash`가 같으면 보내지 않고, PUBLIC_ONLY는 활성 관리자 후보가 있을 때만 보낸다.
- 조달 수행 이력(`records`): 나라장터 용역 낙찰(최근 3년, 대표 낙찰자 건만)과 그 공고의 계약으로 만든다. 계약은 확정 계약번호의 가장 큰 변경 차수를 쓰고, 전체 금액은 총계약금액(0이면 금차 금액)이다. 단독은 전체 금액이 기업 몫(`SOURCE_STATED`), 공동수급은 전체 × 지분율의 원 미만 버림(`COMPUTED_FROM_SHARE`), 지분율이 없거나 계약 전이면 전체 금액만(`TOTAL_CONTRACT`)이다. 수행 이력마다 근거(056)가 1건 연결된다(`sourceType` `G2B_AWARD`, 계약 금액이면 `amountSourceType` `G2B_CONTRACT`).

### 임시 구현 (local·test 전용)

local·test 프로필에서만 동작한다(dev·prod에는 없어 헤더가 무시된다). 아무것도 DB에 저장하지 않고 판정만 바꾼다.

- 권한 확인(`TemporaryMembershipQueryService`): 요청에 `X-Dev-Company-Role` 헤더가 **있을 때만** 개발용 기업 `00000000-0000-4000-8000-000000000042`(`sai42.dev-stub.company-id`)에 그 역할로 연결된 것처럼 판정한다.
  - 값: `ADMIN`, `MEMBER`, `ADMIN_CANDIDATE`, `NONE`(가입 승인 대기), `UNLINKED`, `OPERATOR`(운영자, 기업 연결 없음)
  - 헤더가 있으면 계정은 활성으로 본다(DB에 없는 테스트 사용자도 통과). 다른 companyId는 403이다.
  - **헤더가 없으면 실제 구현으로 판정한다.** local에서 가입·로그인한 사용자는 실제 연결 기준이고, DB에 없는 사용자는 401이다.
  - 요청 밖 조회(활성 후보 존재, 분석 대상 기업)는 항상 실제 데이터로 판단한다.
- 기업 프로필(`TemporaryCompanyProfileQueryService`): 개발용 기업의 샘플을 돌려준다(실제 구현은 프로필 자동 구축).

```http
GET /api/v1/companies/00000000-0000-4000-8000-000000000042/recommendations
X-Dev-User-Id: 11111111-1111-1111-1111-111111111111
X-Dev-Company-Role: ADMIN_CANDIDATE
```
