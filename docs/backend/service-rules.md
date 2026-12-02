# 서비스 코드로 옮긴 DB 규칙 목록

ERD v4의 트리거·프로시저 규칙 중 **상태 전이·소속 검사·불변성·최종화·무효화**는 서비스 코드로 구현한다.
DB에는 테이블·CHECK·FK·UNIQUE·부분 UNIQUE·인덱스·확정 DOMAIN을 그대로 두어 마지막 방어선으로 쓴다.

- 각 담당은 자기 테이블에서 서비스로 옮긴 규칙을 해당 테이블 마이그레이션과 같은 변경에서 이 문서에 추가한다.
- 행이 아직 없는 경합(최초 관리자 등)은 `@Version`으로 막을 수 없다. 부모 행 잠금(`SELECT ... FOR UPDATE`)·advisory lock·부분 UNIQUE 중 하나 이상을 명시한다.
- 아래 묶음은 서비스로 옮겨도 같은 트랜잭션을 유지한다: 문서 삭제·권한 회수 + 분석 무효화, 기업 정보 변경 + outbox 등록, 공고 저장·정정 + outbox 등록, 공고 취소 + 분석 무효화.
- "구현 위치"의 클래스는 해당 기능 구현 시 이 이름으로 만든다(예정 표시). 이름이 바뀌면 이 문서를 같이 고친다.

## DOMAIN 적용·전환 원칙

- ERD에 값 목록이 있는 사전은 "잠정"·"제안"이어도 DOMAIN으로 만든다. **DB 제약을 둔 것이지 업무 정책이 확정된 것은 아니다.**
- 값 목록이 없는 사전(070 `company_role`, 082 `sanction_type`, 093 `publicity_status`, 094 `classification_type`, 095 `relation_type`)은 임시 text 컬럼으로 두고 NULL·DEFAULT·UNIQUE는 ERD 그대로 유지한다(093은 `NOT NULL DEFAULT 'UNKNOWN'`). 070 `company_role`은 R&D 참여 역할이며 140 기업 회원 권한 역할과 다르다.
- 변경은 이미 적용된 마이그레이션을 고치지 않고(Flyway checksum) 후속 마이그레이션으로 한다.
  - 잠정 값 변경: 같은 마이그레이션에서 기존 값을 `UPDATE`로 정제한 뒤 `ALTER DOMAIN ... DROP CONSTRAINT` → `ADD CONSTRAINT`. `ADD CONSTRAINT`가 기존 행 전체를 검증하며 위반 시 마이그레이션이 실패한다.
  - 임시 text → DOMAIN: 원천값→사전값 매핑 `UPDATE`로 정제한 뒤 `ALTER COLUMN ... TYPE d_x`. 기존 행 전체를 검증한다.
- 전환 시점: 기업 프로필 자동 구축(원천 매핑 확정) 작업.

| 항목 | 내용 |
|---|---|
| 규칙 | ERD 원래 규칙 |
| ERD 근거 | 테이블 번호와 원래 트리거·프로시저 이름 |
| 구현 위치 | 서비스 클래스·메서드 |
| 트랜잭션 | 원 변경과 같은 트랜잭션인지 |
| 잠금 | 부모 행 FOR UPDATE / advisory lock / UNIQUE·부분 UNIQUE / @Version |
| 검증 테스트 | 테스트 클래스·시나리오(동시성 규칙은 두 요청 동시 실행 포함) |

## BE1

### 가입 이메일 인증 (151 email_verification_challenges, ERD 2026-10-28 반영)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 이메일당 미소비 challenge 1건. 새 발급은 유효한 VERIFIED면 409 STATE_CONFLICT, 60초 안이면 429, 그 외(ISSUED·LOCKED·만료)는 기존 행을 지우고 새로 만든다 | 11.4.2-1, API 6.1 | `EmailVerificationService.issue` | 발급 트랜잭션 | 행 FOR UPDATE + 부분 UNIQUE(동시 최초 발급) | `EmailVerificationServiceTest` |
| 재발송은 ISSUED만. codeVersion+1, 이전 코드 무효, 실패 횟수·절대 수명 유지. LOCKED는 재발송으로 풀리지 않음 | 11.4.2-2 | `EmailVerificationService.resend` | 재발송 트랜잭션 | 행 FOR UPDATE | 이전 코드 거절·실패 횟수 유지 |
| 확인 실패는 실패 횟수를 커밋한 뒤 422, 5번째 실패에서 LOCKED·409. 맞으면 VERIFIED + proof(HMAC 저장) | 11.4.1 | `EmailVerificationService.confirm` | 판정 커밋 후 오류 | 행 FOR UPDATE | 4회 실패 후 횟수 4·5번째 잠금, 동시 확인 1건 |
| 가입 여부 비노출(2026-11-12): 가입 인증 발급·재발송은 이미 가입된 이메일(탈퇴 제외)도 challenge를 만들고 같은 201, 코드 대신 이미 가입 안내 메일(sendAlreadyRegistered). 두 경우 모두 요청 안에서 메일 한 통이라 응답 시간·502가 같다. 코드가 누구에게도 가지 않아 가입(6.2)에 닿지 않는다 | API 6.1 | `EmailVerificationService.issue·resend`(Delivery) | 발급 커밋 후 발송 | 행 FOR UPDATE | `EmailVerificationServiceTest`, `EmailVerificationMailFailureTest` |
| 저장 후 발송, 발송 실패 시 그 codeVersion이 현재일 때만 코드 만료 시각을 지금으로 당김(ISSUED는 다이제스트 유지, 151 CHECK) + 502(가입 인증만. 비밀번호 재설정은 아래처럼 응답 그대로) | 11.4.2-3, 151 | `EmailVerificationService.deliver` | 발급 커밋 후 발송, 무효화는 별도 트랜잭션 | 행 FOR UPDATE | `EmailVerificationMailFailureTest` |
| 가입 소비는 가입 트랜잭션 안에서만(MANDATORY): VERIFIED·이메일·proof·10분·미소비 확인 후 consumed_at. 가입 롤백 시 소비도 롤백 | 11.4.2-5~7(RDB 전환으로 키 삭제 규칙 대체) | `EmailVerificationService.consumeForSignup` | 가입 트랜잭션 | 행 FOR UPDATE | 롤백 시 미소비·재소비 거절 |
| 이메일·코드·proof 원문 미저장(HMAC), 인증 코드 로그 금지, devCode는 local·test만(dev·prod에서 켜면 기동 실패) | 11.4.1, 11.10 | `EmailVerificationCrypto`, `VerificationMailConfig` | - | - | 원문 미저장·dev 프로필 기동 실패 |
| 용도(2026-11-12): SIGNUP(가입)·PASSWORD_RESET(재설정). 모든 조회(확인·재발송·proof 확인·가입 소비)가 이메일과 용도를 함께 확인해 다른 용도의 코드를 쓸 수 없음. 메일 제목·본문은 용도로 고름 | 151, API 6.1·6.19B | `ChallengePurpose`, `EmailVerificationChallenge.belongsTo`, `VerificationCodeSender.send(purpose, …)` | - | 행 FOR UPDATE | `PasswordResetApiTest`(용도 분리), `EmailVerificationSchemaTest` |
| 비밀번호 재설정: 활성 계정에만 메일, 없는·탈퇴·정지 계정도 같은 응답(challenge는 만들고 코드는 아무에게도 안 보냄). 메일은 커밋 뒤 전용 실행기(스레드 2·대기 100, VerificationMailDispatcher, async-mail)로 보내 응답 시간이 같고, 발송 실패·대기열 거절은 그 코드만 무효화하고 201 그대로(2026-11-12). 완료는 정책 검사(시도 안 셈) → 코드 확인·소비와 활성 계정 잠금 후 비밀번호 저장을 한 트랜잭션(틀린 코드는 실패 횟수 커밋 후 422, 5번째 LOCKED, 계정이 사라졌으면 소비 후 EXPIRED) → 커밋 뒤 모든 세션 끊기(실패는 경고). 호출 제한은 가입 인증과 같은 한도를 action password-reset-send·verify로 따로 셈 | 151·043, API 6.19B | `PasswordResetService`, `EmailVerificationService.consumePasswordResetCode`, `VerificationMailDispatcher`, `AuthRateLimits` | 확인·저장 한 트랜잭션 | challenge·users 행 FOR UPDATE | `PasswordResetApiTest`, `EmailVerificationMailFailureTest`, `VerificationMailDispatcherTest` |
| 절대 수명(30분) 지난 행 정리 | - | `EmailVerificationCleanupJob` | 정리 트랜잭션 | - | 31분 뒤 삭제 |
| DB 제약(151): ISSUED만 코드 보유·실패 5회 미만, VERIFIED만 검증 값 보유, LOCKED ⇔ 실패 5회, 만료 시각 ≤ 절대 수명, proof ≤ 확인+10분, 소비는 proof 만료 전. 잠금 기준이 DB에 5로 고정되어 max-failures는 5만 허용. 최초 발급 경합은 부분 UNIQUE(진 쪽 429), 만료 판정은 앱 Clock 기준(ERD는 DB 시각 권장) | 151 | 마이그레이션 `V202610291900_01`, `AuthProperties` | - | - | `EmailVerificationSchemaTest` |

### 로그인 세션 (Redis, ERD 11.5)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 세션 Hash `auth:{generation}:{u:userId}:session:{sid}`와 사용자 세션 목록(ZSET), 값은 문자열·epoch ms. TTL = 로그인+14일, 회전·조회로 연장하지 않음 | 11.5.2·11.5.3 | `LoginSessionStore` | Redis Lua(같은 사용자 hash tag 키만) | Lua 원자 실행 | `LoginSessionStoreTest` 저장 형식·TTL |
| refresh `v1.{userId}.{sid}.{256bit 난수}`, Redis에는 난수 SHA-256만. 원문 저장·로그 금지. MAC 비밀값 없음 | 11.5.1 | `RefreshToken` | - | - | 원문 미저장, 형식 오류 파싱 거절 |
| 계정당 세션 5개. 로그인 시 만료 member 제거 → 초과분 오래된 세션 폐기 → 새 세션 등록. 읽은 목록이 그사이 바뀌면 RETRY(최대 3회) | 11.5.3 | `LoginSessionStore.create` | Lua | 목록 비교 후 쓰기 | 6번째 로그인 시 첫 세션 폐기, RETRY |
| 회전: 현재 digest와 같으면 교체·rotationNo+1, 직전 digest·유예 기한(회전 시각 + `refresh-reuse-grace` 20초) 저장. 다음 토큰 난수 = HMAC(회전 키, 직전 난수), 회전 키는 EMAIL_VERIFICATION_SECRET에서 파생. 유예 안의 직전 refresh는 세션을 바꾸지 않고 같은 다음 토큰을 다시 계산해 줌(현재 digest와 같을 때만, 아니면 지우지 않고 401). 그 밖의 과거 refresh(유예 지남·두 단계 이전)는 재사용으로 보고 세션 폐기. 세션 없음·userId/sid 불일치는 아무것도 지우지 않음. 절대 수명 경과는 폐기. 로그아웃은 현재 refresh와 유예 안 직전 refresh로 폐기(2026-11-13) | 11.5.4 | `LoginSessionStore.rotate`·`revoke`, `RefreshToken.rotate` | Lua | Lua 원자 비교·교체 | 유예 안 같은 토큰 재발급, 동시 회전 모두 같은 토큰, 유예 지남·두 단계 이전은 폐기 후 최신 토큰도 무효, 위조 토큰 무영향 |
| 로그인 실패는 원인 무관 401 LOGIN_FAILED, 없는 계정도 더미 BCrypt 비교. ACTIVE만 로그인. 세션 저장 실패면 토큰 미발급(503)·last_login_at 미갱신 | 11.5.4, API 6.21 | `LoginService` | last_login_at만 짧은 트랜잭션 | - | `AuthTokenControllerTest` 세 실패 같은 응답 |
| 로그인 전 이전 세션 정리(2026-11-16): 요청 refresh 쿠키가 있으면 계정 확인 뒤·새 세션 생성 전에 그 세션 폐기(로그아웃과 같은 Lua: 현재·유예 안 직전 refresh일 때만). 다른 계정 쿠키도 폐기. 쿠키 없음·형식 오류·세션 없음은 무시, 로그인 실패면 폐기 안 함, 이 정리의 Redis 오류는 WARN만 남기고 로그인 계속 | 11.5.4, API 6.21 | `AuthTokenController.login`, `LoginService`, `SessionTokenService.revokePrevious`, `LoginSessionStore.revoke` | - | Lua | 재로그인 시 이전 쿠키 401, 7번 재로그인해도 다른 기기 세션 유지, 실패 시 유지, 다른 계정 쿠키 폐기, `LoginSessionStoreUnavailableTest` |
| 공개 경로는 Bearer 헤더를 읽지 않음(2026-11-17): permitAll과 같은 공개 경로 판단(`PUBLIC_PATHS`)이면 토큰 없음으로 보고 컨트롤러까지 보낸다. 만료 access가 붙은 refresh·로그인·로그아웃이 Bearer 필터에서 401이 되던 문제를 막는다. 그 밖의 경로는 헤더를 그대로 검증 | API 3.1·6.21 | `SecurityConfig.publicPathsWithoutBearer` | - | - | 만료 헤더 refresh 200·로그인·로그아웃(`AuthTokenControllerTest`), 공개 경로 도달·보호 경로 TOKEN_EXPIRED(`SecurityIntegrationTest`) |
| 로그아웃 원인 로그(2026-11-16, INFO, 응답은 그대로): refresh 거절 `reason`(COOKIE_MISSING·COOKIE_MALFORMED·SESSION_NOT_FOUND·EXPIRED·REUSED·ACCOUNT_INACTIVE), 세션 한도로 밀어낸 세션(수·sid 앞 8자·한도), 로그인 전 정리한 세션. 남기는 값은 사용자 ID와 sid 앞 8자뿐이고 쿠키 원문·난수·digest·이메일·IP는 남기지 않음 | 11.5.4 | `SessionTokenService.refresh`·`revokePrevious`, `LoginSessionStore.tryCreate` | - | - | 로그 문구 확인 + 쿠키 값·전체 sid 미포함(`AuthTokenControllerTest`, `LoginSessionStoreTest`) |
| refresh는 무효·만료·재사용·형식 오류·비활성 계정 모두 401 REFRESH_TOKEN_INVALID + 쿠키 삭제. 비활성 계정이면 그 세션 폐기 | 11.5.4, API 6.21 | `SessionTokenService.refresh`, `AuthTokenController` | - | - | 정지 계정 refresh 거절·세션 정리 |
| 로그아웃은 현재 refresh일 때만 세션 삭제, 없어도 204. Redis 장애면 503이고 쿠키도 유지(서버 폐기 전 완료 응답 금지). access는 만료(최대 15분)까지 유효 | 11.5.4·11.5.5, API 6.21 | `SessionTokenService.logout` | Lua | - | 로그아웃 반복 204, 로그아웃 후 refresh 401 |
| 일반 API 요청은 Redis 세션을 보지 않고 JWT(iss·aud·exp)와 RDB 계정 상태로 판단. JWT에 sid·authGeneration claim | 11.5.1·11.5.5 | `JwtConfig`, `MeController` | - | - | aud 불일치 401, 정지 계정 /users/me 401 |
| 가입 커밋 후 자동 로그인. 세션 생성만 실패하면 201 + AUTO_LOGIN_FAILED(토큰 없음), 같은 멱등 키 재요청 시 세션 재시도 | API 6.2 | `SignupService.autoLogin`, `SignupController` | 가입 트랜잭션 밖 | - | `SignupIntegrationTest` |
| 가입 약관 동의(2026-11-10): agreedPolicyDocumentVersionIds(null→빈 목록·중복 제거, 비어 있으면 멱등 해시에 넣지 않아 동의 칸이 생기기 전 해시와 같음)는 모두 지금 적용 중인 버전이어야 하고(아니면 422 POLICY_VERSION_OUTDATED), 스위치 sai42.policy.consent-required(SIGNUP_CONSENT_REQUIRED, 기본 false)가 켜져 있으면 지금 적용 중인 필수 약관 전부에 동의해야 한다(아니면 422 POLICY_CONSENT_REQUIRED, fieldErrors reason = 빠진 policyType). 사전 검사는 비밀번호 정책 다음·이메일 증명 전(트랜잭션 밖, 빨리 실패). 외부 조회 사이에 약관이 바뀔 수 있어 계정 생성 직후 같은 트랜잭션에서 기록 시각 하나로 다시 검사하고 같은 시각으로 AGREED 한 문장 기록(순번 = 사용자 마지막 순번 + 받은 순서, request_id = RequestIdContext.currentOrSystem()). 재검사 실패는 가입 전체 롤백·멱등 실패 | 144, 145, API 6.2 | `PolicyConsentService.requireSignupConsents`·`recordSignupConsents`, `SignupService`, `SignupController.requestHash`, `PolicyDocumentRepository.insertEvents` | 사전 검사는 밖, 재검사·기록은 가입 트랜잭션(MANDATORY) | 새 계정이라 다른 동의 없음 | `PolicyConsentApiTest` |
| 알림 메일 수신 동의(6.22, 2026-11-10): 알림 메일 약관(EMAIL_NOTIFICATION) 동의 이력 중 마지막 사건이 AGREED면 동의, 버전은 따지지 않음(철회할 때까지 유효). 동의는 지금 적용 중인 알림 메일 약관 버전만(아니면 422 POLICY_VERSION_OUTDATED, 버전 없음 422 VALIDATION_ERROR), 철회는 마지막 동의 버전으로 WITHDRAWN. 요청 검사를 먼저 하고, 통과한 뒤 이미 같은 상태면 기록하지 않음. 버전 누락은 잠금 전, 지금 버전 여부는 계정 행을 잠근 뒤의 시각(=기록 시각)으로 검사. 잠근 뒤 활성 계정·운영자 제외를 다시 확인하고 읽고 기록해 겹친 요청도 한 번만(잠금 대기 중 탈퇴면 401, 새 약관 시행이면 옛 버전 422). 요청 ID(X-Request-Id)는 추적용, 유일 제약 없음. 설정 version과 무관. 알림 발송(207)도 같은 판단 | 145, 146, API 6.22 | `PolicyConsentService.emailNotificationConsent`·`changeEmailNotificationConsent`, `NotificationPreferenceService.changeEmailConsent`, `PolicyDocumentRepository.findLatestEvent` | 동의·철회 트랜잭션 | users FOR UPDATE | `EmailConsentApiTest` |
| 약관 조회(6.23): 종류마다 effective_at이 지났고 은퇴하지 않은 것 중 가장 최근(DISTINCT ON), 로그인 없음(SecurityConfig 공개 GET). 본문 조회는 은퇴 버전도 준다. 게시 버전은 retired_at 한 번 말고는 DB 트리거로 수정·삭제 거절, 동의 이력은 추가 전용. 버전은 마이그레이션으로만 넣는다. 운영 앱 역할(sai42_app)은 144 SELECT만, 145 SELECT·INSERT만(after-migration-grants.sql이 공통 GRANT 뒤 회수, Migrate.java가 검사) | 144, 145, API 6.23 | `PolicyDocumentController`, `PolicyDocumentRepository.findCurrent`·`find`·`findEvents` | 읽기 | - | `PolicyConsentApiTest`, `Be1CoreSchemaTest`, `PolicyConsentDeployGrantsTest` |
| refresh 쿠키 HttpOnly·SameSite=Lax·Path=/api/v1/auth·Secure(local만 끔), Max-Age = 세션 남은 절대 수명 | 11.5.5 | `RefreshCookies` | - | - | 쿠키 속성 확인 |

### 호출 제한 (Redis, ERD 11.6)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 고정 윈도 키 `rl:{dimension:subjectFp}:{action}:{windowSeconds}:{windowId}`, INCR와 최초 만료(윈도 끝+5초)를 Lua 한 번으로. 일 단위 윈도는 KST 자정 | 11.6.1 | `RateLimiter` | Lua | Lua 원자 실행 | `RateLimiterTest` 만료·KST 경계 |
| 차원별 독립 카운트, 하나라도 넘으면 429 + Retry-After(윈도 끝까지). 먼저 올린 카운터는 되돌리지 않음. Redis 장애 503 | 11.6.2 | `RateLimiter` | - | - | 다른 차원 카운터 유지 |
| 식별자는 EMAIL_VERIFICATION_SECRET에서 차원별 파생한 HMAC 128bit(원문 미저장). 별도 비밀값 전환은 팀 보안 정책 결정 시 `AuthRateLimits`만 수정. 같은 비밀값에서 refresh 회전 키도 파생하므로(`LoginSessionStore`, 2026-11-13) 비밀값 교체 영향은 ERD 11.10.3을 따른다 | 11.3.1 | `AuthRateLimits` | - | - | `AuthRateLimitsTest` |
| 인증 메일 발송: 이메일 KST 일 10회·IP 1시간 30회(60초 간격은 151 resend_available_at). 코드 확인: 이메일 10분 20회·IP 10분 100회 | 11.6.2, API 6.1 | `EmailVerificationController` | 서비스 호출 전 | - | `AuthRateLimitApiTest` IP 31번째 429 |
| 로그인: 계정 15분 10회·IP 15분 100회, 계정 존재 여부와 무관하게 시도마다 | 11.6.2, API 6.21 | `AuthTokenController` | 로그인 처리 전 | - | 계정 11번째 429(IP 달라도) |
| 가입 중 기업 확인: challenge 1분 10회·IP 1분 60회·사업자번호 1분 20회, 증명·관심 분야 검사 후 외부 조회 전 | 11.6.2, API 6.2·6.3 | `SignupService`, `BusinessLookupService` | 트랜잭션 밖 | - | challenge 11번째 429(같은 확인 반복은 보관 결과를 써서 국세청 1번) |
| 클라이언트 IP는 Nginx가 붙인 X-Forwarded-For를 Tomcat이 내부망 프록시 기준으로 해석한 값만 사용 | 11.6.2 | `server.forward-headers-strategy: native` | - | - | `ClientIpForwardingTest` |

### 가입 자동 소속 확인 (126 결과 기록, 외부 조회)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 국세청 계속사업자 확인 필수(모든 가입자). 비계속사업자·미등록은 가입 거절, 조회 실패도 가입 거절(계정 미생성). 사업자 확인(6.3)에서 보관한 결과가 있으면 그 국세청 결과를 쓴다(최대 10분 전 값, 그 사이 휴·폐업은 정기 갱신이 7일 주기로 다시 확인) | 126, API 6.2 | `AutoAffiliationVerifier`(판정) → `SignupService`(오류 변환) | 외부 조회는 트랜잭션 밖 | - | `AutoAffiliationVerifierTest`, `SignupIntegrationTest` |
| 관리자가 이미 있는 기업의 가입자는 홈페이지를 조회하지 않는다(결과와 무관하게 관리자 승인 필요). `domainVerified`는 이메일 등록 도메인과 그 기업의 자동 승인 홈페이지 도메인(126 APPROVED·AUTO·일치) 비교로만 기록. 잠금 없이 본 관리자가 잠근 뒤 없으면 롤백 후 홈페이지 조회부터 다시 | API 6.2, 4.1 | `SignupService`, `CompanyOnboardingService` | 외부 조회는 트랜잭션 밖, 판정은 가입 트랜잭션 | companies FOR UPDATE | 관리자 있는 기업 가입 시 금융위·나라장터 미호출 |
| 새 기업 가입은 자동 확인 결과와 관계없이 관심 분야 필수(6.10A 목록 코드만, 기술 분야 1개 이상), 외부 조회 전에 검사하고 058에 가입자를 변경자로 바로 저장. 관리자 후보의 정보 입력 금지 원칙의 예외(기업 생성 시 관심 분야만). 기존 기업 가입이면 무시 | 058·059, API 6.2 | `SignupService`, `InterestFieldCatalog`, `CompanyOnboardingService` | 가입 트랜잭션 | - | 관심 분야 없음 422·비활성 코드 422·산업만 422, 후보도 저장, 변경자=가입자 |
| 정리가 끝난 기업(현재 140 연결 없음 + 최근 156이 DONE이거나 기간 지난 PENDING) 재가입은 새 기업과 같다(2026-11-13): 사업자 확인 NEW_COMPANY·관심 분야 필수·공식 상호 비교. 가입은 기업 잠금 뒤 다시 판단해 기간 지난 정리 먼저(`finishIfDue`, 관리자 후보 경로 포함, 보관 기간 안은 취소하지 않음) → 043 기업명 캐시·`verified_at` 갱신 → 058 저장 → `companyCreated` true, 최초 수집은 연결 때 시작한 것 재사용(`startOrFindInitialBuild`). 재요청 `companyCreated`는 먼저 연결된 사람이 모두 최근 DONE 전에 떠났는지로 판단 | 043·140·156·058, API 6.2·6.3 | `CompanyAbandonmentCleanup.isFreshStart`, `CompanyOnboardingService`, `CompanyOnboardingRepository`, `SignupService`, `BusinessLookupService` | 가입 트랜잭션 | companies FOR UPDATE → 156 FOR UPDATE | `SignupIntegrationTest`·`BusinessLookupIntegrationTest`·`CompanyAbandonmentCleanupTest` 정리된 기업 |
| 정리 전 기록은 새 연결에 보이지 않는다(2026-11-13): 가입 요청 목록은 043 `public_data_reset_at` 전 057 요청 제외, 운영자 가입 회사 목록 가입일·정렬은 `COALESCE(verified_at, created_at)`(커서 = 가입일·id). 운영자 소속 확인 이력(126)은 감사용이라 그대로. 관심 분야 조회 `selectionRequired`는 연결 회원이 보고 058이 0건일 때 true(후보 false) | 057·043·058, API 6.5·6.17A·6.10A | `JoinRequestService.list`, `OperatorSummaryRepository`, `CompanyInterestService` | 조회 | - | `JoinRequestApiTest`·`OperatorSummaryApiTest`·`CompanyInterestApiTest` |
| 관심 분야 변경은 연결된 일반 회원·관리자(CONNECTED, 2026-11-05 일반 회원 허용). 후보·승인 대기는 403. 이미 고른 코드는 비활성이 돼도 유지·삭제 가능, 새로 고르는 코드만 활성. 같은 목록이면 변경·재분석 요청 없음. 바뀌면 058 전체를 지우고 같은 변경자·시각으로 다시 넣은 뒤 같은 트랜잭션에 `INTEREST_INDUSTRIES_CHANGED` outbox. 변경 시각 = max(현재, 직전 변경 + 1µs)라 관심 version이 늘 증가. 조회의 변경자 이름은 CONNECTED만(후보 null, 탈퇴 "탈퇴한 회원") | 058·138, API 6.10A·10.1 | `CompanyInterestService`, `InterestFieldCatalog`, `InterestChangeOutbox` | 변경 트랜잭션 | 기업 행 FOR UPDATE 후 현재 목록 읽고 검사 | `CompanyInterestApiTest` |
| 관심 분야 코드표: 코드 키 불변·재사용 금지, 안 쓰는 코드는 비활성, 의미가 바뀌면 새 마이그레이션으로 버전 올림. v1 = `V202611031500_02` | 059, API 6.10A | 마이그레이션 | - | - | `InterestFieldCatalogApiTest` |
| 홈페이지 출처는 금융위 → 나라장터 순(쓸 수 있는 홈페이지 보유: SW 낙찰 기업 표본 120곳 기준 금융위 26%, 나라장터 59%, 합 63%. 나라장터가 주 출처이지만 응답 편차가 커서(0.1~9초) 금융위 다음에 부름), 등록 도메인(eTLD+1) 일치 시 즉시 중단. DART는 쓰지 않음(AI·SW 낙찰 기업 표본 100곳 중 DART에만 홈페이지가 있는 경우 0곳, 2026-10-28 실측). 플랫폼 도메인·무료 메일은 일치로 보지 않음 | 126 homepage_source, 11.4.3 | `AutoAffiliationVerifier`, `DomainMatcher` | 트랜잭션 밖 | - | 출처 순서·중단·플랫폼 제외 |
| 결과 사유 우선순위: MATCHED → API_ERROR(조회 실패·시간 상한 초과, 실패한 출처가 일치였을 수 있음) → DOMAIN_MISMATCH → HOMEPAGE_NOT_FOUND. 출처별 결과·정책 버전·시각은 verification_basis_json | 126 auto_result_reason | `AutoAffiliationVerifier` | - | - | 4가지 사유 |
| 가입 응답 지연 방지: 연결 2초, 읽기 3초(나라장터만 10초), 홈페이지 조회 전체 상한 13초. 대기 실측: 금융위 일치 약 1.3초, 나라장터까지 가면 약 5~10초 | API 6.2 | `ExternalLookupConfig`, `AffiliationProperties` | - | - | 시간 상한 초과 시 남은 출처 생략 |
| 가입 기업명 검사: 법인 표기·공백·기호 정규화 후 기존 기업은 저장된 기업명(외부 조회 전), 새 기업은 금융위 상호(나라장터 조회 전), 금융위 상호가 없으면 나라장터 상호와 비교. 다르면 422 `COMPANY_NAME_MISMATCH`(올바른 상호 비노출), 비교할 이름이 없으면 입력값으로 진행. 무료 메일도 상호는 조회. 6.3과 6.2 모두 검사(6.3은 선택 API) | API 6.2·6.3, ACC-002 | `SignupCompanyNames`, `BusinessLookupService`, `SignupService` | 트랜잭션 밖 | - | `SignupIntegrationTest`·`BusinessLookupIntegrationTest` 422 경우 |
| 사전 조회 재사용: 6.3이 관리자 없는 기업의 국세청·금융위 결과를 서버 메모리에 보관하고 나라장터를 전용 스레드 풀(2~4, 대기열 100)에서 백그라운드 조회. 같은 challenge·사업자번호·이메일로 6.3을 다시 부르거나 6.2를 부르면 외부 조회 없이 이어 씀(6.2는 남은 나라장터만 기다림). 계속사업자 결과만, 인증 증명 유효시간(10분)까지, 최대 1만 건, 가입 성공 시 삭제. 보관 결과가 없으면 처음부터 조회해 결과는 같음(서버 여러 대에서도 다른 서버의 가입은 다시 조회할 뿐) | API 6.2·6.3 | `SignupLookupCache`, `AutoAffiliationVerifier.begin`·`continueLookup`·`complete` | 트랜잭션 밖 | 나라장터 단계는 Lookup 단위 동기화(한 번만 조회) | `SignupLookupCacheTest`, `BusinessLookupIntegrationTest` 재사용·지연 |
| 모든 외부 조회를 api_call에 기록(호출 실패·원천 오류 코드·해석 실패 구분, 정상 0건은 SUCCESS_EMPTY). 인증키는 기록·로그에서 제거 | 041, ERD 2.3 | `RecordedLookup` | api_call 별도 트랜잭션 | - | `ExternalLookupClientsTest` |
| 가입 전 사업자 확인(API 6.3)은 계정·연결을 만들지 않는다. 순서: 입력 검사 → 이메일 인증 증명·이메일 확인(소비하지 않음, 같은 증명으로 가입 가능) → 기업 확인 호출 제한(가입과 같은 버킷) → 기존 기업 기업명 검사 → 국세청(관리자 없는 기업은 금융위·홈페이지 비교까지, 결과 보관) → 계속사업자일 때만 새 기업 기업명 검사와 잠금 없이 기업·관리자 미리 보기. 국세청 조회 실패는 502, 휴업·폐업·미등록은 상태만 응답(기업 정보 비노출). 관리자 후보 존재는 노출하지 않음(`NO_CONFIRMED_ADMIN`). 판단은 가입 시 다시 함 | API 6.3, ACC-002·003 | `BusinessLookupService`, `EmailVerificationService.checkProof(challengeId, email, proof)` | readOnly(외부 조회는 트랜잭션 밖) | 없음 | `BusinessLookupIntegrationTest` |
| 가입 전 사업자 확인의 기존 기업 상호는 공백 정리 후 첫 글자·마지막 글자만 남기고 가운데는 `***` 고정(1자 `*`, 2자 첫 글자+`*`), 새 기업이면 null | API 6.3 | `CompanyNames.mask` | - | - | `CompanyNamesTest` |

### 계정·기업 연결 (043·140)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 권한은 JWT가 아니라 매 요청 RDB로 판정: 계정 ACTIVE 아니면(없음·정지·탈퇴) 401 AUTHENTICATION_REQUIRED, 이어서 현재 활성 연결(ended_at NULL)로 기업 권한 판정. 다른 기업·연결 없음·가입 승인 대기 403 COMPANY_ACCESS_DENIED, 후보의 회원 기능 403 AFFILIATION_VERIFICATION_REQUIRED, 회원의 관리자 기능 403 ROLE_NOT_ALLOWED, 후보 공개 조회는 PUBLIC_ONLY. 현재 연결은 값만 읽는 projection이라 같은 트랜잭션에서 다시 불러도 DB 최신 값을 본다. 연결 회원이 쓰는 기능(관심 분야·보완값 추가/삭제·자동 수집 제외·사업장 후보·문서 업로드 완료)은 기업 행을 잠근 뒤 연결을 다시 확인한다(내보내기·탈퇴와 겹침 방지) | 140, API 3.1·4.1 | `DbMembershipQueryService` + `MembershipAccessRules`, `CompanyMemberRepository.findCurrentMembership` | 호출자 트랜잭션 참여(readOnly) | 없음(쓰기 경합은 호출 업무가 담당) | `DbMembershipQueryServiceTest` |
| 운영자 확인은 계정 ACTIVE + service_role OPERATOR, 아니면 403 ROLE_NOT_ALLOWED. 기업 연결과 무관 | 043, WBS 1.2.4 | `DbMembershipQueryService.requireOperator` | readOnly | - | USER 거절·OPERATOR 통과 |
| 활성 관리자 후보 = ADMIN_CANDIDATE·연결 미종료·계정 ACTIVE(반려돼도 후보 유지). 분석 대상: PUBLIC_ONLY는 활성 후보가 있는 기업, COMPANY_SHARED는 계정 활성인 CONNECTED 회원·관리자가 있는 기업(중복 제거) | 140, B-1 | `DbMembershipQueryService`, `CompanyMemberRepository` | readOnly | - | 계정 정지·연결 종료 제외 |
| local·test 개발용 역할 헤더(X-Dev-Company-Role)는 있을 때만 판정을 덮어쓰고 저장은 하지 않음. 없으면 실제 구현. dev·prod에는 빈이 없어 헤더 무시 | - | `TemporaryMembershipQueryService`(local·test) | - | - | `TemporaryCompanyApiTest`, `ProdProfileStartupTest`(prod는 실제 구현) |
| 같은 기업에 현재 관리자는 1명만. 최초 관리자 확정 시 관리자 존재를 다시 검사 | 140, 2.2, sp_confirm_company_membership | `MembershipCommandService.confirmFirstAdmin`(가입 경로, 운영자 승인 경로 `AffiliationApprovalService.approve`). 승인 대상은 이미 활성 관리자 후보 행이 있어 새 행 대신 그 행을 올린다(`CompanyMember.promoteCandidateToAdmin`, 140 `uqx_members_one_active`) | 가입·소속 확인 승인과 같은 트랜잭션 | companies FOR UPDATE + 140 `uqx_members_one_current_admin` | `SignupIntegrationTest` 동시 가입 2건 중 1건만 ADMIN, 나머지 JOIN_APPROVAL_PENDING. `AffiliationApprovalServiceTest` 같은 연결 행 승격·동시 승인 1명. DB 제약: `Be1CoreSchemaTest` 관리자 2명 거절 |
| 관리자 후보만 있던 기업에 최초 관리자가 생기면(운영자 승인, 후보 있는 기업에 자동 확인 가입) 공개 프로필 확정판이 있을 때 다시 확정해 COMPANY_SHARED 판·재분석 요청을 바로 만든다(change_reason `FIRST_ADMIN_CONFIRMED`). 이탈 기업 정리 뒤 첫 관리자는 기존 정리 경로(`COMPANY_ABANDONED`)가 같은 일을 한다 | 140, 053, 138, API 4.1·10.1 | `MembershipCommandService.confirmFirstAdmin` → `ProfileFinalizer.finalizeForFirstAdmin` | 관리자 확정과 같은 트랜잭션 | companies FOR UPDATE | `AffiliationApprovalServiceTest` 승인·자동 가입 경로 재확정, 공개 프로필 없으면 재확정 안 함 |
| 최초 관리자 확정 시 같은 기업의 다른 관리자 후보는 가입 승인 대기로 전환하고 가입 요청(source=ADMIN_CANDIDATE_CONVERTED)을 만든다. 진행 중 소속 확인은 SUPERSEDED·서류 파기 intent | 140, 057, 126, API 4.1 규칙 3·4 | `MembershipCommandService.confirmFirstAdmin` | 관리자 확정과 같은 트랜잭션 | companies FOR UPDATE, 140 `ix_members_candidate`로 후보 조회 | `SignupIntegrationTest` 후보 있는 기업에서 확정 시 후보 전환·요청 생성·SUPERSEDED |
| 사용자당 현재 활성 연결 1건. 새 연결은 기존 연결 종료 후 생성 | 140 `uqx_members_one_active` | `MembershipCommandService`, `JoinRequestService.rerequest`, `CompanyMemberService.restore`(되돌리기는 다른 활성 연결이 있으면 409) | 연결 변경과 같은 트랜잭션 | 140 부분 UNIQUE | DB 제약: `Be1CoreSchemaTest` 활성 연결 2개 거절 |
| 연결 종료는 ended_at·end_reason 기록. 종료된 연결의 기업·사용자 ID는 바꾸지 않는다. 사유: JOIN_REQUEST_CANCELLED·REJOIN_REQUESTED(가입 요청), REMOVED_BY_ADMIN(내보내기), USER_WITHDRAWN(탈퇴) | 140 트리거 설명 | `CompanyMember.end`(`JoinRequestService`, `CompanyMemberService.remove`, `MembershipCommandService.leaveForWithdrawal`) | 종료 업무와 같은 트랜잭션 | companies FOR UPDATE, @Version | `CompanyMemberApiTest`, `UserWithdrawalApiTest` |
| 다른 연결 회원(계정 ACTIVE·CONNECTED)이 있는 기업의 관리자는 이전 없이 탈퇴할 수 없다(409 `LAST_ADMIN_WITHDRAWAL_BLOCKED`). 혼자인 관리자는 탈퇴 가능(기업 자료는 보관 기간 뒤 정리, 156) | 140, API 3.5·6.19 | `MembershipCommandService.leaveForWithdrawal` | 탈퇴 트랜잭션 | users FOR UPDATE → companies FOR UPDATE | `UserWithdrawalApiTest` 다른 회원 있으면 409, 혼자면 성공 |
| 회원 탈퇴: 비밀번호 재확인(잠금 전, 틀리면 422 `PASSWORD_MISMATCH`) → 연결 USER_WITHDRAWN 종료, 그 기업의 본인 진행 중 소속 확인 WITHDRAWN(서류 파기 대상), 대기 가입 요청 CANCELLED, 마지막 연결 회원이면 156 정리 대기(PENDING), 본인 AI 대화 내용 파기·CLOSED(2026-11-10), 공고 숨김·열람 기록 삭제(`NoticeUserDataCleanup.deleteForWithdrawnUser`), 본인 가입 요청 메모·반려 사유 NULL·소속 확인 반려 사유 `회원 탈퇴로 삭제됨`·알림 설정·발송 기록 삭제(JPA 변경을 flush한 뒤, 2026-11-10), 계정 WITHDRAWN + 개인정보 즉시 덮어쓰기(이메일 `withdrawn-{id}@deleted.invalid`·도메인 `deleted.invalid`·이름 `탈퇴한 회원`·비밀번호 무작위 해시·최근 로그인 NULL, 2026-11-06) → 커밋 뒤 Redis 세션 전부 폐기(실패는 로그, 재시도 없음)·refresh 쿠키 삭제. 탈퇴 트랜잭션에서 분석 무효화 없음 | 043·140·057·126·115·146·147·156, API 6.19 | `UserWithdrawalService`, `MembershipCommandService.leaveForWithdrawal`, `ConversationPurgeService`, `WithdrawnUserDataRepository`, `User.withdraw` | 탈퇴 트랜잭션(세션 폐기는 커밋 뒤, 비밀번호 해시는 잠금 전) | users FOR UPDATE → companies FOR UPDATE | `UserWithdrawalApiTest` |
| 관리자 이전: 대상은 같은 기업 CONNECTED MEMBER·계정 ACTIVE(자기 자신·대기·종료 409, 다른 기업 404, version 412). 기존 관리자 MEMBER로 내리고 flush한 뒤 대상 ADMIN(관리자 1명 부분 UNIQUE). 155 ADMIN_TRANSFERRED. 멱등 키 선택 | 140·155, API 6.8 | `CompanyMemberService.transfer` | TransactionTemplate | 잠금 전 관리자 확인 → companies FOR UPDATE → 관리자 재확인 | `CompanyMemberApiTest` |
| 회원 선택 목록(2026-11-12, API 6.8B): 기업의 연결 회원·관리자 누구나(requireConnectedMember). 대상은 6.8A 기본 목록과 같고(연결 중 MEMBER·ADMIN, 계정 ACTIVE) 사용자 ID·이름·역할·본인 여부만 준다. 관리자 먼저·이름순(COLLATE "C")·userId, 페이지 없이 상한 500 | 057·043 | `CompanyMemberService.directory`, `CompanyMemberListRepository.findDirectory` | 읽기 | - | `CompanyMemberApiTest`(회원 선택 목록 2개) |
| 회원 내보내기: 연결된 MEMBER만(관리자 409), version 412. 연결 REMOVED_BY_ADMIN 종료 + 155 MEMBER_REMOVED. 계정·기업 자료·AI 대화는 그대로, 분석 무효화 없음. 대상 세션은 건드리지 않음(매 요청 RDB 판정) | 140·155, API 6.8A | `CompanyMemberService.remove` | TransactionTemplate | 위와 같음 | `CompanyMemberApiTest` |
| 되돌리기: 내보낸 지 7일 안(연결 ended_at 기준), 계정 ACTIVE, 다른 활성 연결 없음이면 새 MEMBER 연결(domainVerified 유지) + 155 MEMBER_RESTORED. 이미 되돌렸으면 그 결과(멱등). 불가 409 details.reason EXPIRED·ACCOUNT_INACTIVE·ALREADY_CONNECTED. 내보낸 회원 목록의 restorable은 같은 기준 | 140·155, API 6.8A | `CompanyMemberService.restore`, `CompanyMemberListRepository.findRemoved` | TransactionTemplate | 탈퇴와 같은 순서: 대상 users FOR UPDATE → companies FOR UPDATE → 관리자 재확인 | `CompanyMemberApiTest` |
| 155 추가 전용(INSERT·조회만, 트리거 없음) | 155 | `CompanyMemberEventRepository` | 원 업무와 같은 트랜잭션 | - | DB 제약: `Be1CoreSchemaTest` |
| 내 정보 lastMembership: 활성 연결이 없을 때만 가장 최근 종료 연결(기업·사유·시각)과 canRerequest(그 기업에 현재 관리자 있음) | 140, API 6.21 | `MeController` | readOnly | - | `CompanyMemberApiTest` |
| 내 정보 openVerifications(2026-11-09): 내가 낸 진행 중(DOCUMENTS_REQUIRED·OPERATOR_REVIEW_PENDING·RESUBMISSION_REQUIRED) 소속 확인·관리자 이의제기를 기업 연결과 상관없이 ID 역순(UUID v7이라 최근순)으로, 없으면 빈 배열. 닫힌 이유는 6.6 단건 조회 closeReason | 126, API 6.21·6.6 | `MeController`, `CompanyAffiliationRequestRepository.findOpenByRequester`, `AffiliationVerificationView` | readOnly | - | `MeControllerTest`, `AffiliationVerificationApiTest` |
| 탈퇴 후 같은 이메일 재가입은 새 user ID이며 과거 연결·이력을 넘기지 않는다 | 043 | `SignupService` | 가입 트랜잭션 | 043 `uqx_users_active_email` | DB 제약: `Be1CoreSchemaTest` 탈퇴 후 재가입 허용 |

### 가입 요청 (057)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| PENDING에서만 승인·반려·취소. 이미 끝난 요청을 다른 종료 상태로 덮어쓰지 않는다. 요청 version이 다르면 412 `VERSION_CONFLICT`(먼저 처리됨), PENDING이 아니면 409 `STATE_CONFLICT` | 057 트리거 설명, API 6.5 | `JoinRequestService.decide`, `CompanyJoinRequest.approve/reject``JoinRequestService.cancel`·`CompanyJoinRequest.cancel` | 처리 트랜잭션 | companies FOR UPDATE + @Version | `JoinRequestApiTest` 버전 412·처리됨 409·동시 승인/반려 1건만 성공, 이미 승인·반려·취소된 요청 취소 시 409 `JOIN_REQUEST_NOT_CANCELLABLE`, 취소·승인 동시 1건만 성공 |
| 승인·반려 심사자는 같은 기업의 현재 ADMIN·CONNECTED. 잠그기 전에 확인하고, 기업 행을 잠근 뒤 같은 트랜잭션에서 다시 확인한다(그 사이 관리자 이전·회수) | 057 | `JoinRequestService.decide` + `MembershipQueryService.requireCompanyAdmin` | 처리 트랜잭션(TransactionTemplate) | companies FOR UPDATE | `JoinRequestApiTest` 일반 회원 403 `ROLE_NOT_ALLOWED`, 요청자 본인 403 |
| 요청자 연결이 같은 기업의 활성 `NONE`·`JOIN_APPROVAL_PENDING`이고 계정 ACTIVE일 때만 처리. 아니면 409 `STATE_CONFLICT`(요청은 PENDING 유지). 다른 기업 요청 ID는 404 | 057, 140 | `JoinRequestService.decide`, `CompanyMember.isJoinApprovalPendingFor` | 처리 트랜잭션 | companies FOR UPDATE | `JoinRequestApiTest` 정지·연결 변경 409, 다른 기업 요청 404 |
| 승인은 요청 APPROVED(심사자·시각)와 연결 MEMBER·CONNECTED(joined_at), 반려는 요청 REJECTED(심사자·시각·사유 필수)와 연결 NONE·REJECTED. 반려 연결은 종료하지 않고 재요청 때 종료 후 새 행 | 057, 140, API 4.1 규칙 6·6.5 | `CompanyJoinRequest.approve/reject`, `CompanyMember.approveJoin/rejectJoin` | 처리 트랜잭션 | companies FOR UPDATE | `JoinRequestApiTest` 승인·반려 |
| 가입 요청 목록은 기업 관리자만, 상태별(기본 PENDING) 먼저 온 순서 cursor 페이지(size 1~100). 요청자 이름·이메일(비마스킹)·domainVerified는 페이지 단위로 한 번에 조회 | 057, API 6.5, ACC-006 | `JoinRequestService.list`, `CompanyJoinRequestRepository` | readOnly | 없음 | `JoinRequestApiTest` 목록·필터·cursor·권한 |
| 같은 기업·사용자의 대기 요청은 1건 | 057 `uqx_company_join_requests_pending` | 가입(`MembershipCommandService.requestToJoin`), 재요청(`JoinRequestService.rerequest`, 대기 중이면 기존 요청 200) | 요청 생성 트랜잭션 | companies FOR UPDATE + 부분 UNIQUE | DB 제약: `Be1CoreSchemaTest` 대기 요청 2개 거절, `JoinRequestApiTest` 대기 중 재요청 200 |
| 본인 취소·탈퇴·관리자 선점으로 불필요해진 대기는 CANCELLED(closed_at·close_reason 필수), 심사자 없음. 본인 취소는 남의 요청 404, 사유 REQUESTER_CANCELLED, 이 기업 승인 대기 연결 종료(JOIN_REQUEST_CANCELLED → UNLINKED) | 057, 140, API 6.4 | `JoinRequestService.cancel`, `CompanyJoinRequest.cancel(now, reason)`(탈퇴는 `MembershipCommandService.leaveForWithdrawal`, 이의제기 인정 자동 종료는 `MembershipCommandService.transferAdminByClaim`(사유 ADMIN_CLAIM_ACCEPTED)) | 원인 업무와 같은 트랜잭션 | companies FOR UPDATE | DB 제약: 사유 없는 취소 거절, `JoinRequestApiTest` 본인 취소·404·401 |
| 재요청은 이 기업에 요청 이력이 있는 사용자만(없으면 403). 반려 연결은 종료(REJOIN_REQUESTED)·flush 후 새 연결(uqx_members_one_active), 다른 활성 연결은 409 `STATE_CONFLICT`, 관리자 없음은 409 `JOIN_APPROVAL_UNAVAILABLE`, domainVerified 재계산, 메모 500자 | 057, 140, API 6.4 | `JoinRequestService.rerequest`, `MembershipCommandService.requestToJoin`(메모) | 재요청 트랜잭션 | companies FOR UPDATE | `JoinRequestApiTest` 반려·취소 후 재요청 201, 403·409·404·422 |

### 소속 확인·관리자 이의제기 (126)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 허용 전이: DOCUMENTS_REQUIRED→OPERATOR_REVIEW_PENDING↔RESUBMISSION_REQUIRED→APPROVED/REJECTED, 진행 중 상태에서 WITHDRAWN/SUPERSEDED/EXPIRED 종료 | 126 트리거 설명 | `CompanyAffiliationRequest`: 서류 제출 `submitDocuments`(DOCUMENTS_REQUIRED·RESUBMISSION_REQUIRED만, submitted_at은 처음만, method MANUAL), 종료 `supersede`(최초 관리자 확정)·`withdraw`(요청자 철회·탈퇴)·`expire`(기한). 승인·반려·재제출 요청은 (예정) 운영자 서비스. 다른 업무가 여러 요청을 한꺼번에 닫을 때(첫 관리자 확정·이의제기 인정·탈퇴·관리자 변경)는 `CompanyAffiliationRequestRepository.lockOpen*`로 요청 행을 ID 순으로 잠가 최신 version을 읽는다(운영자 자동 배정이 그사이 version을 올려도 412로 되돌리지 않게, 2026-11-10). 일반 조회 `findOpen*`는 잠그지 않는다 | 처리 트랜잭션 | companies FOR UPDATE 뒤 요청 다시 읽기(닫는 경로는 요청 행 FOR UPDATE), @Version | `AffiliationVerificationApiTest`, `AffiliationDocumentSubmissionApiTest`, `AffiliationExpiryJobTest` |
| 종료된 요청은 변경 거절: 서류 제출 409 `AFFILIATION_VERIFICATION_CLOSED`, 철회 409 `AFFILIATION_VERIFICATION_NOT_WITHDRAWABLE`, 검토 대기에 다시 제출 409 `STATE_CONFLICT` | 126 | `AffiliationVerificationService`(검사 순서: 본인 404 → 종료 409 → 검토 대기 409 → 관리자 후보 403) | 처리 트랜잭션 | companies FOR UPDATE | `AffiliationDocumentSubmissionApiTest` 종료·검토 대기·대체 경합, `AffiliationVerificationApiTest` 종료 요청 철회 |
| 관리자 후보 신청 동작과 140 연결 상태를 같은 트랜잭션에서 맞춤: 서류 제출 → AFFILIATION_IN_PROGRESS, 철회·재신청·만료 → AFFILIATION_REQUIRED(반려 → REJECTED는 운영자 처리에서) | 126, 140, API 4.1 | `AffiliationVerificationService`, `CompanyMember.markAffiliationInProgress·markAffiliationRequired`(활성 ADMIN_CANDIDATE만) | 신청 처리 트랜잭션 | companies FOR UPDATE | `AffiliationVerificationApiTest`, `AffiliationDocumentSubmissionApiTest` |
| 재신청(반려·철회·만료 뒤)은 활성 관리자 후보만, 확인된 관리자가 있으면 409 `STATE_CONFLICT`, 진행 중 요청이 있으면 그 요청(200). 새 요청은 MANUAL, 근거는 `{"source":"REAPPLY","previousRequestId":…}` | 126, API 6.6 | `AffiliationVerificationService.reapply` | 재신청 트랜잭션 | companies FOR UPDATE + `uqx_affiliation_open` | `AffiliationVerificationApiTest` 재신청 |
| 서류 제출은 076 예약(UPLOAD_PENDING, 보존 정책 `affiliation-document-v1`, 영역 `affiliation-documents`) 커밋 → 트랜잭션 밖 저장 → 완료 트랜잭션(076 STORED + 126 제출 항목). 완료하지 못하면 올린 파일 즉시 삭제, 서버 중단 시 076 예약을 정리 작업이 지움. PDF·PNG·JPG만, 파일당 10MB, 원본 파일 이름 미저장 | 076, 126, API 6.6 | `AffiliationDocumentUpload`, `AffiliationVerificationService.completeSubmission`, `DocumentUploadCleanupJob`(저장 위치 접두어로 영역 선택) | 예약·완료 각각 트랜잭션, 저장소는 트랜잭션 밖 | companies FOR UPDATE(완료) | `AffiliationDocumentSubmissionApiTest`, `DocumentUploadCleanupJobTest` 소속 서류 영역 |
| 제출 기한: DOCUMENTS_REQUIRED는 created_at부터 30일, RESUBMISSION_REQUIRED는 reviewed_at(없으면 created_at)부터 14일(설정값). 지나면 그 요청만 EXPIRED(`SUBMISSION_DEADLINE_PASSED`), 후보 연결 AFFILIATION_REQUIRED. 운영자 검토 대기는 만료 없음 | 126, API 6.6 | `AffiliationDeadlines`, `AffiliationExpiryJob`(1시간), `AffiliationVerificationService.expireIfDue` | 요청마다 트랜잭션 | companies FOR UPDATE 뒤 상태·기한 다시 확인 | `AffiliationExpiryJobTest` 30일·14일 경계, 검토 대기 제외, 고른 뒤 제출 |
| 운영자 승인·반려·재제출 요청은 배정된 ACTIVE OPERATOR만. 처리 결과는 141 감사 로그와 같은 트랜잭션 | 126, 141 | `OperatorAffiliationDecisionService`(PATCH: 잠금 → `AffiliationApprovalService.checkReviewPending` → 배정(없으면 맡음, 남이면 409) → 승인 `approveLocked`·반려 `reject`·재제출 `requestResubmission` → `OperatorAuditLogRepository`). 조회·배정 `OperatorAffiliationQueryService`(처음 연 운영자 배정, 상세·원본 열람 감사). 운영자 계정은 `OperatorBootstrap`(설정값 초기 생성) | 처리 트랜잭션 | companies FOR UPDATE + version 비교(412), 배정은 조건부 UPDATE | `OperatorAffiliationDecisionApiTest`, `OperatorAffiliationApiTest`, `OperatorBootstrapTest` |
| 승인으로 관리자가 되는 처리는 최초 관리자 확정 규칙(위 140)을 따른다. 검사 순서: 운영자 403 → 요청 404 → 이의제기 409 → 종료 409 `AFFILIATION_VERIFICATION_CLOSED` → 검토 대기 아님 409 → version 412 → 관리자 있음 409 → 신청자 후보 아님 409. 요청 APPROVED·서류 커밋 뒤 즉시 파기 | 126, 140, API 6.17 | `AffiliationApprovalService.approve` → `MembershipCommandService.confirmFirstAdmin`, `CompanyAffiliationRequest.approve`, `AffiliationDocumentDisposalJob.disposeAfterCommit` | 승인과 같은 트랜잭션(파기는 커밋 뒤) | companies FOR UPDATE 뒤 요청 다시 읽기 | `AffiliationApprovalServiceTest` |
| 기업의 확인된 도메인(가입 요청 domainVerified 비교): 자동 확인 승인의 일치 홈페이지 도메인 또는 운영자 승인 관리자의 회사 메일 등록 도메인(무료 메일·플랫폼 도메인 제외, `verification_basis_json.operatorApproval.confirmedDomain`) 중 가장 최근 값. 승인된 관리자의 domain_verified도 이 기준 | 126, 140, API 6.2·6.5·6.17 | `CompanyAffiliationRequestRepository.findConfirmedDomain`, `DomainMatcher.companyEmailDomain`, `AffiliationApprovalService` | 가입·재요청·승인 트랜잭션 | - | `AffiliationApprovalServiceTest` 회사 메일·무료 메일, `JoinRequestApiTest`·`SignupIntegrationTest` 자동 확인 도메인 |
| 종료 시 민감 서류는 파기 intent(disposal_status PENDING)를 같은 트랜잭션에 기록하고, 커밋 후 저장소에서 삭제·재시도(파기 3단계). 철회·만료는 커밋 직후 바로, 그 밖은 1분마다. 실패 FAILED·1분부터 두 배 최대 1시간 재시도(끝날 때까지). 성공하면 SUCCEEDED, 제출 항목의 storage_ref 제거·disposed_at 기록(종류·해시·회차만 남김). 파일은 076 DELETE_PENDING → 저장소 삭제 → DELETED | 126, 076 | `AffiliationDocumentDisposalJob`, `AffiliationDocumentRepository`(선점·결과 기록, version 올림), `DocumentRepository.markForDisposal`, `DocumentUploadCleanupJob.deleteStored` | intent는 종료와 같은 트랜잭션, 선점·삭제·결과는 커밋 후 | FOR UPDATE SKIP LOCKED 선점 + disposal_lease_token 비교(잠금 5분) | `AffiliationDocumentDisposalJobTest` 철회·대체·탈퇴·저장소 실패 재시도·잠금 중 건너뜀 |
| 자동 확인 출처·도메인 비교 정책·조회 시각을 verification_basis_json에 고정. 홈페이지 출처는 FSC·G2B(G2B는 2026-10-27 추가, ERD 수정 요청). 126 CHECK의 DART 값은 남기되 가입에서는 쓰지 않음 | 126 | `CompanyOnboardingService.join` | 가입 트랜잭션(외부 조회는 트랜잭션 밖) | - | 출처별 일치·불일치·플랫폼 도메인 제외 |
| 관리자 이의제기 신청(2026-11-08): 관리자가 있는 기업만, 신청자는 이 기업 연결 회원·가입 승인 대기·반려 또는 연결 없음(CompanyMember.canClaimAdminOf). 관리자 본인·다른 기업 연결·진행 중 이의제기·관리자 없음 409. 다툼 대상 관리자 previous_admin_user_id 기록. 서류 제출·조회·철회·만료는 소속 확인과 같고 신청자 연결은 바꾸지 않음 | 126, 140, API 6.18·6.6 | `AdminClaimService.apply`, `CompanyAffiliationRequest.adminClaim`, `AffiliationVerificationService`(종류 분기) | 신청 트랜잭션 | companies FOR UPDATE | `AdminClaimApiTest` |
| 운영자 이의제기 반려·재제출: 6.17과 같은 공통 검사(종류 ADMIN_CLAIM)·배정·감사, 신청자 연결 그대로, 반려는 서류 커밋 뒤 파기. 감사 ADMIN_CLAIM_REJECTED·ADMIN_CLAIM_RESUBMISSION_REQUESTED | 126, 141, API 6.18 | `OperatorAffiliationDecisionService.decideAdminClaim` | 처리 트랜잭션 | companies FOR UPDATE 뒤 요청 다시 읽기 | `OperatorAdminClaimApiTest` |
| 이의제기 인정: 분석 무효화(ADMIN_AUTHORITY_REVOKED, COMPANY_MEMBER = 옛 관리자 연결)를 기업 잠금 전에 → 잠금 뒤 요청·옛 관리자 연결·신청자 자격 다시 확인 → 옛 관리자 강등(DISCONNECT면 연결 종료 ADMIN_CLAIM_ACCEPTED)·flush → 신청자 관리자(없으면 새 연결)·가입 요청 CANCELLED·회원 이력 ADMIN_CLAIM_TRANSFERRED → 재확인 보류(158) → 보류 뺀 재확정 + 재분석 ADMIN_AUTHORITY_REVOKED → APPROVED·다른 이의제기 SUPERSEDED·감사 ADMIN_CLAIM_ACCEPTED → 커밋 뒤 서류 파기·세션 정리(DISCONNECT) | 126, 140, 141, 155, 158, 138, API 6.18·10.1·10.2 | `AdminClaimAcceptanceService.accept`, `MembershipCommandService.transferAdminByClaim`, `AdminChangeHolds` | 한 트랜잭션(무효화 실패 503 전체 취소) | 무효화 → companies FOR UPDATE | `AdminClaimAcceptanceApiTest` |
| 관리자가 바뀌면 이의제기 닫기(2026-11-09): 관리자 이전(6.8)·관리자 탈퇴(6.19)로 previous_admin_user_id가 관리자가 아니게 되면 그 사람을 상대로 낸 진행 중 ADMIN_CLAIM을 SUPERSEDED(ADMIN_CHANGED)로 닫고 서류가 있으면 커밋 뒤 파기. 신청자는 새 관리자를 상대로 다시 신청 가능. 첫 관리자 확정·이의제기 인정은 기존 사유로 닫음 | 126, API 6.18·6.8·6.19 | `MembershipCommandService.closeAdminClaimsAgainst`(`CompanyMemberService.transfer`, `leaveForWithdrawal`), `CompanyAffiliationRequestRepository.lockOpenAdminClaimsAgainst` | 이전·탈퇴와 같은 트랜잭션(파기는 커밋 뒤) | companies FOR UPDATE 뒤 요청 행 FOR UPDATE | `AdminClaimApiTest` 위임·탈퇴·자동 배정 겹침 |
| 운영자 목록 기업 이력(2026-11-09): companyId를 주면 그 기업 요청을 ID 역순(최근순)·커서 r.id < 마지막 ID로, status가 없으면 상태 필터 없음. companyId가 없으면 기존(기본 OPERATOR_REVIEW_PENDING, ID 순). 항목에 createdAt·reviewedAt·closedAt·closeReason·reason(rejection_reason). 목록은 감사 이력 없음 | 126, API 6.17 | `OperatorAffiliationQueryService.list`, `OperatorAffiliationRepository.list` | 읽기 | - | `OperatorAffiliationApiTest` |

### 관리자 변경 재확인 (158)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 보류 만들기(이의제기 인정 안): 옛 관리자가 올린 지우지 않은 문서, 그 문서에서 확인된 뒤 고치지 않은 항목(문서 삭제 때 함께 빠지는 항목과 같은 기준, 문서에 묶음), 최신 작성자가 옛 관리자인 ACTIVE 항목. 대상마다 보류 중 하나(부분 UNIQUE, 이미 있으면 그대로) | 158, 050, 075 | `AdminChangeHolds.holdPreviousAdminData`, `DocumentReviewSupplements.findDocumentItems` | 인정 트랜잭션 | companies FOR UPDATE 뒤 | `AdminClaimAcceptanceApiTest` |
| 보류 중 항목은 프로필 확정 대표값에서 빠지고 확정 근거 조회는 BLOCKED("관리자 변경으로 새 관리자의 재확인을 기다리는 항목입니다.") | 158, 050, 055 | `SupplementRepository.findActive`, `DbCompanyProfileQueryService` (`AdminChangeReviewRepository.heldItem`) | - | - | `AdminClaimAcceptanceApiTest`, `AdminChangeReviewApiTest` |
| 새 관리자 유지·삭제(API 6.18A): 기업 관리자만. 유지는 기업 잠금 뒤 관리자·PENDING·version 다시 확인 → KEPT(문서면 묶인 항목도) → 재확정. 삭제는 6.11·6.12B 삭제를 그대로(무효화·재확정·재분석) 부르되, 그 삭제가 기업을 잠근 뒤 관리자·PENDING·version을 다시 확인한다(잠금 대기 중 관리자 교체·같은 version 유지와 겹치면 403·409, 무효화도 되돌림). 이미 정함·묶인 항목 409, version 412 | 158, API 6.18A | `AdminChangeReviewService` | 유지·삭제 각각 한 트랜잭션 | 유지: companies FOR UPDATE / 삭제: 기존 삭제 순서 | `AdminChangeReviewApiTest` 잠금 대기 중 관리자 교체·유지 경쟁 |
| 다른 경로 변경 때 보류 닫기(트리거): 050 DELETED 버전 → 항목 보류 DELETED, 050 새 ACTIVE 버전(작성자 ≠ 옛 관리자) → KEPT, 075 DELETED → 문서·묶인 항목 보류 DELETED. 6.11·6.12B·문서와 함께 지워지는 항목·156 이탈 정리를 모두 덮는다 | 158 트리거 | `V202611081000_01` (`fn_close_admin_change_review_item`·`_document`) | 원 변경과 같은 트랜잭션 | - | `AdminChangeReviewApiTest` |

### 운영자 감사 로그 (141)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 추가 전용. 앱은 INSERT만 하고 DB 트리거가 UPDATE·DELETE를 거절(23000) | 141, tg_append_only | `OperatorAuditLogRepository.record`(INSERT만), `V202611081800_01`(`fn_be1_append_only`·`tg_operator_audit_logs_append_only`) | 운영자 처리와 같은 트랜잭션 | - | `Be1CoreSchemaTest` 감사 이력 수정·삭제 거절 |
| 보유 기간 파기(2026-11-12, 약관·처리방침): 매일 04:20(서울) 파기 함수 fn_be1_purge_expired_retention을 배치(1000)씩 반복(최대 100회, 두 표 모두 배치 미만이면 멈춤). 145는 탈퇴 1년 지난 회원의 동의 기록, 141은 1년 지난 운영 기록만 지운다(기간은 함수 안에 고정, 시각은 DB now()). 보호 트리거는 표 소유자(함수 안)이면서 기간이 지난 행의 삭제만 허용하고 수정은 계속 거절. 실패는 경고 로그만 | 141, 145 | `RetentionPurgeJob`, `RetentionPurgeRepository`, `V202611121500_01` | 함수 호출마다 한 트랜잭션 | 소유자 판단 트리거(앱 우회 불가) | `Be1RetentionPurgeMigrationTest`, `RetentionPurgeJobTest`, `PolicyConsentDeployGrantsTest` |
| 원문 서류·저장 위치·인증 코드·토큰·비밀번호는 before/after에 넣지 않는다(상태·횟수·사유 코드만) | 141 | `OperatorAuditLogRepository`, 각 기록 지점(`OperatorAffiliationDecisionService`·`OperatorDisposalRetryService` 등) | - | - | `AffiliationDocumentDisposalJobTest` 재시도 감사에 저장 위치 없음 |
| 감사 이력 조회(API 6.17C): 서비스 운영자 누구나(감사 열람 권한은 따로 나누지 않음), 운영자·기업·대상·행위·기간 조건, 최신순 cursor(occurred_at, id). 조회 자체도 AUDIT_LOGS_VIEWED(대상 OPERATOR_AUDIT_LOG = 조회자, after = 조건, company_id는 실제 있는 기업만) | 141 | `OperatorAuditLogService`, `OperatorAuditLogQueryRepository`, `OperatorAuditLogController` | 조회·기록 한 트랜잭션 | - | `OperatorAuditLogApiTest` 없는 기업 조회 |
| 접근 거부 기록: 민감 정보 경로(소속 확인 상세·서류 원본·처리, 이의제기 처리·인정, 감사 조회, 파기 재시도)에서 운영자 아님(403, NOT_OPERATOR)·다른 운영자가 맡은 진행 중 요청(409, ASSIGNED_TO_OTHER)을 OPERATOR_ACCESS_DENIED로. 요청 트랜잭션이 끝난 뒤(afterCompletion) 새 트랜잭션으로 남겨 되돌려져도 남고 잠근 기업 행을 기다리지 않음. 기록 실패는 로그만. 목록·요약은 기록 안 함 | 141 | `OperatorAccessAudit` | 요청과 별도(REQUIRES_NEW) | - | `OperatorAccessAuditApiTest` |
| 서류 파기 실패 이력·수동 재시도: 실패 시 못 지운 항목에 disposal_error(STORAGE_DELETE_FAILED·UNEXPECTED_ERROR)·disposal_failed_at, 성공 시 제거. 운영자 상세 disposal, 목록 disposalStatus 필터. 재시도는 끝난 요청의 PENDING·FAILED만 한 문장 선점(next_retry_at 무관, 자동 작업이 먼저 잡았으면 409) + 감사 RETRY_STARTED(attemptId = lease 토큰)를 한 트랜잭션으로 커밋한 뒤 파기, 결과 감사 RETRIED(같은 attemptId, 결과는 이 토큰으로 갱신한 행의 RETURNING 값, 0행이면 leaseLost·409). 시스템 자동 파기는 141에 남기지 않음 | 126, 141, API 6.6·6.17 | `AffiliationDocumentDisposalJob`(`claimForRetry`·`disposeClaimed`·`state`), `AffiliationDisposal`, `AffiliationDocumentRepository`(`markFailed`·`claimForRetry`·`state`), `OperatorDisposalRetryService` | 선점·시작 감사 한 트랜잭션 → 파기(트랜잭션 밖) → 결과 감사 | 기존 선점(FOR UPDATE SKIP LOCKED + lease) | `AffiliationDocumentDisposalJobTest` 실패 기록·상세·필터·재시도(파기 전 시작 감사 커밋)·자동 작업 선점 중 409 |

### 알림 수신 설정 (146)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 로그인한 활성 계정만(기업 연결 무관), 서비스 운영자 403. 행이 없으면 기본값(모두 꺼짐·09:00·3일·version 0). 처음 변경은 INSERT(version 1, 동시 INSERT는 PK로 한 건만 → 412), 이후 version이 같을 때만 UPDATE(다르면 412). 보낸 칸만 바꾼다 | 146 | `NotificationPreferenceService`, `NotificationPreferenceRepository` | 변경 한 트랜잭션 | 조건부 UPDATE(version)·INSERT ON CONFLICT | `NotificationPreferenceApiTest` |
| 아침 발송 시각 06:00~22:00·30분 단위, 마감 알림 0~30일, 시간대 Asia/Seoul. 일수·version은 JSON 정수만(소수를 잘라 받지 않도록 JsonNode로 받아 검사). 앱에서 422, DB CHECK로도 거절 | 146 | `NotificationPreferenceService.validate`, `V202611082300_01` | - | - | `NotificationPreferenceApiTest` 422, `Be1CoreSchemaTest` 알림 설정 CHECK |
| 설정은 이메일 수신 동의를 대신하지 않고 이 기능만으로 메일을 보내지 않는다(동의 145·발송 147은 별도) | 145·146·147 | 수신 동의(6.22 email-consent), 발송은 아래 행 | - | - | - |
| 알림 메일 발송(6.22, NTF-002, 2026-11-10): 30분마다(서울 06~22시) 설정 켬 + 수신 동의 사용자의 대상을 골라 147에 QUEUED(중복 방지 키로 한 번). 아침 요약은 고른 시각 뒤 하루 한 번 숨긴 공고를 뺀 추천 상위 3개+개수(추천 요약, 없으면 CANCELLED NO_RECOMMENDATIONS), 마감 임박은 마감 서울 날짜-N일~마감 전 저장·활성 준비 공고(중단만 제외), 정정은 저장·준비 시작 뒤 최근 3일 정정 버전이고 서울 평일 09:00~18:00에만 만들고 보냄(밤·주말·대기 중 시간 초과 정정은 다음 평일 09:00). 1분마다 사용자·종류 묶음 단위로 가져가(묶음 advisory 잠금 + SKIP LOCKED, batch-size는 묶음 수) 한 통, 직전 재확인(계정·동의·설정·기업·숨김·공고 취소) 실패는 CANCELLED, 품질 차단은 빼지 않음, 연결·인증 실패와 조회 장애는 재시도(3번, 추천 권한 상실·0건만 취소), 보낸 뒤 기록 실패는 다시 보내지 않음, 보냈는지 모르면 UNKNOWN(재발송 없음), 선점 만료 UNKNOWN, 끝난 행 90일 뒤 삭제. 켰는데 MAIL_HOST·FRONTEND_BASE_URL 없으면 기동 실패 | 145, 146, 147, API 6.22 | `NotificationPlanner`, `NotificationSender`, `NotificationComposer`, `NotificationMailer`, `NotificationTargetReader`(`recommendation` 추천 요약·목록, `notice` 저장·준비 목록(hidden·현재 버전 확정 시각·차수), `notice` 표 직접 조회 없음), `NotificationDeliveryRepository` | 예약 행 단위, 발송은 선점·결과 기록 각각 | 147 FOR UPDATE SKIP LOCKED + lease_token | `NotificationPlannerTest`, `NotificationSenderTest` |

### `company` 모듈 outbox (138)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 업무 변경과 outbox 등록은 같은 트랜잭션. 기록은 `CompanyOutboxWriter`로 하고(요청 본문 = `ReanalysisRequest`), 기록 전에 JPA 변경을 반영한다 | 138, API 10.3 | `CompanyOutboxWriter`, 프로필 확정 `ProfileChangeOutbox`, 관리자 후보 등록 `ProfileChangeOutbox.recordForNewCandidate`(118) | 업무 변경과 같은 트랜잭션 | 후보 등록은 기업 행 FOR UPDATE 뒤 | 업무 롤백 시 outbox 없음, `ProfileFinalizeWorkerTest` |
| 선점·결과 기록은 lease_token이 같을 때만. DELIVERED 이후 payload·식별 컬럼 불변, DELIVERED→QUEUED 역전 금지. DELIVERED는 disposition 필수, 작업 ID는 STALE_IGNORED(연결된 기존 작업 없음)일 때만 없어도 됨(공통 `OutboxDelivery`, 2026-11-06). 공통 `OutboxDelivery`는 공고 전용 OBSERVED(작업 없는 관측)도 작업 ID 없이 받지만 138은 이 트리거를 쓰지 않아 받지 않는다(2026-11-08) | 138 tg_outbox_immutable_after_delivery, 138 ck_co_outbox_delivered | 공통 `OutboxDispatcher`(구현 완료) | 선점·결과 기록 각각 별도 트랜잭션 | FOR UPDATE SKIP LOCKED + lease_token | `OutboxDispatcherTest`, `Be1CoreSchemaTest` 실제 138 전달 |
| `company` 발송기는 재분석 접수 연결부(`ReanalysisRequestGateway`) 빈이 있을 때만 선점한다. 없으면 QUEUED·시도 0 유지 | 138, API 10.1 | `CompanyOutboxDispatcher`, 공통 `OutboxDispatcher.isReady()` | 선점·결과는 별도 트랜잭션 | SKIP LOCKED·lease | `CompanyOutboxDispatcherTest` |
| 전달 상태 조회는 연결 회원만(403), 관리자는 전체·회원은 본인 요청만, 그 밖·없음은 404 | 138, API 6.20 | `ReanalysisDispatchService` | 읽기 | - | `ReanalysisDispatchApiTest` |
| 받는 쪽 미준비(`OutboxNotReadyException`, cause 사슬 포함)는 실패로 세지 않는다: attempt_count 그대로 QUEUED, last_error `NOT_READY <코드>: <원인>`, 다음 시도는 이벤트 나이만큼(최소 10초·최대 30분), 24시간이 넘으면 운영 경고 로그만(FAILED로 닫지 않음). 그 밖의 거절은 시도 상한 뒤 FAILED | 138·139, API 10.3 | 공통 `OutboxDispatcher.recordNotReady`, 대기 계산 `OutboxProperties.notReadyWait`, 판단 `OutboxDispatcher.isNotReady` | 결과 기록은 별도 트랜잭션 | lease_token·DELIVERING 조건부 UPDATE | `OutboxDispatcherTest` |
| FAILED→QUEUED는 운영 재처리 경로만(attempt_count=0, last_error 유지, next_retry_at NULL). 서비스 운영자만, FAILED가 아니면 409·없으면 404, 감사 141 `REANALYSIS_DISPATCH_REQUEUED`(before 상태·횟수·오류, after QUEUED·0). 목록은 본문 없이 상태·기업 조건·최신순, 열람 감사 없음 | 138, API 6.17D | `OperatorReanalysisDispatchService`, 공용 SQL `OutboxRequeue.requeueFailed`(`notice` 139도 사용 가능) | 되돌리기·감사 한 트랜잭션 | FAILED 조건부 UPDATE(`FOR UPDATE`) | `OperatorReanalysisDispatchApiTest`, `OutboxDispatcherTest` |

### 외부 API 호출 기록 (041)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| DELETE 금지, 결과는 IN_PROGRESS 행에만 한 번 기록, 종료 후에는 보관 기한 지난 원문 삭제만 허용 | 041 tg_api_call_no_delete, tg_api_call_update_guard | `ApiCallRecorder`(구현 완료) | 시작·결과 기록 각각 별도 트랜잭션 | 조건부 UPDATE(`call_status = 'IN_PROGRESS'`) | `ApiCallRecorderTest` |

### 멱등 키 (142)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 선점은 별도 트랜잭션 커밋, 완료는 업무 트랜잭션에서 lease_token·version 확인, 만료 키는 재선점 | 142 | `IdempotencyService`(구현 완료) | 선점 별도, 완료는 업무와 같은 트랜잭션 | UNIQUE + lease_token·version 조건부 UPDATE | `IdempotencyServiceTest` |

### 외부 API 수집 작업 (047, COMPANY·NOTICE 공동 사용)

공통 실행부는 `collection`에 있고, COMPANY·NOTICE별 수집 처리와 JSON 세부 구조는 각 모듈이 정한다.

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 선점은 짧은 별도 트랜잭션에서 커밋하고 외부 호출은 트랜잭션 밖. 대상은 QUEUED, 재시도 시각 지난 FAILED, lease 만료 PROCESSING. 선점마다 attempt_count+1·새 lease_token. 작업자는 한 건씩 선점해 실행한다(한 번에 최대 batch-size건, 2026-11-13). 묶음으로 선점하면 앞 작업이 오래 걸리는 동안 뒤 작업의 lease가 연장 없이 만료되기 때문 | 047, 5.2.2 | `SyncJobService.claim`, `SyncJobWorker.runOnce` | 선점 별도(REQUIRES_NEW) | FOR UPDATE SKIP LOCKED | 동시 선점 시 한 워커만 획득, 만료 회수 |
| checkpoint 전진은 페이지 적재·api_call 연결과 같은 트랜잭션. lease_token·PROCESSING·기대 checkpoint가 모두 같을 때만, 다르면 예외로 페이지 저장까지 롤백 | 047, 5.2.2 | `SyncJobService.saveCheckpoint`. 구현 차이: 수집기는 한 단위(구간·단계)를 적재한 트랜잭션을 커밋한 뒤 전진한다. 전진 전에 실패하면 같은 단위를 새 호출로 다시 적재하며, 관측은 추가 전용이고 대표값·수행 이력은 최신 관측 기준이라 결과가 같다 | 페이지 적재와 같은 트랜잭션 | lease_token + checkpoint 조건부 UPDATE | 회수된 작업의 페이지 저장 롤백 |
| complete·fail은 lease_token·PROCESSING 일치 시에만 기록하고 점유 필드를 비운다. 회수된 작업의 늦은 기록은 거절 | 047 | `SyncJobService.complete/fail` | 마지막 페이지와 같은 트랜잭션 가능 | lease_token 조건부 UPDATE | 토큰 불일치 기록 거절 |
| 같은 멱등 키에 다른 jobType·원천·scope·criteria가 오면 충돌. 같으면 기존 작업 반환 | 047 UNIQUE(idempotency_key) | `SyncJobService.enqueue` | 등록 트랜잭션 | UNIQUE | 다른 내용 재요청 충돌 |
| scope·completion_criteria는 생성 후 불변, 완료 후 checkpoint·완료 근거 불변. 범위를 바꾸면 새 작업 | 047, 5.2.2 | `SyncJobService`(수정 메서드 없음) | - | - | 완료 작업 checkpoint 전진 거절 |
| JSON 세부 구조(mode별 필수 키, UUID 호출 존재, 호출의 작업 소속) 검증 | 047, 5.2.2 | (예정) COMPANY: `company` DTO, NOTICE: `notice` DTO | 저장 전 | - | DTO 검증 테스트 |
| 점유 3필드 동시 존재, 성공=수집 완료+완료 근거, 시도 수 ≤ 최대, COMPANY는 원천 연결 필수·NOTICE는 없음 | 047 CHECK | DB 제약 | - | - | `Be1CollectionSchemaTest` |
| NOTICE 완료(`sp_complete_collection`): 완료 증거(ERD 5.2.2: evaluated_at·terminal_api_call_id·terminal_reason·committed_pages/records·unresolved_record_count=0·pending_db_write_count=0·required_outbox_registered=true·source_total_count)가 있을 때만 lease_token·PROCESSING·만료 전 조건으로 SUCCEEDED·`collection_complete=true`·완료 시각 원자 기록 | 047, 5.2.2 | `NoticeSyncJobService.complete` + `CollectionCompletionEvidence`(미처리 0·미반영 0·outbox 등록 true 아니면 생성 거절) | 완료 트랜잭션 | lease_token 조건부 UPDATE | `NoticeSyncJobServiceTest`: 토큰 불일치 거절 / 완료 뒤 재변경 거절 / 증거 검증 | 구현(74 후속, 2026-11-03). 호출 경로 없음(003 적재·outbox 등록 단계 뒤 실행기가 호출). 2026-11-04부터 139는 FINALIZED 전이 때 기록하므로 `required_outbox_registered`는 이 실행이 FINALIZED로 전환한 버전의 139 두 행 기준이며, DRAFT만 만든 실행에는 필요한 139가 없다(BE2 해석·제안, 최종화 조건과 함께 확정) |
| NOTICE 작업(BE2, 2026-11-03 구현): 등록·선점·점유 갱신·실패·회수는 `job_type = 'NOTICE'`로 한정(`NoticeSyncJobService`), 공통 `SyncJobService`는 COMPANY 한정이라 두 실행자가 같은 작업을 선점하지 않음. 조회 범위(실행 직전 24시간, 분 단위)로 멱등 키를 만들어 같은 분의 다중 서버 실행은 작업 1건. HTTP는 트랜잭션 밖(`NoticePageFetcher`, 041 기록), 페이지 반영은 점유 확인(행 잠금) → 취소 판정 → NORMAL만 `OpportunityRegistry.register` → 기대 checkpoint CAS 전진(`commitPage`)을 한 트랜잭션. 종료 규칙 DOCUMENTED_EMPTY_PAGE(빈 페이지 커밋). **관측 완료 ≠ 수집 완료**: 003 적재·outbox 완료 기준이 미구현이라 SUCCEEDED·`collection_complete=true`를 쓰지 않고 `COMPLETION_CRITERIA_UNMET`(FAILED, 재시도 불가)로 닫음. 취소·보류·충돌·거절 건수는 실행 결과·종료 메시지·로그에만(저장 구조 미합의, 임의 키 없음) | 047, 5.2.2, 002 | `NoticeCollectionService`(실행기)·`NoticeCollectionScheduler`(cron `0 0 3 * * *` Asia/Seoul, `integration.procurement.bid-notice.collection.enabled`) | 페이지 트랜잭션(REQUIRED) | lease_token + checkpoint 조건부 UPDATE, FOR UPDATE SKIP LOCKED | `NoticeCollectionServiceTest`(2페이지 이상·중복 행 방지·취소/미지 값 미등록·중간 실패 시 미완료·진행 위치 보존·동시 실행 선점 1회), `NoticeCollectionScheduleTest`(03:00 Asia/Seoul) |

### 기업 수집 관측 (044~046·048·049)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 049 관측값 컬럼(value_raw·value_json·unit·basis_date·scope_json·observation_hash·출처 컬럼) UPDATE·DELETE 금지. 허용: verification_status 갱신, company_id NULL→값 1회 귀속 | 049 트리거 설명 | `SourceRecords.observe`(INSERT 전용, 같은 호출·위치·필드·범위는 한 번). 귀속·상태 갱신 메서드는 아직 없음 | 수집 페이지 트랜잭션 | 조건부 UPDATE(`company_id IS NULL`) | 귀속된 관측의 재귀속 거절 |
| 049 company_id와 company_match_candidate_id가 모두 있으면 후보의 company_id와 같아야 한다 | 049 트리거 설명 | (예정) 기업 수집 서비스 | 관측 저장 트랜잭션 | - | 다른 기업 후보 연결 거절 |
| 049 같은 호출·위치·필드·범위는 한 번만 저장(재처리 멱등) | 049 UNIQUE(scope_key 포함) | DB 제약 + 저장 시 `ON CONFLICT DO NOTHING` | 수집 페이지 트랜잭션 | UNIQUE | `Be1CollectionSchemaTest` |
| 044·048·049 source_ref_json의 api_call_id·record_locator는 같은 행 컬럼과 일치 | 공통 JSON 계약 v3 | `SourceRecords.sourceRef`(같은 값으로 생성) | - | - | 저장 경로 테스트 |
| 국민연금 가입 확인 판정(C26, 인력 평가용 국민연금 인원 유효성·상태 확인. 추천 필수 조건 아님): 현재 상태 조회, 수집 성공 이력 없음 UNKNOWN(실패/미수집), 후보 없음·승인 없음·최신 월 탈퇴 NOT_CONFIRMED, 승인 자료 월이 3개월 넘게 지남 UNKNOWN(DATA_STALE), 그 밖 CONFIRMED. 인원 0명이어도 가입 사업장이면 CONFIRMED. 조회 장애는 예외 | 048·061·047, API 명세 국민연금 가입 확인 절 | `NpsEnrollmentService`, `NpsEnrollmentRepository` | readOnly | - | `NpsEnrollmentServiceTest` |
| 048 승인·거절은 검토자·시각 기록. 확인 결과는 다시 바꿀 수 있고 바꿀 때마다 검토자·시각 갱신, 사람이 확인하면 `reviewed_by_user_id`와 `reviewed_by_ref=user` | 048 | `WorkplaceCandidateService`(국민연금 재조회는 트랜잭션 밖, 다른 승인 후보는 REJECTED). 074 특허는 `PatentCandidateService`(confirmed_by_user_id, 관측은 만들지 않음) | 처리 트랜잭션 | 기업 잠금(`ProfileFinalizer.lockCompany`) | `WorkplaceCandidateServiceTest`, `PatentCandidateApiTest`, DB 제약: `Be1CollectionSchemaTest` |
| 048 국민연금 사업장 후보(NPS_WORKPLACE)는 다시 받아도 쌓이지 않는다(2026-11-06): 그 사업장의 최신 후보(성공한 수집 기준)와 이름·식별 정보·대조 근거가 같으면 그 후보를 쓰고(확인 전이면 자동 승인만 반영), 다르면(다음 달 자료, 같은 달 가입 상태 변경) 새 후보로 남긴다(가입 확인 판정의 월별 근거). 새 후보는 회원의 최신 승인·거절을 이어받는다. 회원이 거절한 사업장은 자동 승인 대상에서 빼고, 회원이 다른 사업장을 승인해 두었으면 자동 승인하지 않는다. 목록(API 6.11B)은 사업장마다 최신 후보 1건 | 048, API 6.11B | `NpsWorkplaceCollector.candidate`, `WorkplaceCandidateRepository.find` | 수집 페이지 트랜잭션 | - | `ProfileCollectorsTest`(같은 내용 다시 받기·다음 달·회원 거절·다른 사업장 승인·실패 수집), `WorkplaceCandidateServiceTest`(기존 중복 목록) |
| 045 확인된 외부 식별자는 원천·종류·값마다 한 기업. KIPRIS_APPLICANT_CODE(특허고객번호)는 KIPRIS 수집이 사업자번호로 조회해 VERIFIED로 저장하며, 다른 기업이 이미 가진 번호면 저장하지 않는다 | 045 부분 UNIQUE | DB 제약, `KiprisPatentCollector` | 수집 트랜잭션 | 부분 UNIQUE | `Be1CollectionSchemaTest`, `KiprisPatentCollectorTest` |

### 기업 원천 관측 (060~065·081~088·096~098)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 065·083·084·085·086·087·088·096·097은 추가 전용. 정정은 새 api_call 관측 행으로 적재하고 UPDATE·DELETE 경로를 만들지 않는다 | tg_observation_append_only | 수집기(`FscCorpOutlineCollector`·`G2bVendorCollector` 등) INSERT만 | 수집 페이지 트랜잭션 | UNIQUE(api_call_id, record_locator, …) | 저장소에 수정·삭제 메서드 없음 |
| 061 고용 스냅샷의 사업장(060)과 후보(048)는 같은 기업 | 061 트리거 설명 | `NpsWorkplaceCollector`(같은 기업으로 생성) | 수집 페이지 트랜잭션 | - | 다른 기업 사업장·후보 연결 거절 |
| 082 sanction_type 등 값 미정 사전(070·082·093·094·095)은 임시 text. 전환 절차는 위 "DOMAIN 적용·전환 원칙" | 2.4.6 미정 사전 | 72에서는 전환 보류(값 사전 미확정). 070 company_role은 `RESEARCH_AGENCY`로 기록 | 전환 마이그레이션 | - | `Be1SourceObservationSchemaTest`, `Be1ContractRndPatentSchemaTest` |
| 관측 행 source_ref_json의 api_call_id·record_locator는 같은 행 컬럼과 일치. 인증키는 raw_values_json에 넣지 않는다 | 공통 JSON 계약 v3 | `SourceRecords.sourceRef`(같은 값으로 생성), `SensitiveDataMasker` | - | - | DB 제약: `Be1SourceObservationSchemaTest` |
| 098 사업자 상태 상세는 같은 기업의 044 확인 결과 하나에만 | 098 복합 FK·UNIQUE | DB 제약 | - | - | `Be1SourceObservationSchemaTest` |

### 계약·R&D·특허·실적 (066~074·089~095·099·100)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 070 연결 대상(093 NTIS 기록·전년도 과제)은 같은 기업이고 project_number·project_year는 093과 일치 | 070 트리거 설명 | `NtisProjectCollector`(같은 기업·093 번호로 생성) | 귀속 트랜잭션 | - | 다른 기업 과제 연결·번호 불일치 거절 |
| 070 previous_year_project_id는 같은 기업의 검증된 연속과제만, 순환 금지(자기 자신은 DB CHECK) | 070 | (예정) R&D 귀속 서비스(체인 조회로 순환 검사) | 귀속 트랜잭션 | 대상 행 FOR UPDATE | A→B→A 연결 거절 |
| 070 VERIFIED 전에는 프로필에 채택하지 않는다. 프로필 frozen_inputs·090에서 참조된 VERIFIED 행은 UPDATE·DELETE 금지(새 observation_version 행으로) | 070 | `NtisProjectCollector`(VERIFIED만 저장, 수정 메서드 없음) | - | - | 참조된 행 수정 거절 |
| 090·092 연결 대상(낙찰 귀속·계약 관계·보완값·R&D·근거)은 실적과 같은 기업 | 090·092 트리거 설명 | `ProcurementProjects`·`ProfileFinalizer`(같은 기업으로 생성) | 통합 트랜잭션 | - | 다른 기업 원천 연결 거절 |
| 093 원천 CorporateRegistrationNumber는 하이픈 없는 10자리 business_registration_no로 정규화 | 093 | `NtisProjectCollector` | - | - | 어댑터 테스트 |
| 089 public_organization_id → 023(BE2) FK는 BE2 병합 후 FK 연결 마이그레이션 | 089 | 후속 마이그레이션 | - | - | `Be1ContractRndPatentSchemaTest`(미연결 확인) |
| 090 원천 4종 중 정확히 하나·원천별 한 번, 074 당사자는 같은 특허, 069 확인된 지분 관계는 귀속 금액 필수 | 090·074·069 제약 | DB 제약 | - | - | `Be1ContractRndPatentSchemaTest` |
| KIPRIS 등록 특허: 사업자번호(하이픈 포함)로 법인 출원인을 조회해 특허고객번호를 045 KIPRIS_APPLICANT_CODE(VERIFIED)에 저장한 뒤 그 번호로 등록 특허(lastvalue=R, 특허만)를 조회. 다른 기업이 이미 가진 번호면 저장하지 않고 경고. 번호가 없으면 특허 조회 없이 작업 SUCCEEDED(0건, 사유 NO_APPLICANT_CODE는 작업 완료 근거에만)이고 회원 직접 입력으로 대체. 500건씩 최대 5쪽(2,500건)이며 넘으면 받은 것까지 저장하고 작업은 FAILED(PAGE_LIMIT_EXCEEDED). 특허마다 049 관측(patent, {applicationNo}). 074 관계는 VERIFIED(예전 이름 검색의 UNVERIFIED는 올림, REJECTED는 유지) | 045·049·074, API 6.9 | `KiprisPatentClient`, `KiprisPatentCollector`, `PatentRecordRepository` | 수집 페이지 트랜잭션 | 045 부분 UNIQUE, 074 UNIQUE | `KiprisPatentCollectorTest` 번호 없음 0건·다른 기업 번호 경고·5쪽 초과 FAILED |
| 프로필 빈 scope `patents` = 가장 최근 성공한 KIPRIS 수집(등록 특허 조회를 부른 작업)의 목록만 확정(PUBLIC_SOURCE_CONFIRMED, 특허마다 근거). 그 수집에 없는 특허는 새 확정에서 빠지고, 회원이 지운 특허(152)·예전 REJECTED도 뺀다. `patentCandidates` 항목은 더 만들지 않는다(v4 이전 확정본에만 남음). 항목 사전 `2026-11-04.v5` | 051·074·152 | `ProfileFinalizer.patentRecords`, `ProfileFields` | 확정 트랜잭션 | 기업 잠금 | `ProfileFinalizerTest` v4 확정본 조회 매핑 |
| NTIS 연구 정보(2026-11-12): 과제 검색 응답의 Goal·Abstract·Effect Full과 Keyword를 093에 원문 그대로 저장(Teaser 미사용). 확정 실적(PerformanceRecord)에는 묶음의 최신 연도 행으로 research(목표·요약, 끝 "..."는 떼고 칸별 잘림 표시, 키워드는 국문 다음 영문 목록, 셋 다 없으면 null)와 agencyKind(기관 이름을 고른 칸: 전문기관 → 관리기관 → 부처)를 넣는다. 기대 효과는 넣지 않음. 프로필 해시에는 둘 중 하나라도 있을 때만 들어가고 수집 시각은 넣지 않아 같은 값 재수집은 해시가 같다 | 093·053, API PerformanceRecord | `NtisProjectClient`, `NtisProjectCollector.research`, `ProfileFinalizer.researchHash` | 수집·확정 트랜잭션 | 기업 잠금 | `NtisProjectCollectorTest`(093 저장·확정 실적·재수집 해시), `PerformanceResearchContractTest` |
| NTIS 연속 과제 묶기: 기준년도마다 다른 과제번호 행을 바로 앞 과제번호(PrePjtId)·SeriesProject로 이어 수행 이력 1건(089 1행, 연도 행마다 090 원천)으로 묶음. 묶음 키는 `NTIS:` + 연결 번호 중 최소 과제번호(길이 → 문자열 비교, 앞자리 0 유지). 089 내부 ID는 이전 묶음 1개와 번호가 겹치면 재사용, 2개 이상과 겹치거나 이전 묶음이 이번 수집에서 여럿으로 나뉘면 CONFLICT로 새 ID. 예전 연도별 키는 재사용하지 않음. 최근 3년 필터는 묶음 단위(행 하나라도 총 종료일이 3년 안이거나 모르면 포함, 수집 대상 선정 기준일 뿐 RFP 실적 인정 계산 아님). linkStatus는 LINKED·CONFLICT·UNKNOWN·SINGLE·POSSIBLE_DUPLICATE(이름·총 기간이 같은 단독 행은 묶지 않음) | 089·090·070, API 6.9 | `NtisSeries`, `NtisProjectCollector`, `PerformanceRecord` | 수집·확정 트랜잭션 | 기업 잠금 | `NtisSeriesTest`(연결·충돌·ID 재사용) |
| NTIS 금액 보류 규칙: 보류 사유(PERIOD_UNKNOWN·PERIOD_OVERLAP·OBSERVATION_CONFLICT·SAME_YEAR_MULTIPLE_ROWS·LINK_SCOPE_UNKNOWN)가 하나라도 있으면 amount null·amountBasis NONE·amountScope UNKNOWN·completeness UNKNOWN으로 두되 원문 행(amountComposition.lines)·근거는 보존. 없으면 연도별 TotalFunds(원 단위) 합(원 미만 버림)·SUM_OF_YEARLY_AMOUNTS·TOTAL_CONTRACT. completeness는 연결 번호 전부 수신 + 모든 행 금액 + 총 기간 종료일 때만 COMPLETE, 그 밖 PARTIAL(진행 중 과제 포함, 정상 0원은 합산). periodStatus는 PERIOD_ENDED·IN_PROGRESS·UNKNOWN(원천 총 기간 TotalEnd 기준, 없으면 UNKNOWN이고 COMPLETE 아님, 실제 완료 여부 아님). SUM_OF_YEARLY_AMOUNTS면 amountComposition 필수 | 089·090, API 6.9 | `PerformanceRecord`(DTO 검증), `ProfileFinalizer` | 확정 트랜잭션 | - | `CompanyApiDtoTest`, `ProfileFinalizerTest` |
| NTIS·KIPRIS 확정 입력은 가장 최근 성공한 수집 작업 하나의 관측만 쓴다(국민연금은 규칙이 달라 별도). 쪽 상한 초과는 FAILED라 SUCCEEDED = 전체 범위이고, 실패한 재수집은 이전 성공 자료를 유지한다(수집 상태 latestAttempt로 따로 표시). 예전 연도별 관측은 남고 새 확정에서만 빠진다 | 047·049 | `ProfileFinalizer` | 확정 트랜잭션 | 기업 잠금 | `ProfileFinalizerTest` |

### 기업 문서 (075~080)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 업로드·조회·보기는 같은 기업의 MEMBER/ADMIN·CONNECTED만. 후보는 거절. 업로드는 저장소 업로드 뒤 완료 트랜잭션에서 권한을 다시 확인 | 075 | `DocumentUploadService`, `DocumentQueryService` + `MembershipQueryService.requireConnectedMember` | 예약·완료 트랜잭션 | - | `DocumentUploadApiTest`, `DocumentQueryApiTest`(관리자 후보 403) |
| 076 형식은 서버가 내용으로 판정(PDF·DOCX·HWPX·HWP·PNG·JPEG, DOCX·HWPX는 ZIP 내부 구조 확인, 항목 수·풀기 크기 상한). 확장자·클라이언트 MIME은 신뢰하지 않음. OLE2는 기업 자료함에서만 HWP 5.0(파일 헤더 확인, 암호·배포용 거절)을 받고, 소속 증빙과 그 밖의 OLE2(구형 DOC 등)는 거절. 20MB 상한은 spring.servlet.multipart 설정(컨트롤러도 같은 값)·프록시 25MB | 076 | `DocumentFormatDetector`, `DocumentController` | 업로드 전 | - | `DocumentFormatDetectorTest`, `DocumentUploadApiTest`(위장·암호 HWP 415, 20MB 초과 413), `HwpFormatDetectorTest` |
| 076 업로드 예약(`company`·`notice` 공통 규칙): UPLOAD_PENDING 커밋 → 트랜잭션 밖 저장소 업로드 → 조건부 STORED. 0행이면 STORED+같은 문서 연결은 중복 완료, DELETE_PENDING·DELETE_FAILED·DELETED는 보상 삭제 후 503, 그 밖은 오류. 보상 삭제가 실패하고 DELETED(UPLOAD_ABANDONED)면 DELETE_FAILED로 되돌림 | 076, ERD 076 설명 | `DocumentUploadService`, `DocumentRepository` | 예약 TX / 완료 TX(저장소 작업은 밖) | 조건부 UPDATE | `DocumentUploadApiTest`(저장소 실패·정리 선점) |
| 076 정리(테이블별 작업): 대기 시간(30분)이 지난 UPLOAD_PENDING, 멈추거나 실패한 DELETE_PENDING·DELETE_FAILED를 SKIP LOCKED로 선점해 DELETE_PENDING 커밋 → 저장소 삭제(없으면 성공) → DELETED(사유 유지, 예약은 UPLOAD_ABANDONED), 실패는 DELETE_FAILED 재시도 | 076 | `DocumentUploadCleanupJob`(sai42.document.*) | 선점 문장 단위 커밋, 저장소 삭제는 밖 | FOR UPDATE SKIP LOCKED | `DocumentUploadCleanupJobTest` |
| 원본 보기는 PDF·PNG·JPEG는 원본, HWPX·DOCX·HWP는 저장한 변환본 PDF(157 READY)를 inline·no-store·nosniff·`X-Document-Preview`(original·converted)로 준다. 보기 요청은 변환을 시작하지 않는다. 그 밖은 409 DOCUMENT_VIEW_NOT_AVAILABLE(viewStatus). 076 STORED가 아니거나 저장소에 원본·변환본이 없으면 404. view.status: 변환본이 있으면 READY, 그 형식의 변환 경로가 없으면 NOT_SUPPORTED(HWPX·DOCX는 PDF 변환기, HWP는 AI 연결 설정. 보기 요청은 AI를 부르지 않음), 아니면 157 상태 | 076·157 | `DocumentQueryService.openContent`·`viewStatus` | 읽기 | - | `DocumentQueryApiTest`, `DocumentPreviewQueryTest`, `DocumentHwpPreviewQueryTest` |
| PDF 변환(2026-11-06): HWPX·DOCX·HWP 업로드 완료 트랜잭션에서 157 PENDING. 작업은 주기(5초)마다 한 건 선점(FOR UPDATE SKIP LOCKED, 5분, attempt_count +1, 상한 3 미만만. 선점 만료된 PROCESSING인데 이미 3이면 변환 없이 FAILED·CONVERSION_INTERRUPTED) → 트랜잭션 밖 변환 → 076 예약 → 업로드 → 선점·문서 미삭제 확인과 함께 READY·076 STORED(확인 실패면 올린 파일 삭제). 재시도 가능 실패는 총 3번(1분·10분), 불가 실패는 FAILED, 자리 없음·선점 뒤 설정 오류는 횟수 되돌리고 5초 뒤. 부품이 설정 오류로 쉬는 중(ready() false)이면 HWPX·DOCX는 선점하지 않음. HWP(2026-11-16): 스위치(`hwpx-enabled`, 기본 false)·변환기 ready·AI `derivedHwpx`면 AI 보관 HWPX를 같은 변환기로 PDF, HWPX 없음·변환/무결성 실패·원문 불일치·변환기 PERMANENT면 AI SDK PDF로 대체(준비 확인을 먼저 해 AI 기능 배포 전 404를 결과 만료로 오인해 다시 접수하지 않음). HWP(2026-11-12)는 PDF 변환기 대신 AI 한글 SDK PDF를 받는다: 같은 원문의 075 작업 결과, 없으면 원본 보기 전용 파싱 접수(157 native_ai_job_id·native_request_id, LLM 없음). AI 연결이 있으면 PDF 변환기가 없거나 쉬어도 HWP만 선점, 둘 다 없으면 선점하지 않음. 워커 미준비는 설정 오류처럼 횟수 되돌림, 받은 PDF는 원문·PDF SHA-256·서명·50MB 확인 | 157·076, API 6.12A | `DocumentPreviewWorker`, `DocumentPreviewRepository`, `HwpNativePreview`, `DocumentUploadService.complete` | 선점·결과 기록 각각 짧은 TX | 157 FOR UPDATE SKIP LOCKED | `DocumentPreviewWorkerTest`, `HwpNativePreviewTest`, `DocumentUploadApiTest` |
| 공용 PDF 변환 부품: 원본 스트림+형식(HWPX·DOCX) → convert.py 프로세스 → PDF 임시 파일. 서버당 동시 1건(fair Semaphore, 대기 2초 넘으면 BUSY), 150초 넘으면 자식까지 강제 종료, 종료 코드 0+PDF 검증 OK·2 PERMANENT·그 밖 RETRYABLE, 입력 50MiB 초과 PERMANENT. 실행 전 변환 스크립트 존재·읽기를 확인해 없으면 SETUP + 서버 쉼(파이썬 "can't open file"의 2가 문서 영구 실패가 되지 않게). 종료 코드 2는 stderr JSON code가 있을 때만 PERMANENT, 없으면(인자 오류 등) SETUP + 쉼. 종료 코드 4는 stderr JSON code로 나눠 설치·설정 원인(DEPENDENCY_MISSING·CONVERTER_NOT_CONFIGURED·ABSOLUTE_PATH_REQUIRED·EXECUTABLE_UNAVAILABLE·PROFILE_UNAVAILABLE·JAVA_UNAVAILABLE)·실행 불가·원인 모름이면 SETUP + 서버 쉼, 호출별 원인이면 RETRYABLE. 쉬는 동안 convert()는 변환기 없이 SETUP, ready() false, 1분마다 `convert.py --check`(30초 상한) 0이면 복귀, 오류 로그는 진입 때·10분마다. 상태·저장·정리는 부르는 쪽(`notice`는 자기 상태·007, ready() 확인 후 선점) | - | `a509.sai42.integration.preview`(`PdfPreviewConverter`, `ProcessPdfPreviewConverter`) | 트랜잭션 밖 | 서버 내 Semaphore | `ProcessPdfPreviewConverterTest` |
| 문서 삭제(연결 회원 누구나, 지운 회원 기록): 분석 무효화(COMPANY_EVIDENCE_DELETED·COMPANY_DOCUMENT) → 기업 잠금 → 문서 FOR UPDATE·회원 재확인 → 075 DELETED(진행 중 색인 전용 재파싱 칸도 비움)·077 진행 시도 취소·본문 비움·050 문서 확인 항목 DELETED 버전(회원이 고친 항목은 유지)·`notice` 문서 연결 해제 → 재확정·outbox REMOVED(프로필이 같아도 COMPANY_SHARED는 기록) → 076 DELETE_PENDING·색인 DELETE_PENDING, 157 변환 행 삭제(DELETE … RETURNING)·변환본 076 DELETE_PENDING. 커밋 직후 저장소 원본·변환본 삭제(실패는 파일 정리 작업 재시도). 과거 확정 프로필·근거(078·079)는 유지 | 075·076·077·050·157, API 6.12B | `DocumentDeletionService` | 한 트랜잭션(파일 삭제는 커밋 뒤) | 무효화 → companies FOR UPDATE → 075 FOR UPDATE | `DocumentDeletionApiTest` 무효화 실패 시 전체 롤백 503 |
| 마지막 연결 회원이 떠난 기업 정리: 보관 기간(기본 30일) 안 최초 관리자 확정은 156 CANCELLED, 지나면 1시간 주기 작업(대상 점유 next_attempt_at)이나 최초 관리자 확정이 기업당 한 트랜잭션으로 기업 단위 무효화(COMPANY_ABANDONED·COMPANY, 2026-11-06)·문서·보완 항목 무효화 → 기업 잠금 → 156 PENDING 재확인 → 문서 삭제(COMPANY_ABANDONED, 삭제자 없음)·남은 보완값 DELETED 버전·`notice`의 `purgeCompany`·058·152 삭제·회원이 확인한 048 사업장 후보 UNREVIEWED → 공공 자료 기준 시각(043 `public_data_reset_at`, 그 전에 요청한 수집 작업·API 호출의 관측은 `PublicDataCutoff`로 제외, 저장 시각이 아니라 요청 시각 기준) → 재확정 → 회원 입력 내용 비우기(지난 확정본은 공개·기업 공유 모두, 이번 재확정본 제외, 056은 소유자 함수 `fn_be1_purge_profile_evidence`로만(정리 대기 PENDING·연결 회원 없음 확인, 앱 역할은 054·056 조회·추가만), 053 `content_purged_at`, 2026-11-10) → DONE. 기업 단위 무효화 ID = 156 id, 발생 시각 = last_left_at + 보관 기간(재시도에도 같은 요청, 2026-11-10). AI 대화는 기업 잠금·정리 대기 재확인 뒤 `purgeCompanyConversations`. 정리된 기업에 관리자 후보·첫 관리자가 생기면 `ProfileSyncService.startAfterReset`으로 최초 수집. 실패 시 전체 롤백·attempt_count·last_error·next_attempt_at. 기한 지난 재가입은 정리 뒤 연결하고 새 관리자 기준 재확정 | 156·075·050·058·152, API 6.19 | `CompanyAbandonmentCleanup`, `CompanyAbandonmentCleanupJob`, `CompanyAbandonmentPurgeRepository`, `MembershipCommandService.confirmFirstAdmin` | 기업당 한 트랜잭션 | 무효화 → companies FOR UPDATE → 156 FOR UPDATE | `CompanyAbandonmentCleanupTest` |
| content_version은 파일 내용 변경 때만 증가(표시명 수정은 제외) | 075 | (예정) 기업 문서 서비스 | 변경 트랜잭션 | @Version | 표시명 수정 시 버전 유지 |
| 처리 시작·파싱: UPLOADED 문서에 077 첫 시도(QUEUED)를 만들고 문서 PROCESSING. 2초마다 서명 URL(5분)로 AI에 접수하고 상태 확인. AI 호출은 트랜잭션 밖. AI 주소가 없으면 아무것도 하지 않음(켜지면 쌓인 문서부터) | 075·077, API 9.1 | `DocumentProcessingWorker`(sai42.document.processing.*), `DocumentProcessingRepository` | 시작·점유 한 TX, 접수·결과 기록은 짧은 TX(`ProcessingWrites`) | 075 FOR UPDATE SKIP LOCKED, 077 lease_token·SKIP LOCKED | `DocumentProcessingWorkerTest` |
| 077 결과 반영은 최신 시도·file_hash·content_version이 같고 문서가 삭제되지 않았을 때만. 아니면 시도를 CANCELLED(`STALE_PROCESSING_ATTEMPT`). 점유한 작업만 쓰고 만료 lease는 회수 | 077 | `DocumentProcessingRepository.storeParseResult` | 결과 반영 TX | lease_token 조건부 UPDATE | `DocumentProcessingWorkerTest` |
| 077 행 id = serviceJobId(extractionId), 재시도는 새 행 + attempt_no 증가(최대 3번, 30초 × 횟수, 접수 뒤 15분 제한), aiJobId는 FE에 노출하지 않음 | 077 | `DocumentProcessingWorker.fail`, `DocumentProcessingRepository.retry` | 실패 기록·새 시도 같은 TX | UNIQUE(document, attempt_no), ai_job_id 부분 UNIQUE | `DocumentProcessingWorkerTest`, DB 제약: `Be1DocumentSchemaTest` |
| 값 후보 추출: 실적 증빙·인증서만 prepare → BE가 GMS 호출 → postprocess → 078 필드 단위 저장, 077 SUCCEEDED·item_count(0 포함), 문서 PROCESSED. 미지원 종류·읽을 수 없음은 AI 미호출로 FAILED + NOT_EXECUTED + 사유(지원표 v1), 문서 PROCESSED. GMS는 같은 문서·내용 버전에서 자동·다시 처리 합계 최대 3번(077 model_attempt_count 합계를 호출 전에 조건부 UPDATE로 먼저 늘림, 다 쓰면 MODEL_CALL_LIMIT_REACHED·문서 PROCESSED), 자동 재시도는 미전송 연결 실패·429(Retry-After)만, 원응답 보관 뒤에는 postprocess만 다시. 추출 스위치 `extraction-enabled` 기본 꺼짐 | 077·078, AI 기업 추출 계약 | `DocumentExtractionStep` | GMS 기록·후보 저장은 짧은 TX, 호출은 밖 | lease_token 조건부 UPDATE | `DocumentExtractionStepTest` |
| 문서 조회 `processing`(상태·사유·다음 행동·직접 입력 영역·후보 수·지원표 버전)은 최신 시도(attempt_no 최대)로 계산. confirmationStatus도 최신 시도 기준 | 077 | `DocumentProcessingView`, `DocumentRepository`(LATERAL 최신 시도) | 읽기 | - | `DocumentQueryApiTest` |
| 다시 처리: 기업 연결 회원 누구나(2026-11-06 확대). 최신 AI 처리 시도가 FAILED면 새 시도를 지금 예약하고 문서 PROCESSING, PDF 변환(157)이 FAILED면 PENDING·attempt_count 0(실패한 쪽만). 둘 다 실패가 아니면 409 | 075·077·157, API 6.12C | `DocumentReprocessService`, `DocumentPreviewRepository.requeueFailed` | 한 TX | 075 FOR UPDATE | `DocumentQueryApiTest` |
| AI 색인 등록(기본 꺼짐 index-enabled): 파싱 결과 저장 TX에서 index_status QUEUED·색인 대상(index_source_*)을 그 작업으로(AI 번호가 더 클 때만, 진행 중 재파싱은 버리고 실패 수 0). 켜면 QUEUED·때가 된 FAILED를 PROCESSING으로 점유(index_next_retry_at = 점유 만료) → 색인 대상으로 PUT → READY·index_version·index_expires_at(응답 expiresAt 필수), 410 RESULT_EXPIRED·409 AI_INDEX_STALE_ATTEMPT는 같은 작업 반복 없이 색인 전용 재파싱으로(실패 상한이면 멈춤), 그 밖은 FAILED·오류 코드·5분 뒤 재시도. 점유 값이 바뀌었으면 결과를 버림 | 075, API 9.7 | `DocumentIndexStep`, `DocumentIndexApiClient`, `DocumentProcessingRepository` | 점유·결과 기록 짧은 TX, 호출은 밖 | FOR UPDATE SKIP LOCKED, index_next_retry_at 조건부 UPDATE | `DocumentIndexStepTest`, `CompanyAiClientsTest` |
| 기업 문서 AI attemptNo 발급(2026-11-12): 접수 직전에 075 ai_attempt_seq + 1 → 077 ai_attempt_no(점유 중·빈 칸일 때만, 못 하면 둘 다 취소하고 접수 안 함). 이미 있으면 같은 번호로 재접수. 폴링·결과 대조는 ai_attempt_no(없으면 attempt_no). 재시도 상한·extraction_version은 attempt_no | 075, 077, API 9.1 | `DocumentProcessingRepository.issueAiAttempt`, `DocumentProcessingWorker` | 발급 한 TX, 접수 호출은 밖 | 075 → 077 순(문서 삭제와 같음) | `DocumentProcessingWorkerTest` |
| 색인 전용 재파싱(2026-11-12): READY이고 index_expires_at ≤ 지금 + index-refresh-before(1일)인 문서(만료 이른 순)를 ai_attempt_seq + 1·새 serviceJobId로 REFRESHING 점유 → 9.1 요청 접수(077 시도 없음) → 상태 확인(결과 본문 안 받음) → 성공이면 색인 대상 = 재파싱 작업·QUEUED → 다음 주기 등록. 연결 오류는 다시 확인, 거절·취소·대조 위반·15분 초과는 실패 1회(만료 전이면 READY·5분 뒤, 만료면 FAILED), 연속 3번이면 멈춤(FAILED, 다음 시도 없음). 문서 처리 상태·078·079·GMS 불변 | 075, API 9.1·9.7 | `DocumentIndexStep`, `DocumentIndexRefreshRepository`, `CompanyParseRequests` | 점유·결과 기록 짧은 TX, 호출은 밖 | FOR UPDATE SKIP LOCKED, 결과는 REFRESHING·점유 그대로일 때만(삭제·새 파싱 결과면 버림) | `DocumentIndexStepTest`, `DocumentDeletionApiTest` |
| 대화 검색 색인 복구 요청(2026-11-12): CompanyDocumentIndexRecoveryRequested(같은 스레드·트랜잭션 밖 발행)를 일반 이벤트 리스너로 받아 후보마다 같은 기업·삭제 아님·같은 내용 버전·같은 색인 버전인지 보고 410은 만료 임박 READY의 재파싱, 409는 대기·실패(멈춘 문서 제외)의 등록을 지금으로 당김. 색인 꺼지면 무시, 실패는 로그만. 검색 허용 목록은 REFRESHING을 READY로 넘김 | 075, API 9.5 | `DocumentIndexRecoveryListener`, `DocumentIndexRefreshRepository`, `CompanyDocumentSearchQueryService` | 별도 짧은 TX(배치 UPDATE) | 조건부 UPDATE(시각만 당겨 중복 요청에도 멱등) | `DocumentIndexRecoveryListenerTest`, `ChatCompanyDocumentPersistenceTest` |
| 문서 상세 값 후보 목록(extraction): 최신 시도가 SUCCEEDED일 때만, 078 필드 행을 AI 후보(proposed_value_json.candidateId) 단위로 묶고 079 결정·050 항목 ID를 붙임. 목록에는 없음 | 077·078·079 | `DocumentQueryService.detail`, `DocumentExtractionView`, `DocumentRepository.candidateRows` | 읽기 | - | `DocumentQueryApiTest` |
| 값 후보 확인(6.13): 연결 회원 전체. 회원 확인 → 기업 잠금 → 회원 재확인 → 시도 잠금(최신·SUCCEEDED). 결정을 모두 검사한 뒤 후보마다 079 1행 → ACCEPT·CORRECT는 6.11 검사 후 050 DOCUMENT_REVIEW → 077 확인 상태 → 재확정·재분석(COMPANY_EVIDENCE_CONFIRMED·COMPANY_DOCUMENT) | 050·077·079, API 6.13·10.1 | `DocumentConfirmationService`, `ConfirmationRepository`, `CandidateValues`, `DocumentReviewSupplements` | 한 트랜잭션 | 기업 FOR UPDATE(`ProfileFinalizer.lockCompany`) → 077 FOR UPDATE | `DocumentConfirmationApiTest`, `DocumentReviewSupplementsTest` |
| 077 confirmation_status: 확인할 수 있는 후보(PROPOSED)를 모두 정하면 CONFIRMED, 일부면 PARTIALLY_CONFIRMED. 확인과 같은 트랜잭션에서 갱신 | 077 | `DocumentConfirmationService` | 확인 트랜잭션 | 077 FOR UPDATE | `DocumentConfirmationApiTest`(일부 → PARTIALLY_CONFIRMED, 나머지 → CONFIRMED) |
| 079 추가 전용(UPDATE·DELETE 경로 없음). 후보당 1행(대표 078 행), 최종값 = 저장한 050 값. 이미 정한 후보는 409. 같은 키 재전송은 멱등 기록으로 저장 없이 현재 상태 | 079 | `ConfirmationRepository` + `IdempotencyService` | 확인·프로필 반영·outbox 같은 트랜잭션 | 멱등 키, 077 FOR UPDATE | `DocumentConfirmationApiTest`(재전송 시 중복 없음) |
| 문서 유효기간 조회(`notice`용, API 6.12D): 이 기업의 삭제되지 않은 문서마다 문서 확인(079 → 078 → 077)으로 만든 인증 항목(050 certifications)의 최신 버전이 ACTIVE인 값만. 최신이 DIRECT_INPUT이면 MEMBER_EDITED. 확인 전·인증서 아님·거절·항목 삭제는 빈 목록, 다른 기업·삭제·없는 문서는 제외. 입력 순서·중복 한 번·최대 100개. 값은 value_json(050 valid_until 칼럼은 이 흐름에서 쓰지 않음). 관리자 변경 재확인 보류(158 PENDING) 중인 항목은 빼고, 문서 보류나 그 문서 항목 보류가 있으면 문서에 adminChangeReviewPending. 자료함(6.12-1) validity·certifications도 같은 값 | 050·075·077~079·158 | `DocumentValidityService`(`CompanyDocumentValidityQueryService`), `ProfileItemRepository.findCertificationsFromDocuments`, `AdminChangeReviewRepository.heldItem`·`heldDocument`, `DocumentQueryService` | readOnly | - | `DocumentValidityQueryTest` 보류 제외·표시 |
| 자료 보관함 유효기간 표시(6.12-1): 위 조회 값으로 오늘(KST) 기준. 인증별로 마지막 날이 지났으면 EXPIRED, 시작일 전이면 NOT_YET_VALID, 마지막 날이 있으면 VALID, 없으면 UNKNOWN(시작일·마지막 날 당일 포함). 문서 한 줄은 EXPIRED → NOT_YET_VALID → VALID 순, validUntil은 가장 빨리 끝나는 날. 상세는 인증별. 목록은 페이지 문서 ID로 한 번 조회. 저장 날짜 형식 오류는 그 값만 null + 경고 로그 | 050·075 | `DocumentQueryService`, `DocumentValidityView` | readOnly | - | `DocumentValidityViewTest`(경계·시작 전·여러 인증), `DocumentValidityQueryTest`(목록·상세) |
| 자료 보관함 반영 항목(6.12-1, 2026-11-09): 문서마다 appliedItems(이 문서 확인값으로 만든 항목 중 최신 버전이 아직 그 확인값이고 ACTIVE, 재확인 보류 포함)와 editedItemCount(이 문서에서 시작해 최신이 DIRECT_INPUT·ACTIVE). 삭제 영향(6.12B) removedProfileItems·keptEditedItemCount와 같은 조회. 문서에서 시작한 항목마다 최신 행 하나를 한 SQL로 읽어(목록은 페이지 문서 ID로 한 번) 두 값이 같은 시점이고 한 항목이 양쪽에 잡히지 않는다. 문서 삭제·관리자 변경 보류(findDocumentItems 단건)도 같은 조회 | 050·077~079 | `DocumentReviewSupplements.appliedByDocument`·`applied`, `ProfileItemRepository.findDocumentItems`, `DocumentQueryService`, `DocumentDeletionService.impact` | readOnly | - | `DocumentDeletionApiTest` |
| 080 문서와 근거는 같은 기업 | 080 트리거 설명 | (예정) 근거 연결 서비스 | 연결 트랜잭션 | - | 다른 기업 근거 연결 거절 |
| 삭제 상태 시각·사유, 저장 파일 형식, 시도·버전 유일, 검수 결과별 최종값 | 075·076·077·079 제약 | DB 제약 | - | - | `Be1DocumentSchemaTest` |

### AI 대화 (115~119)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 대화 소유자는 같은 기업 MEMBER/ADMIN·CONNECTED, 관리자 후보는 체험(PUBLIC_ONLY, 사용자 기준 누적 5회 또는 2만 토큰, 6.16 저장 불가, 일별 예산과 함께 적용). 승인 대기·연결 없음 거절. 생성·조회는 소유자 본인만(같은 기업 팀원에게도 비공개) | 115 | (예정) AI 대화 서비스 + `MembershipAccessRules` | 생성 트랜잭션 | - | 다른 회원 대화 조회 403 |
| CLOSED는 소속 종료·탈퇴 정리에만 사용(GENERAL 사용자 종료 UI 없음). 다른 기업 이전·공개 금지. 내보내기는 닫지 않고 접근만 막음(되돌리기·재승인 시 이어서 사용). 후보는 반려 때 유지, 승인 대기 전환·탈퇴 때 CLOSED | 115 | 탈퇴: `UserWithdrawalService`(AI `ConversationPurgeService.purgeUserConversations`, 내용 파기 + CLOSED, 2026-11-10). 이탈 기업 정리: `purgeCompanyConversations`. 후보 승인 대기 전환은 (예정) | 종료 트랜잭션 | - | 소속 종료 시 활성 대화 CLOSED |
| GENERAL은 opportunity_revision_id·analysis_id NULL. NOTICE는 공고 버전의 opportunity_id = 대화 opportunity_id. 프로필 버전의 company_id = 대화 company_id | tg_ai_message_scope | (예정) AI 메시지 서비스 | 메시지 저장 트랜잭션 | - | 다른 공고·기업 버전 거절 |
| USER 메시지는 client_message_id·request_hash 필수. 같은 ID 다른 본문은 409, 같은 본문은 기존 메시지 반환 | 116 | (예정) AI 메시지 서비스 | 메시지 저장 트랜잭션 | `uqx_ai_message_client` | DB 제약: `Be1AiChatSchemaTest` |
| ASSISTANT 완료 시 공백 아닌 본문·input_snapshot_json·모델/프롬프트/정책 버전 필수(생성 중에는 빈 본문 허용). message_sequence는 대화 내 증가 | 116 | (예정) AI 응답 생성 서비스 | 완료 트랜잭션 | 115 FOR UPDATE(순번) | 완료 필수값 누락 거절 |
| 인용: span이면 메시지 공고 버전과 span 문서 버전 일치, 프로필 근거면 메시지 프로필 버전에 포함된 056만. GENERAL에는 span 인용 금지 | tg_ai_citation_scope | (예정) AI 응답 생성 서비스 | 완료 트랜잭션 | - | 다른 버전 근거 인용 거절 |
| 119 유형별 연결: DIRECT_INPUT은 확인된 보완값만(문서 NULL), DOCUMENT는 같은 기업 문서만(보완값 NULL, 검수 전 프로필 반영 금지), UNKNOWN·LATER는 둘 다 NULL, NOT_HELD는 050 scope_json에 범위 한정 | 119 | (예정) 정보 요청 응답 서비스 | 응답 트랜잭션 | - | 유형별 잘못된 연결 거절 |
| 다른 담당 FK(115→002, 116→003, 116→101 복합, 117→evidence_span)는 대상 병합 후 FK 연결 마이그레이션. 116 복합 FK용 CHECK(analysis_id 있으면 두 버전 필수)는 생성됨 | 115~117 | 후속 마이그레이션 | - | - | `Be1AiChatSchemaTest`(미연결 확인) |

### 기업 프로필 (050~056)

053·055·056은 101·110·105가 참조한다. `analysis` 모듈은 FINALIZED 프로필만 읽고, 확정 후 불변은 `company` 서비스가 보장한다.

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 049 record_locator는 원문 응답 위치만. 회원 결정은 관측으로 남기지 않는다. 후보(048)에서 나온 관측은 company_match_candidate_id로 연결하고 확정은 APPROVED 후보 관측만 쓴다. KIPRIS 특허는 특허마다 관측(patent, {applicationNo}) | 049 | `SourceRecords.observe(Observation, candidateId)`, `PatentObservations`, `ProfileFinalizer.latestObservations`·`patentRecords` | 수집·확정 트랜잭션 | - | `WorkplaceCandidateServiceTest`, `KiprisPatentCollectorTest`, `PatentCandidateApiTest` |
| 050 작성자는 작성 당시 같은 기업의 활성 MEMBER/ADMIN·CONNECTED. 후보는 모든 쓰기 거절 | 050 트리거 설명 | `ProfileItemService`(`requireConnectedMember`) + `MembershipAccessRules` | 작성 트랜잭션 | - | `ProfileItemApiTest`(관리자 후보·가입 승인 대기 거절) |
| 050 수정·삭제는 같은 item_id, item_version+1 새 행. 기존 행 item_status를 덮어쓰지 않는다. 최신 유효값은 item_id별 최대 버전이 ACTIVE인 행 | 050 | `ProfileItemService`·`ProfileItemRepository`(UPDATE 메서드 없음, 수정·삭제는 연결 회원 누구나이며 바꾼 회원이 새 버전의 입력자로 남는다. 연결 회원이 아니면 403, 없는 항목 404, 요청 버전이 최신이 아니면 412) | 작성 트랜잭션 | 기업 잠금 + UNIQUE(company_id, item_id, item_version) | `ProfileItemApiTest`, `ProfileItemDeleteApiTest` |
| 050 입력값이 같은 field·scope의 현재 공공 값과 다르면 409 SOURCE_CONFLICT. 회원이 본 공공 관측 값이 지금 공공 값과 같을 때만 확인으로 저장(conflict_acknowledged_observation_id) | 050 | `ProfileItemService.checkConflict` | 작성 트랜잭션 | 기업 잠금(공공 값 확인부터 재확정까지) | `ProfileItemApiTest` |
| 050 삭제는 분석 무효화(기업 잠금 전) → 기업 잠금 → 버전 재확인 → DELETED 행 → 재확정 → outbox REMOVED. 무효화 실패·운영 구현 없음은 503으로 전체 롤백 | 050, API 10.2 | `ProfileItemService.delete`, `AnalysisInvalidator`(sai42.analysis.invalidation-required) | 삭제 트랜잭션 | 10.2 잠금 순서 | `ProfileItemDeleteApiTest`, `AnalysisInvalidatorTest` |
| 050 DOCUMENT_REVIEW는 승인·수정 승인된 같은 기업 검수 결과(079→078→075 company_id)와 최종값 일치 | 050 트리거 설명 | (예정) 문서 검수 서비스 | 검수 반영 트랜잭션 | - | 다른 기업 검수 결과 거절. FK는 문서 테이블 마이그레이션에서 등록(V202610281400_01) |
| 051 finalized_at 이후 UPDATE·DELETE 금지(NULL로 되돌리기 포함). 확정 시 052 출처 1건 이상 | 051 트리거 설명 | `ProfileFinalizer`(확정 대표값 수정 메서드 없음, PRIMARY 입력 1건 이상) | 확정 트랜잭션 | 051 FOR UPDATE | 확정 대표값 수정 거절, 출처 없는 확정 거절 |
| 051·052 PUBLIC_ONLY 대표값은 공개 관측만 입력. 보완값 참조 거절. 053 data_basis와 일치 | 051, tg_data_basis_consistency(`company` 부분) | `ProfileFinalizer`(PUBLIC_ONLY는 공공 관측만, COMPANY_SHARED는 공공 + 050 최신 ACTIVE 보완값) | 선정 트랜잭션 | - | PUBLIC_ONLY에 보완값 연결 거절, `ProfileFinalizerTest` |
| 051 COMPANY_SHARED 대표값: 확인한 다른 회원 값은 MANUAL_REVIEW 대표, 확인 뒤 공공 값이 바뀌면 CONFLICT·PUBLIC_CHANGED_AFTER_CONFIRM, 판정 직결 4개 항목은 공공 대표 + CONFLICT·PUBLIC_REQUIRED. CONFLICT ⇔ conflict_code 있음 | 051 conflict_code CHECK | `ProfileFinalizer` | 선정 트랜잭션 | - | `ProfileFinalizerTest`, `ProfileItemApiTest`, DB 제약: `Be1ProfileSchemaTest` |
| 직원 수(employeeCount, 항목 사전 v6): 회원 입력·국민연금 가입자 수·나라장터 직원 수 중 지금 숫자가 그 출처에서 처음 나온 날이 가장 늦은 값(일 단위, 같은 날 회원 → 국민연금 → 나라장터). 처음 나온 날: 회원 같은 item_id 버전의 입력일(KST), 국민연금 같은 숫자가 이어진 첫 자료 월의 말일(최신 월 값 없으면 제외), 나라장터 같은 숫자가 이어진 관측 중 가장 이른 chgDt. 2026-11-15: 나라장터는 다른 숫자를 본 적이 있을 때만 이 날짜로 비교하고, 없으면(관측 한 건·같은 숫자 반복) 가장 오래된 것으로 비교(051 basis_date는 그 chgDt 유지, 사유에 변경일 미확인). PUBLIC_ONLY는 회원 제외. 고른 값 PRIMARY·나머지 SUPPORTING/CONFLICTING, RESOLVED, method LATEST_OBSERVATION, 051 basis_date = 처음 나온 날 | 051·052, API 3.13 항목 사전 v6 | `ProfileFinalizer.withEmployeeCount`, `EmployeeCountSelection`, `EmployeeCountHistoryRepository` | 확정 트랜잭션 | 기업 행 FOR UPDATE(확정과 같음) | `EmployeeCountSelectionTest`, `ProfileFinalizerTest` |
| 052·054·056 부모(051 확정 / 053 FINALIZED) 이후 INSERT·UPDATE·DELETE 금지 | tg_profile_value_sources_frozen, tg_profile_children_frozen | `ProfileFinalizer`(DRAFT 동안만 하위 행 생성, 확정 후 경로 없음). 2026-11-08: 054·056 UPDATE·DELETE는 DB가 항상 거절(`V202611081900_01`, `fn_be1_append_only`). INSERT 거절·052는 미구현(확정이 DRAFT에 넣은 뒤 FINALIZED로 바꾸고, 다른 팀 테스트가 확정 버전에 근거를 넣음) | 변경 트랜잭션 | 부모 행 FOR SHARE 후 상태 확인 | `Be1ProfileEvidenceMigrationTest` 054·056 수정·삭제 거절 |
| 052·054·056 연결 대상은 같은 company_id | 052·054·056 트리거 설명 | `ProfileFinalizer`(같은 기업 관측만 사용) | 변경 트랜잭션 | - | 다른 기업 관측·대표값·근거 연결 거절 |
| 053 DRAFT→FINALIZED는 최종화만: 053 FOR UPDATE → 054가 가리키는 051을 FOR SHARE로 모두 확정 확인 → 056 확인 → 확정 | sp_finalize_profile | `ProfileFinalizer`. 구현 차이: 051은 만들 때 확정하고 같은 트랜잭션에서 053을 확정한다(기업 행 FOR UPDATE로 직렬화) | 최종화 트랜잭션 | 053 FOR UPDATE, 051 FOR SHARE | 미확정 대표값 포함 시 최종화 거절 |
| 053 FINALIZED 후 모든 컬럼 변경·FINALIZED→DRAFT·DELETE 금지. company_id·revision_no는 항상 불변 | 053 트리거 설명 | `ProfileFinalizer`(확정본 수정 메서드 없음) | - | - | 확정 프로필 수정 거절 |
| 053 frozen_inputs_json의 관측·보완값은 같은 기업, features_json.items[].feature_id 유일 | 053 | (예정) 프로필 생성 서비스 + features DTO | 생성 트랜잭션 | - | DTO 검증 테스트 |
| 053 revision_no는 기업 전체에서 단조 증가. 최신 프로필 조회는 data_basis 필수 조건 | 053 | `ProfileFinalizer`·`DbCompanyProfileQueryService` | 생성 트랜잭션 | companies FOR UPDATE 후 max+1, UNIQUE | 동시 생성 시 번호 중복 거절 |
| 054 scope_key는 연결된 051 scope_json의 `fn_scope_key` 결과와 같다 | 054 | `ProfileFinalizer`(`fn_scope_key`로 계산) | 생성 트랜잭션 | - | 불일치 저장 거절 |
| 055 source_observation_id가 있으면 그 관측의 company_id가 확정돼 있고 같은 기업(귀속 전 근거 생성 금지) | 055 트리거 설명 | `ProfileFinalizer`(같은 기업 관측으로만 생성) | 생성 트랜잭션 | - | 귀속 전 관측 근거 거절 |
| 055 FINALIZED 프로필(056 경유)에 연결된 근거는 UPDATE·DELETE 금지. availability_status 변경은 근거 공개 계약 상태 전이로만 | 055 트리거 설명 | (예정) 근거 서비스 | 변경 트랜잭션 | - | 확정 프로필 근거 수정 거절 |
| 근거 사용 가능 여부(두 단계 비노출): 입력은 056 ID, 055 연결 후 055 AVAILABLE·보완 항목 ACTIVE·문서 비삭제·기업/버전 소속·dataBasis 정책을 함께 검사. 조회 상태(status)와 055 원천 상태(sourceStatus)를 분리: AVAILABLE(원천 AVAILABLE·검사 통과), 먼저 조회 허용 범위(ID 존재·기업/버전 소속·dataBasis 정책)를 판정해 범위 밖이면 NOT_FOUND, 범위 안이면 BLOCKED(원천은 AVAILABLE이지만 연결 보완 항목 비활성·연결 문서 삭제로 현재 사용 불가, 사유 필수), EXPIRED·WITHDRAWN·SOURCE_DELETED(원천 상태와 같음), NOT_FOUND(없는 ID·다른 기업·다른 버전·dataBasis 정책 밖, 존재 비노출, sourceStatus 없음). AVAILABLE 외에는 사용 차단·인용 비노출. 저장 DOMAIN은 바꾸지 않음. 조회 장애는 예외. 상태 조회만으로 무효화하지 않음 | 기능명세 두 단계 비노출 | `CompanyProfileQueryService.findEvidenceAvailability`, `EvidenceAvailability`(인터페이스·임시 구현), 실제 구현은 프로필 자동 구축 | readOnly | - | `TemporaryCompanyApiTest` 순서·NOT_FOUND 경계, `CompanyApiDtoTest` 조회·원천 상태 조합 |
| 분석 입력 고정은 revisionId 기준: 프로필(`findProfile`, profileHash 포함)과 수행 이력·출처별 수집 상태(`findPerformanceSnapshot`)를 같은 확정 버전으로 반환. 스냅샷은 프로필 기준 시각(basisAt)을 담고 재현성은 records·sourceCoverage·latestAttempt 전체를 확정 시 고정본(frozen_inputs_json)으로 저장해 그대로 반환하는 것으로 보장(basisAt 이후 수집·재시도 거절은 보조 검사). 수행 이력 출처(sourceType)는 모두 sourceCoverage에 있어야 하고 출처는 중복되지 않음. 수행 이력 근거는 evidenceIds(056 ID). 수행 이력 입력은 프로필 확정 시 frozen_inputs_json에 함께 고정 | 053 | `CompanyProfileQueryService`, `PerformanceSnapshot`(인터페이스·임시 구현), 실제 구현·고정은 프로필 자동 구축 | readOnly | - | 다른 기업·근거 범위·없는 버전 empty, 같은 버전 반복 조회 동일, `CompanyApiDtoTest` 기준 시각 이후·coverage 없는 출처 거절 |
| 근거 고정 내용(findRevisionEvidence, API 3.13): 056 ID마다 canonical_text(해시 입력 그대로, sha256 = evidence_hash는 DB CHECK)·해시·field(canonical 첫 줄)·scope·value와 출처(PUBLIC_SOURCE sourceCode·observedAt / MEMBER_INPUT itemId / DOCUMENT_REVIEW itemId·문서·처리 시도·위치·원문 조각). 범위는 findEvidenceAvailability와 같고 범위 밖 NOT_FOUND 항목, 요청 순서·중복 한 번·최대 100개, BLOCKED여도 FOUND. 확정 때 ProfileFinalizer가 이번 확정의 field로 canonical_text 저장 | 053·055·056·049·041·050·075~079 | `DbCompanyProfileQueryService.findRevisionEvidence`, `RevisionEvidenceRepository`, `RevisionEvidence`, `ProfileFinalizer.insertRevisionEvidence` | readOnly | - | `RevisionEvidenceQueryTest`, `ProfileFinalizerTest` 근거 해시, `Be1ProfileEvidenceMigrationTest` |
| 수집 상태는 ERD d_collection_state. SUCCEEDED는 수집 완료일 뿐 과업별 비교 가능을 보장하지 않음(판단은 `analysis` 모듈). PARTIAL이면 미완료 범위(incompleteScopes) 필수, 다른 상태면 비어 있음. 형식은 `year:{YYYY}`·`period:{시작일}/{종료일}`(양 끝 포함, 시작≤종료)·`document:{UUID 소문자}` 세 가지만, 빈 값·중복·기타 형식은 생성 시 거절. 형식 추가는 계약 변경으로 공유하고 소비자는 모르는 형식을 받으면 그 출처 전체를 미완료로 처리. 기업 문서는 처리 단계(RECEIVED~ADOPTED) 별도, 기존 채택 자료가 있는 상태의 재시도 실패는 latestAttempt로 표시(스냅샷 basisAt까지의 시도만) | d_collection_state | `SourceCoverage` | - | - | `CompanyApiDtoTest` 부분 완료 범위·범위 형식 |
| 수행 이력 금액: shareRate 0~100 %(null 미확정·0 확인된 0%, 소수 6자리까지), amountScope(COMPANY_SHARE는 지분율 재적용 금지·TOTAL_CONTRACT는 기업 실적으로 그대로 쓰지 않음·UNKNOWN은 금액 비교 제외), amountBasis(원문 귀속 금액 우선, 지분율 계산은 검증된 지분율만, 둘은 원 미만을 버리기 전에 비교해 1원 넘게 다르면 UNKNOWN). 근거가 있는 금액은 amountSourceType·amountBasisAt 필수. 음수 금액·모순 조합은 DTO 생성 시 거절 | 069·089 | `PerformanceRecord`, 금액 산출은 프로필 자동 구축 | - | - | `CompanyApiDtoTest` 모순 조합·음수·소수 자릿수·근거 메타데이터 누락 |
| 최종화 경합 잠금 순서는 ERD 5.3: 무효화 경로만 invalidationId advisory lock → 영향 공고 체인·공고 버전(오름차순) → 필요한 companies 행(company_id 오름차순, FOR UPDATE) → 대상 전체 (기업, 공고, basis) 오름차순 advisory lock을 모두 획득 → 같은 순서로 113 포인터 → 분석(id 오름차순). 무효화를 함께 하는 `company` 쓰기(근거/문서 삭제·철회·권한 회수 등)는 영향 공고를 먼저 구해 공고 잠금 후 기업 행을 잠그고, 기업 행을 잡은 뒤 무효화를 부르지 않음. 순수 기업 업무만 기업 행부터 잠금. 기업 행은 `company` 쓰기·`analysis` 최종화 모두 FOR UPDATE(FOR SHARE끼리는 직렬화 안 됨), 기업·공고·basis 단위 직렬화는 advisory lock. `analysis` 최종화는 잠금 후 최신 프로필 버전·근거 상태 재검사, 다르거나 추가 잠금이 필요하면 전체 롤백·제한 재시도. 대상 행이 없는 신규 생성 경합은 자연키 UNIQUE·ON CONFLICT | ERD 5.3 | `company` 쓰기 서비스·`analysis` 최종화 서비스 | 각 업무 트랜잭션 | ERD 5.3 순서, companies FOR UPDATE | (예정) 프로필 확정·최종화 동시 실행 |
| 보완값 근거는 같은 기업 보완값만, 출처는 관측·보완값 중 하나 | 055 복합 FK·CHECK | DB 제약 | - | - | `Be1ProfileSchemaTest` |

### 시·도 이름·업종 코드 (049·050, 6.9·6.11, 2026-11-09)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 시·도 정식 명칭 17개와 옛 이름(강원도·전라북도)은 `company`·`notice`·`analysis`가 한 표를 쓴다. 이름이 같거나 "이름 + 공백"으로 시작하면 그 시·도이고, 줄임말은 공용 표에 넣지 않는다(공고 지역 필터 7.1·`analysis` 지역 판정 동작 유지) | 049·050 값, API 7.1 | 공용 `Provinces`, `notice`의 `NoticeRegions`, `analysis`의 `StructuredEligibilityJudge` | - | - | `ProvincesTest`, `NoticeRegionsTest`, `NoticeQueryApiTest`, `StructuredEligibilityJudgeTest` |
| 공공 수집(금융위·나라장터) 소재지의 `sidoName`은 주소 첫 단어를 정식 명칭으로 바꿔 저장한다(정식·옛 이름·`company` 줄임말. "광주"·"광주시"는 경기도 광주시와 겹쳐 바꾸지 않는다). 모르면 원문 그대로, `sidoCode`는 나라장터가 줄 때만. 나라장터는 이름과 코드가 어긋나지 않게 정한다: ① 시·도가 바뀐 시·군·구의 옛 코드(군위군 47720)는 이름 표기와 상관없이 바뀐 시·도(대구광역시)로 두고 `sidoCode`를 비운다 ② 이름(정식·옛 이름·줄임말)과 코드의 시·도가 같으면 그대로, 다르면 단정하지 않고 `sidoName`·`sidoCode`를 비운다(지점은 `sidoConflict: true`·주소 원문 유지로 `analysis` 모듈이 주소를 다시 읽지 않게, 본사는 값 없음으로 남겨 확정 우선순위 G2B→FSC에서 금융위 값 사용) ③ 이름을 못 읽으면 코드의 시·도(강원 42·51·전북 45·52) ④ 코드의 시·도를 모르면 이름 | 049 | `SidoNames`(`normalize`·`fromCode`·`movedFrom`), `Region.ofName`·`ofCode` | 관측 저장 트랜잭션 | - | `SidoNamesTest`, `RegionTest`, `ProfileCollectorsTest` |
| 회원 입력(6.11) `headquartersRegion.sidoName`은 정식 명칭으로 저장하고 모르면 422. `branchRegions`는 `sidoName`을 보내면 같은 규칙, 안 보내면 주소 첫 단어로 채우고 모르면 비운다. `industryCodes[].code`는 숫자 4자리(422). 새로 입력·고치기 모두 같은 규칙이고, 이미 저장된 값은 고치지 않는다 | 050 | `SupplementFields`(검사·`normalizeValue`) | 보완 저장 트랜잭션 | - | `ProfileItemApiTest` |

### 직접 보완 수행 이력 (050, 6.11)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 수행 이력(field project, category PROJECT_HISTORY) 값의 선택 항목 projectType(PROCUREMENT·RND·OTHER)과 shareRate(0~100, 소수 6자리까지). 틀리면 422 VALIDATION_ERROR(fieldErrors value.projectType·value.shareRate) | 050, API 6.11 | `SupplementFields`, `ProfileItemService` | 작성 트랜잭션 | 기업 잠금 | `ProfileItemApiTest` 잘못된 유형·지분율 422 |
| 확정 매핑: PROCUREMENT → PROCUREMENT_CONTRACT, RND → RND_PROJECT, OTHER·없음 → OTHER_PROJECT. 회원 입력 실적(sourceType USER_SUPPLEMENT, UNVERIFIED, sourceLabel "회사 직접 입력")이 6.9 performance.procurement·rnd에도 들어갈 수 있다. FE는 목록이 아니라 sourceType으로 삭제 경로를 구분(USER_SUPPLEMENT는 6.11 DELETE, 그 밖은 자동 수집 항목 삭제). 회원 지분율은 검증 전이라 금액 계산(COMPUTED_FROM_SHARE)에 쓰지 않고 shareRate 값만 전달 | 051·089, API 6.9 | `ProfileFinalizer.memberProject` | 확정 트랜잭션 | 기업 잠금 | `ProfileFinalizerTest` |
| 6.9 조회 `memberItem`(2026-11-06): 대표값(051)의 입력(052) 중 회원 보완값(역할 PRIMARY·SUPPORTING·CONFLICTING 모두)의 050 item_id와 지금 최신 판(최신 판이 ACTIVE일 때만, 고정본 시점 판 아님). 회원 입력 수행 이력은 recordId(= item_id)의 최신 판. 공공 값만·지운 값·PUBLIC_ONLY는 null. 6.11 수정·삭제가 그대로 쓰는 번호(같은 기업 다른 회원도 가능) | 050·051·052, API 6.9·6.11 | `ProfileItemDetails`(memberItems·latestMemberItems), `CompanyProfileViewService` | 읽기 | - | `CompanyProfileViewApiTest` |

### 자동 수집 항목 삭제 (152 company_profile_exclusions, ERD 2026-11-04)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 연결 회원(일반 회원·관리자) 누구나 자동 수집 수행 이력(PERFORMANCE_RECORD, recordId UUID)·특허(PATENT, 출원번호)·지점 지역 값(PROFILE_VALUE, 항목 키 + scope)을 지울 수 있다. 회원 직접 입력 실적(USER_SUPPLEMENT)은 대상이 아니다(050 삭제 경로). 연결 회원이 아니면 403, 형식 오류 400, 최신 확정본(연결 회원용, 없으면 공개용)에 없는 대상 404 | 152, API 6.11A | `CollectedItemExclusionController`, `CollectedItemExclusionService` | 삭제 트랜잭션 | 기업 잠금 | `CollectedItemExclusionApiTest` |
| 순서: 분석 무효화(10.2, reason COMPANY_PROFILE_ITEM_DELETED, target.type COMPANY_COLLECTED_ITEM, target.id `{종류}:{키}`) → 기업 잠금 → 제외 기록 → 재확정(REMOVED 재분석 요청). 한 트랜잭션이며 무효화 실패·운영 구현 없음은 503 ANALYSIS_INVALIDATION_FAILED로 아무것도 남기지 않고 롤백. 첫 ':'만 종류 구분자(키 안에 ':' 없음), 수행 이력 UUID는 소문자 표준형, 출원번호는 앞뒤 공백만 제거, PROFILE_VALUE 키는 `항목 키\|scope_key`(fn_scope_key). COMPANY_PROFILE_ITEM은 기존대로 050 item_id 전용 | 152, API 10.2 | `CollectedItemExclusionService`, `AnalysisInvalidator` | 삭제 트랜잭션 | 10.2 잠금 순서 | `CollectedItemExclusionApiTest` 무효화 실패 롤백 |
| 같은 대상은 기업당 한 번(UNIQUE). 새로 지우면 201, 이미 지운 대상은 처음 기록 그대로 200이며 무효화·재확정을 다시 하지 않는다. 원천·관측은 보존하고 제외 기록으로 확정에서 빼므로 다시 수집해도 계속 빠진다(공개용·연결 회원용 모두, 이전 확정본은 그대로). NTIS 묶음은 다시 묶여 내부 ID가 바뀌어도 지운 묶음의 과제번호가 겹치면 계속 제외. 되돌리기는 지원하지 않음(운영자 수동 복원) | 152 UNIQUE | `ProfileExclusionRepository`, `ProfileFinalizer` | 삭제·확정 트랜잭션 | UNIQUE(company_id, target_type, target_key) | `CollectedItemExclusionApiTest` 중복 삭제 200, 재수집 후 유지 |
| 근거 가용성(findEvidenceAvailability): 지운 대상의 근거는 BLOCKED(사유 "회원이 지운 자동 수집 항목입니다."), sourceStatus는 AVAILABLE(원천을 보존하므로 SOURCE_DELETED 아님). 다른 기업에는 영향 없음 | 055·152 | `DbCompanyProfileQueryService` | readOnly | - | `DbCompanyProfileQueryServiceTest` |

### 공개 정보 정기 갱신 (046·047, ERD 2026-11-04)

| 규칙 | ERD 근거 | 구현 위치 | 트랜잭션 | 잠금 | 검증 테스트 |
|---|---|---|---|---|---|
| 매일 03:30(KST) 1회. 대상은 연결 회원이 있는 기업(관리자 후보만 있는 기업·회원 없는 기업 제외)이며 수집 중(QUEUED·PROCESSING)인 기업은 건너뜀. 하루 최대 200곳(`sai42.profile-refresh.max-companies`, 마지막 성공이 오래된 기업부터). 휴·폐업이 나와도 계정·연결은 바꾸지 않음 | 046·047 | `ProfileRefreshScheduler`, `ProfileRefreshService`, `ProfileRefreshPlanner`, `ProfileRefreshRepository` | 기업별 등록 트랜잭션 | 멱등 키 UNIQUE | `ProfileRefreshPlannerTest` |
| 출처·도메인별 마지막 성공 날짜(KST, 046 last_success_at) 기준 주기: 국세청 휴·폐업·나라장터 제재 7일, 나라장터 낙찰·NTIS 과제·KIPRIS 특허 30일, 나라장터 업체 등록·금융위 기업 개요 90일, 국민연금 사업장은 매월 17일 이후 그달 1회(17일 전에 받은 자료는 17일 이후 다시), DART 제외. 성공한 적 없는 도메인은 바로. 주기·실행 시각은 `sai42.profile-refresh`(enabled, cron, zone, max-companies, nps-day, interval-days)로 바꾸며 local·test는 꺼 둠 | 046 | `ProfileRefreshPlanner`, `ProfileRefreshProperties` | - | - | `ProfileRefreshPlannerTest` 주기별 선정·국민연금 17일 규칙 |
| 나라장터 낙찰 수집 기간(2026-11-13): 공고게시일 기준 7일 구간(나라장터 조회 상한). 작업 범위 mode INITIAL_BUILD이거나 공공 자료 기준 시각 뒤 성공한 낙찰 수집이 없으면 최근 3년 전체(range FULL, 시작일 = 3년 전 그 달 1일 − 180일, 공고게시일 기준 조회라 3년 안 낙찰을 빠뜨리지 않게), 그 밖은 지난 성공의 완료 기록 periodTo 180일 전부터 오늘까지(range RECENT, 3년 시작일보다 앞서지 않음). 기간은 첫 외부 호출 전에 checkpoint에 고정해 재시도도 같은 기간. 받지 않은 이전 구간의 실적은 남는다. RECENT 뒤에는 계약이 연결된 조달 수행 이력 중 끝나지 않았거나 갱신 시작일 이후 끝나는 것의 계약을 공고번호로 다시 조회한다(계약이 없으면 쓰지 않음, 완료 기록 contractsRechecked = 다시 조회한 수, contractsUpdated = 실제 반영한 수). 마지막 성공 뒤 실패로 끝난 작업이 있으면 새 작업은 그 기간·범위를 이어 받아 그 nextFrom부터 오늘까지 받는다(나라장터 일일 호출 한도 약 1,000번). INITIAL_BUILD는 이어 받기보다 먼저 판단해 늘 3년 전체 | 047 checkpoint·완료 기록 | `G2bAwardCollector`, `G2bAwardHistoryRepository`, `ProcurementProjects.saveContractIfPresent` | - | - | `ProfileCollectorsTest` 낙찰 7일 구간·갱신 범위·진행 중 계약 재조회·첫 구간 실패·실패 이어 받기·처음부터 다시 수집 |
| 수집 작업은 mode REFRESH, 작업 범위 trigger SCHEDULED로 등록하고 같은 날 다시 실행돼도 도메인마다 하루 한 번만(멱등 키 `profile-refresh:{날짜}:{기업}:{출처}:{도메인}`). 실패는 기존 작업자 재시도, 끝내 실패하면 다음 날 다시 고름. 수집 뒤 자동 확정이 처리하고 값이 바뀔 때만 재분석 요청 | 047 UNIQUE(idempotency_key) | `ProfileSyncService.startScheduledRefresh` | 등록 트랜잭션 | UNIQUE | `ProfileRefreshServiceTest` 같은 날 재실행 멱등 |

### 공통 JSON 검증 함수 (DB 함수로 유지)

ERD v4 규칙 중 "별도 결정(CHECK가 호출하는 함수)" 대상. 테이블을 조회하지 않는 순수 구조 검사라 DB 함수로 유지한다(계약 v3).
최초 구현(V202610271650_00)이 계약보다 엄격했던 부분(JSON Pointer 빈 구간, 선택 문자열·error_code 공백 거절)은 V202610281800_00에서 계약 원문대로 완화했다.

| 함수 | 사용처 | 결정 | 서비스로 분리한 부분 | 검증 테스트 |
|---|---|---|---|---|
| `fn_check_source_ref_json` | BE1 044·048·049·061·063 등, BE2 034~040 등 `source_ref_json` | DB 함수 유지(IMMUTABLE STRICT, CHECK는 `IS TRUE`) | `api_call_id` 실제 존재 확인은 저장 시 트리거·서비스. 같은 행의 api_call_id·record_locator 컬럼과 JSON 값 일치는 각 테이블 CHECK | `SharedJsonValidatorTest` |
| `fn_check_raw_values_json` | BE1 049·063·085, BE2 018·029·038 등 `raw_values_json` | DB 함수 유지(IMMUTABLE STRICT, CHECK는 `IS TRUE`) | 저장 전 인증키 마스킹·제거는 서비스(`SensitiveDataMasker`) | `SharedJsonValidatorTest` |

### `company` 전용 JSON 함수 (DB는 봉투만)

CHECK 함수를 나중에 바꿔도 PostgreSQL은 기존 행을 다시 검사하지 않는다. 그래서 바뀌지 않을 봉투(객체 + `schema_version` 정수 1)만 DB에서 검사하고, 필수 키·타입·값 규칙은 Java DTO에서 검사한다.

| 함수 | 사용처 | DB 검사 | 세부 검증 위치 | 검증 테스트 |
|---|---|---|---|---|
| `fn_check_collection_checkpoint_json` / `_criteria_json` / `_evidence_json` | 047 | 봉투(`fn_check_collection_envelope_json`) | COMPANY: `company` DTO, NOTICE: `notice` DTO (ERD 5.2.2 필수 구조) | `Be1CollectionSchemaTest` |
| `fn_check_features_json` | 053 | 봉투 + CHECK로 `schema_version`·`collection_state` 키 존재 | features DTO(items[].feature_id 유일 등) | `Be1ProfileSchemaTest` |
| `fn_check_funds_breakdown_json` / `fn_check_keywords_json` | 070·093 / 093 | 봉투 + CHECK로 `schema_version`·`collection_state` 키 존재 | 연구비·키워드 DTO | `Be1ContractRndPatentSchemaTest` |
| `fn_scope_key` | 049 생성 열, 054 검증 | 실제 로직: `scope_json` jsonb 텍스트의 SHA-256 hex(키 순서·공백 무관) | scope 값 정규화(숫자 표기 등)는 저장 전 DTO | `Be1CollectionSchemaTest` |

## BE2 (공고·저장·준비)

BE2 절 표기
- 상태: **예정** = 아직 구현하지 않음, **구현** = 서비스 코드와 테스트까지 완료(마이그레이션만 한 항목은 "구현(DB)"처럼 범위를 적는다)
- 잠금: 이미 있는 행 수정 경합은 `@Version` 또는 `FOR UPDATE`, 행이 없는 생성 경합은 부모 행 `FOR UPDATE`·advisory lock·UNIQUE 중 하나 이상
- 구현 위치는 계획한 클래스·메서드 이름이며, 실제 구현 시 바뀌면 이 문서를 같이 고친다
- 담당: 이 절의 서비스 규칙은 모두 BE2(공고·저장·준비) 담당이다. 다른 담당의 서비스를 호출해야 하는 규칙은 구현 위치에 "+ BE1 …"·"+ BE3 …"로 함께 적는다. 이때 BE2는 호출과 트랜잭션 경계를, 상대 담당은 호출되는 서비스의 판정 로직을 맡는다

기준 마이그레이션(1차 마이그레이션 묶음): `V202610281900_02` ~ `V202610281920_02` 21개.

| 범위 | 마이그레이션 |
|---|---|
| 공고·준비 DOMAIN·테이블·내부 FK | `V202610281900_02__create_be2_domains`, `V202610281901_02__create_be2_notice_preparation_tables`, `V202610281902_02__add_be2_internal_foreign_keys` |
| 002 공고·003 공고 버전·139 outbox | `V202610281903_02` ~ `V202610281910_02`(`updated_at` 트리거 `V202610281904_02`, 품질 상태 함수 `V202610281905_02` 포함) |
| 009 근거 구간 | `V202610281911_02`(보류 테이블용 확정 DOMAIN), `V202610281912_02`, `V202610281913_02` |
| 006 문서·007 원본 파일(1차 묶음 이후) | `V202610291903_02`(007), `V202610291904_02`(006 DOMAIN), `V202610291905_02`(006), `V202610291906_02`(006·009 FK) |
| 018·029·036~038 원천 관측 | `V202610281914_02`, `V202610281915_02`, `V202610281916_02` |
| BE2 → BE1 FK | `V202610281917_02` |
| 004·024·025 관계·기관·금액 | `V202610281918_02`(DOMAIN, 6-1절), `V202610281919_02`, `V202610281920_02` |

2차 마이그레이션 묶음 버전 상태(2026-10-30 재번호 완료):

- 2차 묶음은 `V202610291901_02`~`V202610291913_02`(13개)와 `V202610301000_02`(022 추출 상태 DOMAIN)를 추가한다.
- 경위: BE1 마이그레이션 묶음이 먼저 backend에 병합되어 backend 최대 버전이 `V202610291900_01`이 됐다. 그래서 원래 버전 `V202610281921_02`~`V202610281933_02`인 13개가 기준보다 낮아졌다. 운영 Flyway는 `outOfOrder(false)`라서 그대로 배포하면 실패한다(재번호 전 검증에서 `Detected resolved migration not applied to database: 202610281921.02` 재현).
- 운영 DB 확인(인프라 담당 읽기 전용 조회, 2026-10-30, **조회 시점 기록**):
  - 배포 상태: `0104957`, pipeline 251924, UP
  - 최대 성공 버전 `202610291900.01`, 실패 기록 없음
  - `202610281921.02`~`202610281933.02`와 `202610301000.02`는 모두 적용 이력 없음
  - 관련 테이블 7개·DOMAIN 6개 없음, 022 테이블 없음
- 기준 버전: 운영 DB·backend 최대·backend 대상 열린 MR 최대 중 가장 큰 값. 2026-10-30 재확인 결과 세 값 모두 `202610291900.01`이다(다른 열린 MR에 backend에 없는 마이그레이션 없음).
- 재번호: 13개를 상대 순서를 유지해 `V2026102819NN_02` → `V2026102919(NN-20)_02`로 옮겼다. 파일 내용은 버전 참조 주석만 바꿨다. `V202610301000_02`는 이미 기준 뒤에 있고 13개보다 뒤에 실행되므로 옮기지 않았다. 버전 중복은 0건(backend + 이 브랜치 50개 파일)이다.

| 이전 | 새 버전 | 파일 |
|---|---|---|
| `V202610281921_02` | `V202610291901_02` | create_be2_source_organization_tables |
| `V202610281922_02` | `V202610291902_02` | add_be2_source_organization_foreign_keys |
| `V202610281923_02` | `V202610291903_02` | create_be2_stored_object_table |
| `V202610281924_02` | `V202610291904_02` | create_be2_document_domains |
| `V202610281925_02` | `V202610291905_02` | create_be2_document_table |
| `V202610281926_02` | `V202610291906_02` | add_be2_document_foreign_keys |
| `V202610281927_02` | `V202610291907_02` | create_be2_notice_attachment_table |
| `V202610281928_02` | `V202610291908_02` | add_be2_notice_attachment_foreign_keys |
| `V202610281929_02` | `V202610291909_02` | create_be2_pre_spec_documents_table |
| `V202610281930_02` | `V202610291910_02` | add_be2_pre_spec_documents_foreign_keys |
| `V202610281931_02` | `V202610291911_02` | create_be2_eligibility_rule_kind_domain |
| `V202610281932_02` | `V202610291912_02` | create_be2_eligibility_rule_table |
| `V202610281933_02` | `V202610291913_02` | add_be2_eligibility_rule_foreign_keys |
| `V202610301000_02` | 변경 없음 | separate_be2_pre_spec_documents_extraction_status_domain |

- 별도 검증 DB(일회용 PostgreSQL 16 컨테이너, Flyway 12.4.0 CLI, `outOfOrder=false`, 기존 DB 미사용) 결과:
  - 운영 재현: backend `0104957`의 36개 적용(`202610291900.01`) → 이 브랜치 병합 결과 적용 시 14개 적용(`202610301000.02`), validate 통과, 재실행 시 적용 0건
  - 빈 DB: 50개 적용, validate 통과
  - 022 `extraction_status` = `d_pre_spec_documents_extraction_status`, download·document = `d_document_*`
- 병합 직전 조건: 원격 backend·열린 MR의 최대 버전을 다시 확인한다. 이 MR보다 높은 마이그레이션이 먼저 병합·배포됐으면 다시 재번호하고 검증한다. 마이그레이션을 가진 다른 MR과의 병합·배포 순서를 정하고, 앞 MR의 배포가 끝난 뒤 다음 MR을 병합한다. 운영 DB 확인값은 조회 시점 기록이므로, 그 사이 배포가 있었으면 다시 확인한다.

자동 검증(DB 제약만): `notice.migration` 패키지의 `Be2MigrationTest`·`Be2MigrationOrderTest`·`Be2PendingTableDomainMigrationTest`·`Be2EvidenceSpanMigrationTest`·`Be2SourceObservationMigrationTest`·`Be2ExternalForeignKeyMigrationTest`·`Be2RelationOrganizationAmountMigrationTest`

기준 문서: 통합 ERD 최종 v4·API 명세서의 2026-10-27 반영본(backend `8b918ff`), 004·018·024·025·029·036~038은 ERD v4 2026-10-28 개정본. 공통 DOMAIN은 BE1 `V202610271320_00`(backend `6656185`)을 재사용한다.

1~5·7·9·10·11절의 서비스 규칙은 **모두 예정**이다. 1차 묶음은 마이그레이션과 DB 제약 테스트까지만 포함하며 서비스 코드는 아직 없다. 각 표의 "검증 테스트(예정)" 열이 서비스 구현 시 추가할 테스트 계획이다.

#### SQL에서 서비스로 넘긴 규칙 요약

ERD의 트리거·지연 검증·프로시저는 DB에 만들지 않고 아래 서비스 규칙으로 옮겼다. DB에는 CHECK·UNIQUE·FK·`tg_touch_updated_at`만 있다.

| 대상 | DB에 두지 않은 ERD 객체·규칙 | SQL 위치 | 서비스 규칙 | 담당(협력) | 검증 계획 | 상태 |
|---|---|---|---|---|---|---|
| 002 공고 | 식별 키 UPDATE 금지 트리거, `record_status` 전환 규칙 | `V202610281906_02` | 7절 | BE2(BE3 무효화 호출) | 7절 검증 테스트 열 | 예정 |
| 003 공고 버전 | `tg_revision_immutable_after_finalize`·`tg_revision_quality_consistency`·`tg_revision_parent_chain`·`tg_json_ref_exists`, `sp_finalize_revision`·`sp_record_quality_transition` | `V202610281908_02` | 9절 | BE2 | 9절 검증 테스트 열 | 예정 |
| 139 outbox | `tg_outbox_immutable_after_delivery`, 두 basis 행 동시 생성, DELETE 거절, lease 규칙 | `V202610281909_02` | 9절 | BE2(공통 `OutboxDispatcher`) | 9절 검증 테스트 열 | 예정 |
| 004 공고 관계 | 대상 공고 튜플 일치·HAS_APPLICATION_UNIT 방향 트리거, 자식 버전 부모와 관계 1:1 지연 검증 | `V202610281919_02` | 7절 | BE2 | 7절 검증 테스트 열 | 예정 |
| 012·106·123 공고 버전 하위 항목 | 확정 버전 쓰기 거절, 평가 항목 순환 금지, 같은 버전 소속, `tg_opportunity_deadlines_tz` | `V202610281901_02`, `V202610281913_02` | 1절 | BE2 | 1절 검증 테스트 열 | 예정 |
| 107·150·143 준비 | 준비 대상·기준 버전 검사, 상태 전이 표·이력 추가 전용, 전체 제출 확인 범위·확인자 상태 | `V202610281901_02` | 2절 | BE2(BE1 권한 확인) | 2절 검증 테스트 열 | 예정 |
| 108·122·110·121 준비 항목 | origin 불변·소속 일치, 담당자 상태, 이력 USER/SYSTEM, 같은 회사 근거·문서 | `V202610281901_02`, `V202610281917_02` | 3절 | BE2(BE1 권한 확인·조회) | 3절 검증 테스트 열 | 예정 |
| 125 일정 완료 | `tg_deadline_state_scope` | `V202610281901_02`, `V202610281917_02` | 4절 | BE2(BE1 권한 확인) | 4절 검증 테스트 열 | 예정 |
| 120 저장 공고 | 저장자 회원 상태·본인 해제 | `V202610281901_02`, `V202610281917_02` | 5절 | BE2(BE1 권한 확인) | 5절 검증 테스트 열 | 예정 |
| 009 근거 구간 | `availability_status` 변경 경로 제한·과거 근거 유지 | `V202610281912_02` | 10절 | BE2(BE1 공개 조회 계약 전달) | 10절 검증 테스트 열 | 예정 |
| 006 문서 | 이전 문서 체인 순환 금지(재귀 CTE 트리거), 채택 결과 유지, 다운로드 상태와 원본 파일 일치 | `V202610291905_02` | 11절 | BE2 | 11절 검증 테스트 열 | 예정 |
| 018·029·036~038 원천 관측 | 저장 전 인증키 마스킹, JSON `api_call_id`와 컬럼 일치 | `V202610281914_02`, `V202610281915_02` | 10절 | BE2(공통 `SensitiveDataMasker`) | 10절 검증 테스트 열 | 예정 |

### 1. 공고 버전 하위 항목 (012·106·123)

| 규칙 | ERD 근거 | 구현 위치(예정) | 트랜잭션 | 잠금 | 검증 테스트(예정) | 상태 |
|---|---|---|---|---|---|---|
| 확정(FINALIZED) 공고 버전의 하위 항목 INSERT·UPDATE·DELETE 거절 | 012·106 트리거 설명, 1.2 잠금 | `NoticeRevisionWriter.writeItems` | 공고 버전 적재 트랜잭션 | 003 행 `FOR SHARE` 후 `revision_status` 확인(확정은 003 `FOR UPDATE`와 경합) | 확정 버전에 평가 항목·제출 요구사항 추가 시 거절 / 확정 직전 동시 쓰기 | 예정 |
| 평가 항목 상위 체인 순환 금지 | 012 트리거(재귀 CTE) | `NoticeRevisionWriter.writeEvaluationCriteria` | 공고 버전 적재 트랜잭션 | 위와 같음(버전 단위로 직렬화) | A→B→A 상위 지정 거절 | 예정 |
| 하위 항목·근거가 같은 공고 버전에 속하는지 검사 | 012·106·123 "참조 항목·근거의 공고 버전 소속 일치" | `NoticeRevisionWriter` | 공고 버전 적재 트랜잭션 | 위와 같음 | 다른 버전 근거(evidence_span) 연결 거절 | 예정 |
| 일정의 근거 문서(evidence_span)가 같은 공고 버전 소속 | 123 트리거 설명 | `NoticeDeadlineWriter` | 공고 버전 적재 트랜잭션 | 위와 같음 | 다른 버전 문서 근거 거절 | 예정 |
| 일정 `timezone_name` 유효성 | 123 `tg_opportunity_deadlines_tz` / `fn_is_valid_timezone` | `NoticeDeadlineWriter` (`ZoneId.of` 검증) | 공고 버전 적재 트랜잭션 | 해당 없음(행 단위 값 검사) | `Asia/Seoul` 허용, 잘못된 이름 거절 | 예정 |

참고: 012의 상위 항목 같은 버전 보장은 복합 FK(`fk_evaluation_criterion_parent`)로 DB에 유지했다.

### 2. 기업 공용 준비 (107·150·143)

| 규칙 | ERD 근거 | 구현 위치(예정) | 트랜잭션 | 잠금 | 검증 테스트(예정) | 상태 |
|---|---|---|---|---|---|---|
| 준비 대상 공고는 `unit_type = APPLICATION_UNIT` | 107 트리거 설명 | `PreparationService.start` | 준비 시작 트랜잭션 | 002 행 `FOR SHARE` | 공고(ANNOUNCEMENT) 단위 준비 시작 거절 | 예정 |
| 현재 준비 기준 버전은 같은 공고의 버전 | 107 트리거 설명 | `PreparationService` (시작·버전 교체) | 준비 시작·정정 반영 트랜잭션 | 107 → 003 순서 고정 | 다른 공고 버전 지정 거절 | 예정 |
| 회사·공고당 준비 1행, 최초 시작 경합 | 107 `UNIQUE (company_id, opportunity_id)` | `PreparationService.start` | 준비 시작 트랜잭션 | 행 없는 생성 경합 → 107 UNIQUE가 최종 방어, 충돌 시 기존 행 재조회 | 같은 회사·공고 동시 시작 2건 중 1건만 생성 | 예정 |
| START/STOP/RESUME/COMPLETE/REOPEN 전이와 이력 추가를 함께 처리 | 107 설명, 150 트리거(전이 표·지연 검증) | `PreparationService.changeStatus` | 107 상태·`lifecycle_seq`·`lock_version` 갱신과 150 INSERT를 같은 트랜잭션 | 107 `FOR UPDATE` 후 `MAX(event_sequence)+1` | 허용 전이만 통과 / 동일 상태 재요청은 이력 미생성 / 동시 전이 2건 직렬화 | 예정 |
| STOPPED 행 발견 시 자동 재개 금지, 명시 resume만 재개 | 107 설명 | `PreparationService.start`, `resume` | 준비 시작·재개 트랜잭션 | 107 `FOR UPDATE` | STOPPED 상태에서 POST preparations는 200으로 기존 상태 반환 | 예정 |
| 150 이력은 추가 전용(UPDATE·DELETE 금지) | 150 트리거 설명 | `PreparationStatusEventRepository` (쓰기 메서드는 INSERT만 노출) | — | — | 이력 수정·삭제 경로 없음 확인 | 예정 |
| 150 USER는 같은 회사 CONNECTED, SYSTEM은 허용된 내부 principal | 150 트리거 설명 | `PreparationService` + BE1 권한 확인 서비스 | 준비 상태 변경 트랜잭션 | 해당 없음 | 연결 종료 사용자 전이 거절 / 미등록 principal 거절 | 예정 |
| 전체 제출 확인(143)은 추가 전용, 같은 회사·공고 버전, 확인자 CONNECTED | 143 트리거 설명 | `ChecklistVerificationService.verify` | 확인 트랜잭션 | 003 최신 버전 행·107 `FOR UPDATE` 후 항목 집합 해시·개수 계산, `verification_sequence = MAX+1` | 동시 확인 2건 순번 중복 없음 / 다른 버전 확인 거절 | 예정 |
| `item_set_hash`는 서버가 `acl-item-set-v1`로 계산, 클라이언트 값 불신 | 143 설명, ERD 5.2 | `ChecklistItemSetHasher` | 확인 트랜잭션 | 위와 같음 | 정규화 순서·제외 필드 기준 해시 고정 값 테스트 | 예정 |
| `readiness_status`는 유효한 143 확인으로만 결정, 단순 체크 토글로 무효화하지 않음 | 107·143 설명, 2.4 107 readiness 규칙 | `PreparationReadinessCalculator` | 항목 변경·확인 트랜잭션 | 107 `FOR UPDATE` | 체크 해제·재체크 후 VERIFIED 유지 / 항목 추가 시 RECONFIRMATION_REQUIRED | 예정 |

### 3. 준비 항목 (108·122·110·121)

| 규칙 | ERD 근거 | 구현 위치(예정) | 트랜잭션 | 잠금 | 검증 테스트(예정) | 상태 |
|---|---|---|---|---|---|---|
| `origin_opportunity_revision_id` 불변, 체크리스트와 같은 공고 | 108 트리거 설명 | `ChecklistItemService` | 항목 생성·수정 트랜잭션 | 108 `@Version`(`lock_version`) | origin 변경 요청 거절 | 예정 |
| 제출 요구사항·생성 분석의 공고 버전 = origin, 분석 기업 = 체크리스트 기업 | 108 트리거 설명 | `ChecklistItemService.createFromNotice` / `createFromAnalysis` | 항목 생성 트랜잭션 | 107 `FOR SHARE` | 다른 버전 요구사항·다른 기업 분석 연결 거절 | 예정 |
| 담당자는 같은 회사 활성 MEMBER/ADMIN·CONNECTED, 후보 지정 금지 | 108 트리거 설명 | `ChecklistItemService.assign` + BE1 권한 확인 서비스 | 항목 수정 트랜잭션 | 108 `@Version` | 다른 회사·관리자 후보 지정 거절 | 예정 |
| 체크 API는 `lock_version` 기대값으로 원자 증가, 지연된 과거 요청은 412 | 108 설명 | `ChecklistItemService.check` | 항목 수정 트랜잭션 | 108 `@Version`(`lock_version`) | 동시 체크 2건 중 1건 412 | 예정 |
| 원문(NOTICE) 항목 삭제 금지, 사용자 항목은 soft delete | 108 설명, `CHECK (deleted_at …)` | `ChecklistItemService.delete` | 항목 수정 트랜잭션 | 108 `@Version` | 원문 항목 삭제 거절 / 사용자 항목 soft delete | 예정 |
| 삭제·필수성 변경·정정 시 143 현재 확인 무효화와 진행률 재계산 | 108 설명 | `ChecklistItemService`, `PreparationReadinessCalculator` | 항목 변경과 같은 트랜잭션 | 107 `FOR UPDATE` | 필수 항목 추가 후 RECONFIRMATION_REQUIRED | 예정 |
| 상태 변경 이력(122)을 108 현재 상태 갱신과 같은 트랜잭션에 추가 | 122 설명 | `ChecklistItemService` | 108 갱신과 같은 트랜잭션 | 108 `@Version` | 체크 1회당 이력 1건 / 같은 멱등 키 재요청은 이력 추가 없음(UNIQUE) | 예정 |
| 122 USER는 같은 회사 CONNECTED, SYSTEM은 등록된 principal(클라이언트 지정 불가) | 122 트리거 설명, API 동기화 표(122/125) | `ChecklistItemService` + BE1 권한 확인 서비스 | 위와 같음 | 해당 없음 | 클라이언트가 SYSTEM 지정 시 거절 | 예정 |
| 122 시스템 멱등 키는 sourceEventId+itemId+변경 종류 | 122 설명 | `NoticeCorrectionApplier` | 정정 반영 트랜잭션 | 위와 같음 | 같은 정정 재처리 시 이력 중복 없음 | 예정 |
| 항목에 연결하는 기업 근거(110)·기업 문서(121)는 체크리스트와 같은 회사 소속 | 110·121 트리거 설명 | `ChecklistEvidenceLinkService`, `ChecklistDocumentLinkService` + BE1 조회 인터페이스 | 연결 트랜잭션 | 107 `FOR SHARE` | 다른 회사 근거·문서 연결 거절 | 예정 |

### 4. 기업별 일정 완료 (125)

| 규칙 | ERD 근거 | 구현 위치(예정) | 트랜잭션 | 잠금 | 검증 테스트(예정) | 상태 |
|---|---|---|---|---|---|---|
| 일정의 공고 = 연결 항목 체크리스트의 공고, 체크리스트 회사 = `company_id` | 125 `tg_deadline_state_scope` | `DeadlineStateService` | 완료 전환 트랜잭션 | 125 행 `FOR UPDATE`(없으면 UNIQUE로 생성 경합 방어) | 다른 공고 일정·다른 회사 항목 연결 거절 | 예정 |
| 완료자(USER)는 같은 회사 활성 MEMBER/ADMIN·CONNECTED | 125 `tg_deadline_state_scope` | `DeadlineStateService` + BE1 권한 확인 서비스 | 위와 같음 | 위와 같음 | 연결 종료 사용자 완료 거절 | 예정 |
| 완료 취소 시 현재 완료 메타데이터를 NULL로 초기화 | 125 설명 | `DeadlineStateService.cancel` | 완료 취소 트랜잭션 | 위와 같음 | 취소 후 actor·confirmed_at·method·basis 모두 NULL | 예정 |
| 일정 종료·낙찰·단순 체크만으로 자동 DONE 금지 | 125 설명 | `DeadlineStateService` | — | — | 마감 경과만으로 DONE 전환 없음 | 예정 |

### 5. 저장 공고 (120)

| 규칙 | ERD 근거 | 구현 위치(예정) | 트랜잭션 | 잠금 | 검증 테스트(예정) | 상태 |
|---|---|---|---|---|---|---|
| 새 저장·해제 후 재저장은 해당 회사 MEMBER/ADMIN·CONNECTED만, 관리자 후보 금지 | 120 설명 | `SavedNoticeService.save` + BE1 권한 확인 서비스 | 저장 트랜잭션 | 행 없는 생성 경합 → `uqx_saved_opportunities_active`가 최종 방어 | 동시 저장 2건 중 활성 1건 / 후보 저장 거절 | 예정 |
| 해제는 본인(`saved_by_user_id`)만, 연결 종료 후에도 본인 기존 저장 조회·해제 허용 | 120 설명 | `SavedNoticeService.release` | 해제 트랜잭션 | 120 `FOR UPDATE` | 다른 사용자 해제 거절 / 연결 종료 사용자 본인 해제 허용 | 예정 |
| 다른 회사로 이동해도 과거 회사 저장을 자동 이전하지 않음 | 120 설명 | `SavedNoticeService` | — | — | 회사 이동 후 새 회사 목록에 과거 저장 없음 | 예정 |

### 6. DB에 남겼지만 선행 객체를 기다리는 항목

서비스로 옮긴 규칙은 아니지만, 다음은 DB(마이그레이션)에 두는 항목의 구현·대기 현황이다.
"문서 확정"과 "실제 SQL 제공"을 구분한다. 공유 DOMAIN은 BE1 공통 마이그레이션 `V202610271320_00`(12개)·`V202610281700_00`(`d_file_storage_status`)으로, 공통 JSON 함수는 `V202610271650_00`·`V202610281800_00`으로 제공됐다(backend `9a8c203`, 2026-10-28).

| 항목 | 대상 테이블 | 근거·대기 이유 | 상태 |
|---|---|---|---|
| `updated_at` 자동 갱신 트리거 설치 | 107·108·121·125 | 공통 함수 `fn_touch_updated_at`(`V202610261530_00`) 사용. `V202610281904_02` | 구현(DB) |
| 002 `opportunity` DOMAIN·테이블·인덱스·`updated_at` 트리거 | 002 | `d_opportunity_record_status` = ACTIVE·CANCELLED 확정(ERD 2.4.1·002). DB DEFAULT 없음. `V202610281905_02`·`V202610281906_02` | 구현(DB) |
| 107·120 → 002 FK | 107·120 | `V202610281907_02` | 구현(DB) |
| `fn_check_quality_state_json(jsonb)` | 003·015에서 사용 | ERD 4장 품질 상태 JSON 구조 검증 계약, BE2 담당. 추가 키는 허용(ERD가 별도 확정 전 제한하지 않음). 허용값은 함수에 직접 기록. `V202610281905_02` | 구현(DB) |
| `d_stage_status`·`d_review_status` DOMAIN | 함수 허용값 사전, 048·132(`d_review_status` 컬럼) | BE1 공통 `V202610271320_00`으로 제공. 품질 함수는 허용값을 직접 기록해 DOMAIN을 참조하지 않으므로 영향 없음(값은 같음) | 공통 제공 |
| 003 `opportunity_revision` 테이블·인덱스·`updated_at` 트리거 | 003 | 공통 `d_revision_status` 재사용, `fn_check_quality_state_json` CHECK. `V202610281908_02` | 구현(DB) |
| 139 `notice_outbox_events` 테이블·인덱스·`updated_at` 트리거 | 139 | 공통 DOMAIN 6개(`d_outbox_producer`·`d_data_basis`·`d_reanalysis_trigger`·`d_reanalysis_change_type`·`d_delivery_status`·`d_dispatch_disposition`) 재사용. `V202610281909_02` | 구현(DB) |
| 003 → 002·003(부모), 139 → 002, 012·026·028·031·033·106·107·108·123·143·150 → 003 FK | 14개 FK | `V202610281910_02` | 구현(DB) |
| 보류 테이블용 확정 DOMAIN 3개(`d_evidence_span_availability_status`·`d_run_event_type`·`d_subject_role`) | 009·015·010 | 값 확정(ERD 2.4.1). `V202610281911_02`, `Be2PendingTableDomainMigrationTest` | 구현(DB) |
| 009 `evidence_span` 테이블·인덱스(006·008 FK 보류) | 009 | `V202610281912_02`, `Be2EvidenceSpanMigrationTest` | 구현(DB) |
| 123 → 009 FK | 123 | `V202610281913_02` | 구현(DB) |
| 018 `pre_spec`·029 `notice_license_limit` 테이블 | 018·029 | `raw_values_json` CHECK는 공통 `fn_check_raw_values_json`(BE1 `V202610271650_00`, `V202610281800_00` 완화본) 재사용, `IS TRUE`. `V202610281914_02`, `Be2SourceObservationMigrationTest` | 구현(DB) |
| 036~038 발주계획 하위 테이블(016 FK 보류) | 036·037·038 | `source_ref_json`·`raw_values_json` CHECK는 공통 함수 재사용, `IS TRUE`. `api_call_id` 역조회 인덱스는 ERD "초기 보류"라 미생성. `V202610281915_02` | 구현(DB) |
| 021→018, 029→028, 030→029, 036·037·038→041 `api_call` FK | 6개 FK | `V202610281916_02` | 구현(DB) |
| BE2 → BE1 FK | 107·120·125·139→companies, 108(2)·120·121·122·125·139·143·150→users, 110→company_evidence, 121→company_documents(15개) | BE1 테이블 PK 참조. `V202610281917_02`, `Be2ExternalForeignKeyMigrationTest` | 구현(DB) |
| 004·024·025 DOMAIN·테이블·인덱스 | 004·024·025 | `d_relation_type`(4개)·`d_organization_role`(NOTICE_AGENCY·DEMAND_AGENCY)·`d_notice_amount_amount_type`(ESTIMATED_PRICE·ALLOCATED_BUDGET). BE2 구현 시작값이며 다른 담당 승인 아님(6-1절). `V202610281918_02`·`V202610281919_02`, `Be2RelationOrganizationAmountMigrationTest` | 구현(DB) |
| 004→003·002, 024→023·003, 025→003 FK | 5개 FK | `V202610281920_02` | 구현(DB) |
| 007 `stored_object` 테이블·`updated_at` 트리거 | 007 | BE2 제안(BE3 2026-10-29 상세회신에서 조건부 수용, ERD 반영 전)에 따라 `mime_type`은 DOMAIN 없는 text, `d_stored_object_mime_type`은 만들지 않음. 저장 상태는 공통 `d_file_storage_status`. `file_format`은 사전 결정 후 새 마이그레이션으로 추가. `V202610291903_02`, `Be2StoredObjectMigrationTest` | 구현(DB) |
| 006 DOMAIN 4개·테이블·인덱스 | 006 | BE2 구현 시작값(2026-10-28, ERD 반영 전, 11절). `NOT_APPLICABLE` 없음. `V202610291904_02`·`V202610291905_02`, `Be2DocumentMigrationTest` | 구현(DB) |
| 006→003·007·006, 009→006 FK | 4개 FK | `V202610291906_02`, `Be2DocumentMigrationTest`·`Be2EvidenceSpanMigrationTest` | 구현(DB) |
| 남은 보류 FK | 009→008, 034·036·037·038→016, 108→company_opportunity_analyses(BE3) | 참조 대상 미생성(008·016은 DOMAIN 미정, BE3는 `db/be3` 초안으로 Flyway 경로 밖) | 대기 |

003·139를 참조하지만 아직 없는 테이블 쪽 FK는 해당 테이블을 만들 때 함께 등록한다: BE2 004·005·006·010·011·013·014·015·024·025·027·032·109·124(→003), 004·019·020(→002), 다른 담당 101(BE3)·116(BE1)·147(담당 미정)(→003), 113·114·135(BE3)·115·138(BE1)·147·148·149(→002).

#### 6-1. 004·024·025 DOMAIN 구현 시작값 (2026-10-28)

ERD v4 2.4의 해당 사전은 "부분 명시"·"팀 확정 사전"이라 BE2가 값을 정해 `V202610281918_02`에 반영했다. 다른 담당(ERD 담당·BE1·BE3)의 승인을 뜻하지 않는다.
테이블은 `V202610281919_02`, FK는 `V202610281920_02`, 테스트는 `Be2RelationOrganizationAmountMigrationTest`다.

| DOMAIN | 값 | 뜻·원천 매핑 | 남은 확인 |
|---|---|---|---|
| `d_relation_type` (004) | CORRECTION, REPLACEMENT, RENOTICE, HAS_APPLICATION_UNIT | 정정 / 대체 / 재공고(원천 업무 키가 다른 새 공고) / 공고 → 신청 단위. ERD 2.4.1 명시값 4개로 시작 | 관계 생성 업무 로직과 ERD 트리거·지연 검증은 7절 서비스 규칙(예정) |
| `d_organization_role` (024, 034·039 공용) | NOTICE_AGENCY, DEMAND_AGENCY | 공고기관(나라장터 `ntceInstt*`) / 수요기관(나라장터 `dminstt*`). 두 필드는 구분해 각각 한 항목으로 저장 | ORDER_AGENCY 등은 발주계획·사전규격 원천 확인 전까지 추가하지 않음 |
| `d_notice_amount_amount_type` (025) | ESTIMATED_PRICE, ALLOCATED_BUDGET, VAT(`V202611032000_02`, ERD 담당 수용 2026-11-03) | 추정가격(나라장터 `presmptPrce`) / 배정예산(나라장터 `asignBdgtAmt`) / 부가가치세(나라장터 `VAT`). 세 금액을 같은 의미로 합치거나 대체하지 않고 원문은 `amount_raw`에 보존 | 부가세 포함 여부는 원천 기준 확인 사항. 값 이름이나 변환으로 추정하지 않음 |

- 값을 추가할 때는 적용된 마이그레이션을 고치지 않고 새 마이그레이션에서 `ALTER DOMAIN ... DROP CONSTRAINT` → `ADD CONSTRAINT`로 바꾼다.
- ERD 담당에게 위 값을 ERD 2.4·025에 표기해 달라고 요청할 예정이다(반영 전). 컬럼·제약·인덱스는 ERD와 같게 구현해 구조 변경 요청은 없다.

### 7. 공고 (002)

| 규칙 | ERD 근거 | 구현 위치(예정) | 트랜잭션 | 잠금 | 검증 테스트(예정) | 상태 |
|---|---|---|---|---|---|---|
| `opportunity_kind`·`unit_type`·`source_record_key`·`source_unit_key` INSERT 후 변경 금지 | 002 BEFORE UPDATE 트리거 | `OpportunityRegistry.registerObservation`(재관측은 `last_seen_at`만 갱신, 저장값과 종류·단위·공고번호가 다르면 거절) | 호출자 트랜잭션(REQUIRED) | `ON CONFLICT` 한 문장 | 재관측 시 식별 키·종류 불변 / 불일치 거절 | 구현(74, 등록 경로) |
| 최초 저장 시 `record_status`를 명시(정상 ACTIVE, 최초 관측부터 취소 근거가 있으면 CANCELLED) | 002 record_status 계약 | `OpportunityRegistry.registerObservation`(ACTIVE 명시) | 호출자 트랜잭션 | 행 없는 생성 경합 → `UNIQUE (source_system, source_record_key, source_unit_key)` + `ON CONFLICT` | 최초 ACTIVE·관측 시각 / 동시 등록 1행 / 최초 취소공고·미지 값·누락·재확인 실패 공고는 002 미생성 / 등록된 공고를 취소·보류로 재관측해도 행 불변 | 부분 구현(74, 2026-11-03): 판정기 `NoticeCancellationJudge`(공식 자료 1.2 `ntceKindNm` 값만 정확 비교 — `취소공고`=CANCELLED, `등록공고`·`변경공고`·`재공고`=NORMAL, 그 밖·없음·변형·재확인 실패=UNDETERMINED, 취소 표시 부재를 정상으로 보지 않음)와 공개 진입점 `OpportunityRegistry.register(CancellationJudgment, Instant)`(sealed 판정 타입은 패키지 밖 생성 불가, NORMAL만 ACTIVE 등록, `registerObservation`은 패키지 내부)·통합 테스트 구현. **미구현**: 최초 CANCELLED 저장, 보류 기록 구조(협의), 재확인 조회(inqryDiv=2), 수집기 연결. 실제 취소 응답은 미확보 |
| ACTIVE → CANCELLED는 공식 취소 근거·원천 버전 기록, 원 변경 대상 잠금 전에 BE3 무효화(10.2)를 호출해 같은 트랜잭션으로 커밋. 재분석 outbox 없음 | 002 계약, API 8.4 | `NoticeCancellationService` + 공통 `AnalysisInvalidator`/`AnalysisInvalidationGateway`(backend 반영, BE3 구현 빈 대기). 명령 `AnalysisInvalidation(invalidationId, reason=NOTICE_CANCELLED, companyId=null, target(NOTICE, 002 id), occurredAt)` — `dataBasis` 없음(BE3 확인 2026-11-03). `invalidationId`는 BE2가 취소 사건별로 발급·보존하고 같은 사건 재시도에 `occurredAt` 포함 최초 인자 그대로 재사용 | 취소 반영 트랜잭션(REQUIRED, 실패 시 함께 롤백) | 무효화 호출 → 002 `FOR UPDATE` | 무효화 실패 시 취소 미반영 / 취소 시 outbox 미생성 | 예정(미구현). **대상 ID 주의**: `targetId`는 002 id(003 아님)이나 137 트리거·101은 `unit_type = APPLICATION_UNIT`만 허용. 74 등록은 ANNOUNCEMENT뿐이라 상위 공고 취소 → 신청 단위(004 HAS_APPLICATION_UNIT) 확장·잠금·원자성 구조는 협의 중(BE2 제안: 단위별 호출, 74 보고서 4차) |
| CANCELLED → ACTIVE는 공식 철회·복구 근거가 있을 때만, 새 공고 버전과 근거 기록 후 신규/정정 outbox 두 행 | 002 계약, API 8.4 | `NoticeCancellationService.restore` | 복구 트랜잭션 | 002 `FOR UPDATE` | 근거 없는 복구 거절 / 과거 무효화 결과 미복구 | 예정 |
| 재공고는 원천 업무 키가 다르면 새 002 + 004 RENOTICE, 같으면 식별 키 유지 | 002 계약 | `NoticeCollector` | 공고 적재 트랜잭션 | 위와 같음 | 기존 분석 자동 복사 없음 | 예정(004 대기) |
| 일시적 원천 조회 누락은 취소로 해석하지 않음(SOURCE_MISSING 미도입) | 002 계약 | `OpportunityRegistry`(관측된 공고만 갱신, 상태 변경 경로 없음) | — | — | 조회 누락 공고 ACTIVE·`last_seen_at` 유지 / 재관측해도 CANCELLED 유지 | 구현(74, 등록 경로) |
| 취소 공고는 신규 준비·온디맨드 분석 409 `STATE_CONFLICT` | API 7.4·8.x | `PreparationService.start`, BE3 접수 | 해당 트랜잭션 | 002 `FOR SHARE` | 취소 공고 준비 시작 409 | 예정 |
| 004 `target_opportunity_id`가 있으면 대상 공고의 (source_system, source_record_key, source_unit_key)가 target_* 값과 일치 | 004 트리거 설명 | `OpportunityRelationWriter`(관계 생성 로직은 범위 밖) | 공고 버전 적재 트랜잭션 | 003 `FOR SHARE` | 불일치 대상 연결 거절 | 예정 |
| HAS_APPLICATION_UNIT: 출발 버전 공고는 ANNOUNCEMENT, 대상은 같은 opportunity_kind의 APPLICATION_UNIT, 두 공고 ID 다름 | 004 트리거 설명 | `OpportunityRelationWriter` | 공고 버전 적재 트랜잭션 | 003 `FOR SHARE` | 방향·종류 위반 거절 | 예정 |
| 자식 버전의 `parent_opportunity_revision_id`는 정확히 한 HAS_APPLICATION_UNIT 관계와 대응 | 004 지연 검증 | `NoticeRevisionWriter` | 공고 버전 적재 트랜잭션 | 부모·자식 003 id 순서로 잠금 | 관계 없는 부모 지정 거절 | 예정 |
| API `status`(CANCELLED·UNKNOWN·OPEN·CLOSED)는 계산값, `record_status`에 저장하지 않음 | API 7.1·7.2 | `NoticeStatusCalculator.calculate`; 목록 필터·정렬용으로 `NoticeQueryRepository`가 같은 규칙을 SQL CASE로 계산하고 서비스가 계산기 결과와 대조 | — | — | DB가 OPEN·CLOSED·UNKNOWN 거절(`Be2MigrationTest`, 구현(DB)) / 계산 결과를 002에 쓰는 경로 없음 / `NoticeQueryApiTest` | 구현(100, 2026-11-03) |
| API `status` 우선순위: 취소 → 유효 마감 미확정 UNKNOWN(`DEADLINE_UNDETERMINED`) → 마감 전 OPEN → 마감 시각과 같거나 이후 CLOSED | API 7.1 우선순위 표 | `NoticeStatusCalculator.calculate` + `NoticeQueryRepository`(deadlines CTE: 대표 마감 정책 합의 전 NULL → 현재 CANCELLED/UNKNOWN만) | — | — | 우선순위 4행 / 마감 동시각 CLOSED / timezone이 달라도 같은 시점이면 같은 결과 / 목록 OPEN·CLOSED 필터 0건 | 구현(계산기·조회 연결, 대표 마감 연결 전) |
| 전체 공고 목록·기본 상세(7.1·7.2): 공개 대상 = ANNOUNCEMENT 공고의 최신 FINALIZED 003(DRAFT 제외, 취소 공고 포함·CANCELLED 표시). 권한 = ACTIVE 계정(`requireAuthenticated`). 없는 공고 404, FINALIZED 없음 409 STATE_CONFLICT(10.1 온디맨드와 같은 구분, 7.2 명시 전). 키셋 cursor(정렬 키 NULLS LAST + id). 미연결 항목은 null/빈 값(기관·추정금액·원문 URL·정정 여부·대표 마감·요약·schedules·restrictions·jointContract), industry·region·scope 필터는 422 | API 7.1·7.2·3.1·3.2, ERD 4.1 v_latest_revision 규칙 | `NoticeQueryController`·`NoticeQueryService`·`NoticeQueryRepository`·`NoticeViews` | readOnly | — | `NoticeQueryApiTest`(목록·버전 구분·검색·상태 필터·정렬별 cursor 경계(같은 키·null 키)·거절·미연결 필터·상세 404/409·신청 단위 ID 404·미인증/미등록/탈퇴 계정 401) | 구현(100, 2026-11-03). 미연결: canonical 필드·대표 마감 정책·124 분류·요약·027·품질 기반 공개 차단(API-TBD-026 제안 단계라 FINALIZED만 조건) |
| 유효 마감 = 마감 후보(`ScheduleRole.DEADLINE_CANDIDATE`, 123 컬럼 아님·호출자가 후보 범위 정책으로 지정) 중 `is_required` TRUE인 일정의 가장 이른 `ends_at`(과거 포함). 후보의 `is_required` NULL은 제외하지 않고 미확정, FALSE 후보 제외, 시작·참고 일정(`NON_CANDIDATE`)은 NULL·해석 실패여도 무시. `starts_at`을 `ends_at`으로 대체하지 않음. 필수 후보가 없거나 하나라도 해석 실패·미수집·비적용·`ends_at` 없음이면 미확정. 같은 동일 업무 키(`sameTaskKey`)의 필수 후보끼리 `ends_at`이 다르면 충돌로 미확정(같은 시점의 시간대 표기 차이는 충돌 아님, 같은 종류만으로 충돌 아님) | 기능명세 NTC-007·TBD-003, API 3.12·7.1(2026-10-30판) 우선순위 2, ERD 123 `ix_opp_deadlines_required_end` | `EffectiveDeadlineSelector.select` → `NoticeStatusCalculator.calculate` | — | — | FALSE 후보가 더 일러도 제외 / 후보 NULL 미확정 / 시작·참고 일정 NULL 무시 / 확정 필수 마감이 지나도 다른 후보 NULL이면 UNKNOWN / `ends_at` 없는 필수 후보 미확정 / 동일 업무 충돌 미확정·시간대 표기 차이·다른 회차 비충돌 | 구현(계산기) |
| 공고 기관·금액 저장(023·024·025): 024 NOTICE_AGENCY ← `ntceInsttCd`·`ntceInsttNm`, DEMAND_AGENCY ← `dminsttCd`·`dminsttNm`. 원천 코드·이름 원문을 024(`source_organization_code`·`source_organization_name`)에 보존. 코드가 있으면 023((G2B, 기관 코드) 공유, 이미 있으면 이름 유지)에 연결하고, 코드가 없으면 원장 없이 이름만 저장(임의 코드 발급 금지, DB CHECK로 "코드 있음→원장 필수"). 025 ESTIMATED_PRICE ← `presmptPrce`, ALLOCATED_BUDGET ← `asignBdgtAmt`, VAT ← `VAT`(각각 별도 행, 합산·대체 없음, 원문 `amount_raw` 보존, 부호 없는 십진수만 `amount`, 통화 추정 안 함). VAT "0"은 0원 행, 필드 없음·빈 값은 행 없음. 원천 필드 없음·빈 값·이름 없음은 행을 만들지 않고 결과(`Outcome`)로 구분. DRAFT 003에만 쓰고(FINALIZED 거절) 공고번호·차수가 원천과 같아야 함. 같은 값 재기록은 그대로, 다른 값은 거절. `canonical_item_id`는 BE2 잠정 키(`organization/역할`, `amount/종류`) | 서비스 규칙 6-1, ERD 023·024·025·1.2, ERD 담당 수용(2026-11-03: 024 원장 NULL 허용·원문 코드 보존, 025 VAT), API 3.10 원천 위치 계약 | `NoticeBasicDataWriter.write`·`NoticeBasicDataReader`, `V202611032000_02` | MANDATORY(003 생성 TX 안) | 003 `FOR SHARE` 후 DRAFT 확인 | `NoticeBasicDataWriterTest`(실호출 고정 자료 저장·재조회, 무코드 기관 원장 없이 저장·재조회, 코드 기관 원장 연결·공고별 원문 이름 보존, 세 금액 각각 저장, VAT 0/없음/빈 값 구분, DB CHECK, 재기록 멱등·다른 값 거절, FINALIZED/다른 공고 거절, TX 필수) | 구현(저장, 2026-11-03). 호출 경로 없음(003 생성·canonical 미합의). 7.1·7.2 `organization`·`amount` 응답 선택 미합의라 응답 미연결. ERD 문서 반영은 ERD 담당 |

공고 수집 1차 구현 범위(2026-10-30, `notice.version`): 나라장터 용역 공고 응답 → 식별 키 매핑(`ObservedServiceNotice`: `source_system`=G2B(BE1 `G2bVendorClient`와 같은 값), `source_record_key`·`notice_no`=`bidNtceNo`(NTC-001), PROCUREMENT·ANNOUNCEMENT·단위 키 '', 원천 차수 `bidNtceOrd` 원문(003 `source_notice_order`, 내부 `revision_no`와 구분) — 이 매핑은 BE3 리뷰에서 확정(2026-11-02)), 한 응답 안 같은 공고·차수 중복 합치기·내용 충돌 분리(`ServiceNoticeObservations`), 새 공고·새 차수·기존 차수 분류(`NoticeOrderClassifier`, 차수 문자열 비교·정렬 안 함), 002 등록(`OpportunityRegistry`). 수집 연결 시 후속 구현 조건(BE3 합의, 미구현): 취소 판정이 끝난 정상 공고만 `registerObservation`에 넘기도록 서비스 진입점에서 제한하고 최초 취소 공고가 ACTIVE로 생성되지 않는 통합 테스트를 둔다. 003 생성과 015 seq=1 초기 품질 전이는 같은 트랜잭션. ACTIVE→CANCELLED는 원 변경 대상 잠금 전에 같은 트랜잭션에서 BE3 `AnalysisInvalidationService`(NOTICE_CANCELLED·NOTICE·companyId=null) 호출, 실패 시 전체 롤백, 취소 자체의 재분석 outbox 없음. 동일 차수 정정 판정(input_hash)·공식 취소 원천 필드·RENOTICE 관계·FINALIZED 기준은 추가 계약 대기.

계산기(`EffectiveDeadlineSelector`)는 순수 함수이며 DB 조회·API 연결은 아직 없다. 계산기 입력의 후보 여부·동일 업무 키는 ERD 123 컬럼이 아니므로, 실제 API 연결 전에 다음을 정해야 한다(합의 대기, 계산기에서 임의로 정하지 않음).

- 마감 후보 범위 정책과 버전 관리(일정 종류만으로 정하지 않음)
- 동일 업무 식별 규칙: 123 `item_id`를 논리 일정 ID로 재사용할 수 있는지, 불가하면 별도 논리 키. `source_schedule_key`(원천 관측 ID)와 구분하고 기존 `(opportunity_revision_id, source_schedule_key)` UNIQUE가 여러 출처 보존을 막지 않도록 확정
- 출처 우선순위·정정 근거에 의한 충돌 해소 규칙. 해소된 원천은 호출자가 배제한 뒤 계산기에 넘기고, 남은 같은 업무의 다른 `ends_at`은 충돌로 미확정
- 동일 업무 안에서 필수 여부만 엇갈리는 경우(TRUE/FALSE) 처리, 채택·배제 원천과 충돌 이유·정책 버전 추적 저장 위치
- 신청 단위별 묶음과 API 일정 종류 ↔ `d_opportunity_deadlines_schedule_type` 매핑, 대표 종류 동률 표시 규칙(BE2·FE)

### 8. BE2 미구현 테이블 전체 목록

담당 기준: BE 공통기반 합의 "BE2: 공고·첨부·요구사항·저장·준비 관련 테이블, 139, 143, 150"(BE1: 001·041·042~100·115~119·126·138·140~142, BE3: 101~105·111~114·135~137).
번호가 명시되지 않은 127~134와 144~149(팀 범위 확정 후)는 담당 미정으로 제외했다.
테이블 생성 완료 38개: 002·003·004·006·007·009·010·012·018·021·022·023·024·025·026·028·029·030·031·032·033·034·036·037·038·039·106·107·108·110·120·121·122·123·125·139·143·150.
032 후속 구현: `V202610291907_02` 테이블·인덱스, `V202610291908_02` FK 2개. `Be2NoticeAttachmentMigrationTest`로 역할·원천 필드·버전별 중복·FK·참조 문서 삭제 제한을 검증한다. 006과 같은 원천 첨부 역할 두 값만 `d_document_document_role`로 재사용하며 ERD의 별도 DOMAIN 표기는 정정 요청 대상이다. 다른 첨부 역할의 원천 매핑은 미확정이다.
022 후속 구현: `V202610291909_02` 테이블·인덱스, `V202610291910_02` FK 2개(→021·007), `V202610301000_02` 추출 상태 전용 DOMAIN. `mime_type`은 text 보존, `download_status`·`document_status`는 006 DOMAIN 재사용, `extraction_status`만 022 전용 `d_pre_spec_documents_extraction_status`(PARTIAL 없음, BE3 최종 회신 2026-10-30). 022에는 `deleted_at`이 없어 006의 삭제 시각 CHECK는 두지 않는다. `Be2PreSpecDocumentsMigrationTest`로 검증한다(13절).
010 후속 구현: `V202610291911_02` `d_eligibility_rule_rule_kind`(LOGICAL·CONDITION), `V202610291912_02` 테이블·인덱스, `V202610291913_02` FK 2개(→003, 상위 조건 복합 FK). 적용 문맥·연산자는 기존 DOMAIN 재사용. `Be2EligibilityRuleMigrationTest`로 검증한다. 서비스 규칙은 14절(모두 예정).
1차 묶음 병합 후 추가분: `V202610291901_02`에서 034·039를 생성하고 `V202610291902_02`에서 FK 5개를 등록했다. 기존 `d_organization_role`·공통 JSON 함수를 재사용한다. 034→016 FK만 보류한다. 원천별 역할 매핑은 서비스 구현 때 확인하며 미확인 역할을 기존 값으로 치환하지 않는다. 테이블 생성과 원천 매핑 준비 완료는 구분한다. `Be2SourceOrganizationMigrationTest`로 관측 중복·역할 구분·JSON·호출 FK·삭제 제한을 검증한다.
007은 `V202610291903_02`로 생성했다(`file_format` 컬럼 제외, 6절). 006은 `V202610291904_02`~`V202610291906_02`로 생성하고 009→006 FK를 등록했다(11절).
"생성 완료"는 1차 묶음의 마이그레이션과 DB 제약 테스트(머리말의 자동 검증 목록) 검증까지를 뜻한다. 1~5·7·9·10절의 서비스 규칙(모두 예정)과 보류 FK는 별도로 남아 있다.

팀 방식: 테이블·PK·UNIQUE·CHECK를 먼저 만들고 FK는 별도 마이그레이션으로 추가한다. 따라서 참조 대상 테이블이 없다는 것만으로는 테이블 생성을 보류하지 않는다. 남은 테이블의 차단 사유는 아래 셋으로 나눈다.

| 분류 | 뜻 | 해소 조건 |
|---|---|---|
| A. FK만 미제공 | 컬럼·CHECK는 모두 만들 수 있고 참조 대상 테이블만 없음 | 테이블 먼저 생성, FK만 보류 |
| B. CHECK 함수 미제공 | 컬럼 DOMAIN은 확정됐지만 CHECK가 호출하는 공통 함수가 backend에 없음 | BE1 공통 SQL backend 병합 |
| C. 컬럼 DOMAIN 미확정 | 컬럼 DOMAIN 허용값이 ERD에 없음(팀 확정 사전) | 팀 사전 확정 |

A(FK만 미제공): 남은 테이블 없음. 009는 이 분류로 생성했다.

B(CHECK 함수 미제공): 남은 테이블 없음. 공통 JSON 함수가 backend에 병합(`9a8c203`)되어 018·029·036·037·038을 생성했다. 036~038 → 016 FK만 보류다.

C(컬럼 DOMAIN 미확정): 공통 함수·BE1 테이블 의존은 모두 해소됐다(backend `9a8c203`). 아래는 DOMAIN 값만 남은 테이블이며, 값이 확정되기 전에는 만들지 않는다(text 우회 금지). "016 선행"은 테이블 생성 조건이 아니라 FK 보류를 뜻한다.

| 테이블 | 미확정 DOMAIN | 결정 주체(2026-10-28) |
|---|---|---|
| 005 channel_check | `d_channel_check_channel_type`·`_check_status` | BE2 선택(의미 확인 필요) |
| 008 document_section | `d_document_section_section_type` | AI 답변(구획 예제) |
| 011 requirement | `d_requirement_requirement_type` | AI·BE3 답변(요구조건 분류) |
| 013 entity_evidence | `d_entity_evidence_entity_type`·`_link_role` | AI·BE3 답변(010~012 매핑에 따라 대상 목록) |
| 014 validation_issue | `d_validation_issue_entity_type`·`_issue_status`·`_severity`. 2.4.2의 "v1은 자유 text"는 근거 열(ERD v1에서 자유 text였다는 변경 사유)이라 충돌이 아니다. v4 기준은 DOMAIN이며 severity 값은 예시(ERROR·WARNING·INFO)만 있다 | BE2 선택(entity_type은 013과 연동) |
| 015 processing_run | **생성 완료(1차 범위, BE3 수용 2026-11-03)**: `V202611032100_02` DOMAIN(`d_processing_run_run_type` = DOCUMENT_PIPELINE 1값, `d_processing_run_run_status` 5값), `V202611032101_02` 테이블(ERD 015 CHECK 전부 + QUALITY_TRANSITION의 `run_type`·`run_status` NULL CHECK), `V202611032102_02` FK(003 단일, 006 복합). 공고 수준 PROCESSING `run_type`은 등록 후 새 마이그레이션에서 DOMAIN 제약 교체로 추가(이 파일들 수정 없음). 기록 경로: `QualityTransitionService`(seq=1 초기·전이), `DocumentProcessingRunRecorder`(문서 PROCESSING 시작·진행·종료). `Be2ProcessingRunMigrationTest` | 생성(2026-11-03). 호출하는 수집·AI 연결 경로는 아직 없음 |
| 016 order_plan | `d_order_plan_procurement_method` | BE2 선택(발주계획 원천 확인 필요) |
| 017 order_plan_pre_spec_link | `d_order_plan_pre_spec_link_link_method` | BE2 선택(016 선행) |
| 019 pre_spec_notice_link | `d_pre_spec_notice_link_link_method` | BE2 선택 |
| 020 order_plan_notice_link | `d_order_plan_notice_link_link_method` | BE2 선택(016 선행) |
| 027 notice_joint_contract_rule | `d_notice_joint_contract_rule_receipt_method` | BE2 선택(원천 확인 필요) |
| 035 order_plan_amount | `d_order_plan_amount_amount_type` | BE2 선택(016 선행) |
| 040 procurement_notice_link_evidence | `d_procurement_notice_link_evidence_match_method` | BE2 선택(016 선행) |
| 109 application_checklist_item_reviews | `d_application_checklist_item_reviews_review_method` | BE2 선택 |
| 124 opportunity_classifications | `d_opportunity_classifications_scope_status` | BE2 선택 |

보류 FK(생성된 테이블 기준, 테이블 생성과 무관):

- 009 (document_section_id, document_id) → 008 document_section. 009 → 006은 `V202610291906_02`로 등록했다.
- 036·037·038 → 016 order_plan(DOMAIN 미정)
- BE1 테이블 FK 15개는 `V202610281917_02`로 등록했다. 021→018·029→028·030→029·036~038→`api_call`은 `V202610281916_02`로 등록했다.
- BE3 테이블(`db/be3` 초안이라 Flyway 미적용): 108 → company_opportunity_analyses
- 123 → 009는 `V202610281913_02`로 등록했다.

ERD 2.4.9에 따라 값 미정 DOMAIN은 빈 IN()이나 text 대체로 만들지 않는다. text로 먼저 만들 수 있는 예외는 "비활성 확장 테이블"뿐이다. C의 BE2 테이블은 모두 "본문 기능 범위"(MVP 활성)라서 이 예외에 해당하지 않는다. 미정 값은 위 표의 결정 주체와 합의한 뒤 이 표와 새 마이그레이션에 함께 반영한다.

외부 의존성 확인(2026-10-28 13시 origin fetch, backend `9a8c203`): BE1 공통 마이그레이션 병합으로 공통 JSON 함수·`d_file_storage_status`·BE1 테이블(companies·users·company_evidence·company_documents)이 backend에 있다. BE3 SQL은 여전히 `db/be3` 초안으로 Flyway 경로 밖이다.

공통 JSON 함수(계약 확정과 SQL 제공을 구분)
- `fn_check_raw_values_json`·`fn_check_source_ref_json`: BE1 담당, v3 계약 확정. SQL은 `V202610271650_00`, 계약 원문에 맞춘 완화본은 `V202610281800_00`(backend `9a8c203`).
- BE2는 이 함수를 재사용만 하고 다시 만들지 않는다. 테스트는 함수가 한 벌만 있는지와 완화본 동작(빈 경로 구간 허용 등)을 확인한다.

### 9. 공고 버전 (003)·공고 outbox (139)

ERD의 트리거·프로시저 중 DB에 두지 않은 것이다. DB에는 CHECK·UNIQUE·FK·`tg_touch_updated_at`만 있다.

| 규칙 | ERD 근거 | 구현 위치(예정) | 트랜잭션 | 잠금 | 검증 테스트(예정) | 상태 |
|---|---|---|---|---|---|---|
| 확정(FINALIZED) 후 `canonical_payload`·`canonical_hash`·`input_hash`·`input_source_refs_json`·`input_components_json`(ERD 2026-11-04)·부모 버전 변경 거절, FINALIZED→DRAFT 역전 거절, `opportunity_id`·`revision_no` 항상 불변 | 003 tg_revision_immutable_after_finalize | `NoticeRevisionWriter` (엔티티 불변 필드 `updatable = false`) | 공고 버전 적재 트랜잭션 | 003 `FOR UPDATE` | 확정 버전 본문 변경 거절 / 역전 거절 | 예정 |
| DRAFT→FINALIZED는 항목·문서 검사 후에만. 전이와 139 두 basis 행은 같은 트랜잭션(BE3 회신 2026-11-04: ERD 139 "버전 커밋" = FINALIZED 커밋) | 003 sp_finalize_revision(1.2), 139 전달 방식 | 전이 단위 `NoticeRevisionFinalizer.finalizeDraft`(패키지 내부, REQUIRED, 002 → 003 `FOR UPDATE`, DRAFT면 FINALIZED·finalized_at + `NoticeOutboxWriter.recordVersionCreated`(occurredAt = finalized_at), 이미 FINALIZED면 상태·139 변경 없이 기존 두 행 반환, 프록시 우회로 트랜잭션이 없으면 거절). 조건 판정은 처리 단위 `NoticeRevisionFinalization.finalizeIfReady`(DB-02 판단표 v2 F0~F7, BE3 11-04 회신 반영: 잠금 아래 재검사, list_item COLLECTED·조건 조회 3종 COLLECTED/EMPTY, input_hash 재계산, 첨부 목록 해석 완료(F5a), PENDING 없음·URL_INVALID/소진 FAILED만 봉인(collection PARTIAL), 006·007 해시, 상태 무관 더 큰 revision_no 없음, AI 파싱 비조건) + 품질 `NoticeQualityPolicy`(`notice-quality/v1`, ERD overall 규칙) | 확정 트랜잭션 | 002 → 003 `FOR UPDATE` → F1~F7 재검사 → 015 전이 → FINALIZED·139 | `NoticeRevisionFinalizerTest`(FINALIZED+139 두 행 동시 생성, 재시도 시 id·payload·occurred_at·finalized_at 불변, 후속 실패 시 DRAFT·139 0행, 호출자 트랜잭션 없을 때도 한 트랜잭션으로 함께 커밋, 동시 최종화 4건 → 전이 1회·139 2행), `NoticeRevisionOutboxFailureTest`(139 실패 시 FINALIZED 롤백), `NoticeRevisionFinalizationTest`(조건 충족·첨부 실패 PARTIAL·PENDING·입력 미확보·해시 불일치·목록 미완료·옛 DRAFT), `NoticeFinalizationRunnerTest`·`NoticeFinalizationRunnerUnitTest`(막힌 DRAFT 뒤 후보 처리, 옛 DRAFT 후보 제외·최신 버전 조회, 한 건 실패 격리, 페이지 커서·실행 상한, 기본 설정에서 스케줄 빈 없음) | 처리 단위 구현(2026-11-04). 호출(2026-11-05): `NoticeFinalizationRunner.runOnce`가 DRAFT 후보를 (created_at, id) 커서로 페이지씩 읽어 한 건씩 각자 트랜잭션으로 부르고(한 건 실패는 그 건만 롤백), 더 새 버전이 있는 옛 DRAFT는 후보에서 빼며 `supersededDrafts`로 제외 사유·최신 버전을 조회한다(BE3 회신 반영). 주기 실행 `NoticeFinalizationScheduler`는 `sai42.notice.finalization.enabled=true`일 때만(기본 false, interval 10m·batch 100·max-per-run 1000은 임시) — 운영값은 BE3 확정 범위 정리 뒤. FINALIZED 전에 끝나는 DRAFT는 139 없이 끝나며 그 통지 필요 여부는 C15에서 별도 |
| 현재 품질(`overall_status`·`quality_state_json`·`current_transition_seq`) = 같은 seq 품질 전이(015)의 `next_quality_json`. 신규 버전은 seq=1 초기 전이를 같은 트랜잭션에 기록 | 003 tg_revision_quality_consistency, sp_record_quality_transition | `QualityTransitionService.recordInitial/transition`(003 `FOR UPDATE` → seq+1 → previous = 현재 품질 → 015 INSERT → 003 UPDATE, 같은 멱등 키는 기존 전이 반환), `NoticeRevisionWriter.createDraft`(003 INSERT + 초기 전이 한 트랜잭션, **139 없음**(2026-11-04 BE3 회신 — 139는 FINALIZED 전이 때), revision_no = 002 `FOR UPDATE` 아래 MAX+1), 정기 수집 `createDraftIfAbsent`(같은 002 잠금 아래 같은 (공고, 원천 차수, input_hash) 버전이 structure_version과 무관하게 있으면 003·015를 새로 쓰지 않고 기존 버전 반환 — 재수집·동시 수집 멱등, 구조 버전만 바뀐 정기 수집은 재관측(74 보고서 12-5 A)), 명시적 재정규화 `createRenormalizedDraftIfAbsent`(같은 input_hash 기존 버전이 있어야 하고 새 structure_version이면 새 003 DRAFT, 최종화 시 139는 NOTICE_VERSION_CREATED/ADDED — 12-5 B, BE3 회신 2026-11-04. 운영 진입점 없음), 초기 수집 품질 `QualityState.initialCollecting()`(NOT_READY·collection RUNNING·나머지 NOT_STARTED·UNREVIEWED, ERD 11-03 개정 9항 방향), 수집 루프는 `ServiceNoticeObservations.located()`로 거절·중복 정리·충돌 뒤에도 응답 `/response/body/items/{i}` 원래 위치를 보존(기관·금액 저장기 원천 위치용) | 버전 생성·품질 변경 트랜잭션 | 003 `FOR UPDATE` → seq+1 | `QualityTransitionServiceTest`(초기 봉투 불일치 거절·seq 증가·멱등·롤백), `NoticeRevisionWriterTest`(한 트랜잭션·롤백 시 0행·같은 입력 UQ), `NoticeRevisionIdempotencyTest`(초기 RUNNING·003=015 seq1, 같은 입력 재수집 0건 추가, 입력 변경 시 새 버전, FINALIZED 재관측, 동시 4건 수집 1건 생성, 페이지 실패 롤백 후 재수집), `NoticeRevisionOutboxFailureTest`(DRAFT 생성은 139 기록기 미호출), `NoticeRevisionIdempotencyTest`의 구조 버전만 다른 정기 수집 재관측·재정규화 새 버전·기존 입력 없는 재정규화 거절 | 구현(74 후속, 2026-11-03). 품질 하향 시 113 게시 차단 호출은 BE3 차단 함수 협의 중이라 미연결. 2026-11-04 수집 경로 연결: `NoticeCollectionService` 페이지 트랜잭션에서 정상 판정·002 등록 뒤 `NoticeDraftInputs.fromListItem` → `createDraftIfAbsent` → DRAFT면 `NoticeBasicDataWriter.write`(어느 단계든 실패하면 페이지 전체·checkpoint 롤백, 작업은 COLLECTOR_ERROR 재시도 가능 실패). 입력 구성(ERD 2026-11-04): `input_components_json` = {schema `notice-input.g2b-servc.v1`, components list_item(원문 item `[item]` 정규 JSON SHA-256, COLLECTED)·basis_amount·license_limit·participation_region(2026-11-04 연결: 정상 판정 공고마다 트랜잭션 밖에서 75 클라이언트로 공고번호 조회, 페이지마다 041 기록, `NoticeLookupInputJudge.judgeFetch`로 전체 확보 확인 → 반환 합 = total_count > 0이면 COLLECTED(모든 페이지 item의 직계 자식 {요소명: 텍스트} 원문 맵을 정규 JSON 바이트순 정렬·중복 유지한 배열의 SHA-256), 두 건수 0이면 EMPTY. 조회 실패·전체 확보 판정 불가는 페이지를 저장하지 않고 checkpoint 유지·041 보존, 047은 클라이언트 기존 분류(retryable)대로, 확보 판정 불가는 사유별: 최대 페이지까지 받아도 모자람 → LOOKUP_PAGE_LIMIT_EXCEEDED(재시도 불가, 목록 PAGE_LIMIT_EXCEEDED와 같음), 페이지 사이 total_count 변동·합 초과·전체 전 빈 페이지 → LOOKUP_COUNT_CHANGED(재시도 가능, 047 기존 한도·대기), 건수 없음 → LOOKUP_COUNT_MISSING(재시도 불가). v1은 세 조회 모두 필요, 목록 필드로 비적용 추정 안 함)}. 원천 위치에 조건 조회 페이지 호출마다 record_locator `/response/body`·source_field_path `/totalCount`·page_no. 버전: `createOrRefreshDraft` — 같은 input_hash면 재관측, 같은 공고·차수의 최신이 DRAFT이고 목록 항목 해시·schema·structure가 같으면 그 DRAFT의 input_components_json·input_hash·input_source_refs_json을 한 문장으로 갱신하고 저장값 재계산 해시 일치 확인(같은 TX), 최신이 FINALIZED이거나 목록 항목이 다르면 새 DRAFT. 기존·FINALIZED 행 덮어쓰기·삭제 없음. 문서 등록(2026-11-04): DRAFT면 같은 페이지 TX에서 `NoticeDocumentRegistrar` — 원천 파일명·URL이 모두 있는 규격서(ntceSpecDocUrl{n}·ntceSpecFileNm{n})만 006 PENDING·NOT_STARTED·ACTIVE(source_document_key `ntceSpecDocUrl{n}`, original_name·source_url 원문 그대로, source_refs = 목록 041 위치의 두 필드)와 032 연결(source_attachment_no `n`, canonical_item_id `attachment/SPECIFICATION_ATTACHMENT/{n}` BE2 잠정 키). 같은 버전 재기록은 기존 행, 다른 값은 거절. 표준 공고서·파일명만·URL만 첨부는 계약 미정이라 등록 안 함(건너뜀 번호 로그). 다운로드·007 저장은 연결 안 함, `input_hash` = 그 객체의 BE2 정규 JSON SHA-256(`NoticeCanonicalJson`, 고정 벡터 `NoticeInputHashVectorTest`), DB는 구조·schema 일치만 검사(`V202611041000_02`). canonical: structure_version `notice-canonical.g2b-servc.v1`, 항목은 확정 매핑 기관 2·금액 3(원문 값, 정규화 없음), canonical_hash = {schema, items: {parse_status, value}} SHA-256. notice_title ← bidNtceNm(공백이면 003 미생성), unified_notice_no·business_division_name·notice_published_at은 매핑 미확정으로 NULL. 봉투는 `{"overall_status": <d_overall_status>, "quality_state_json": {collection_status, extraction_status, normalization_status, review_status}}`로 003 두 컬럼과 같은 값·같은 키(015 CHECK·`fn_check_quality_state_json`). 003 생성과 seq=1 초기 전이(previous `{"initial": true}`)는 같은 트랜잭션. 품질 하향(overall BLOCKED 등) 시 게시 차단(113)도 같은 트랜잭션·같은 003 `FOR UPDATE` 아래(ERD 43행, 5.3; 113은 BE3 소유라 차단 함수 제공 방식 협의). `collection_status = SUCCEEDED`의 의미(목록 행 수신 vs 필수 입력 확보)는 정의안 제시(74 보고서 4차), FINALIZED·`canonical_payload`·`input_hash`는 별도 합의 |
| 부모 버전은 같은 `opportunity_kind`의 ANNOUNCEMENT이고 다른 공고, 체인 순환 금지 | 003 tg_revision_parent_chain | `NoticeRevisionWriter` | 공고 버전 적재 트랜잭션 | 부모·자식 003 id 순서로 잠금 | 같은 공고 부모 거절 / 순환 거절(자기 참조는 DB CHECK) | 예정 |
| `canonical_payload.*.source_refs[]`·`input_source_refs_json`의 `api_call_id` 존재 확인 | 003 tg_json_ref_exists | `NoticeRevisionWriter` | 공고 버전 적재 트랜잭션 | 없음(041은 DELETE 금지) | 없는 호출 참조 거절 | 예정(041 `api_call`은 공통 `V202610261531_01`로 backend에 있음. 서비스 구현만 남음) |
| 신규·정정 공고 버전의 DRAFT→FINALIZED 전이와 같은 트랜잭션에 PUBLIC_ONLY·COMPANY_SHARED 두 행 생성(DRAFT 생성 시 없음, BE3 회신 2026-11-04), `source_notice_version_no` = 003 `revision_no`. 한 행만 생성 금지 | 139 전달 방식 확정 | `NoticeOutboxWriter.recordVersionCreated`(활성 트랜잭션 필수, 두 행 각각 새 id, payload = 10.1 `ReanalysisRequest`: trigger NOTICE_VERSION_CREATED·changeType ADDED·companyId 없음·sourceVersions.noticeVersionId/No·affectedNoticeIds=[공고 id]) | 공고 버전 최종화 트랜잭션 | 002 → 003 `FOR UPDATE` 아래 생성(호출자 `NoticeRevisionFinalizer`) | `NoticeOutboxWriterTest`: 두 basis 행·본문 / 같은 버전 재기록은 UQ로 기존 id / 트랜잭션 밖 거절 / 롤백 시 0행 | 구현(74 후속, 2026-11-03). `changedResource.type`·`aggregate_type` = `NOTICE_VERSION`, id = 003 id, version = revision_no(BE3 수용 2026-11-03). 원인 공고 확인 어댑터 `ChangedNoticeResolver.changedNotice`(003 소속 조회, sourceVersions.noticeVersionId/No·version 불일치는 400, 없음 404, 최신 버전 대체 없음; BE3 포트 `ReanalysisNoticeSource`는 origin/ec에만 있어 backend 편입 후 연결). 10.5 "문서 목록"은 10.1 본문에 칸 없음. 정정(NOTICE_CORRECTED)은 정정 판정 합의 후. 매핑 오류 재정규화 새 버전도 NOTICE_VERSION_CREATED/ADDED(BE3 회신 2026-11-04, revision_no가 달라 UNIQUE 충돌 없음). 호출: `NoticeRevisionFinalizer.finalizeDraft`(최종화 조건 미합의로 운영 경로 없음) |
| 전달 후 `event_type`·`aggregate_id`·`payload_json`·`occurred_at`·`source_*` 변경 거절, DELIVERED→QUEUED 역전 거절, FAILED→QUEUED는 운영 재처리만(`attempt_count`=0) | 139 tg_outbox_immutable_after_delivery | 공통 `OutboxDispatcher`(결과·실패 UPDATE는 lease_token·DELIVERING 조건) | 발송·재처리 트랜잭션 | `FOR UPDATE SKIP LOCKED` | 전달 후 payload 변경 거절(payload를 바꾸는 경로 없음) / 운영 재처리 경로 미구현 | 부분 구현(공통 발송기 범위) |
| claim 후 DELIVERING+lease 커밋 → 외부 호출 → 같은 `lease_token`일 때만 완료 UPDATE, 만료 DELIVERING은 QUEUED로 회수 | 139 발송 규칙 | `NoticeOutboxDispatcher`(공통 `OutboxDispatcher` 상속, 5초 dispatch·60초 회수, BE3 `ReanalysisRequestGateway` 빈 없으면 선점 안 함) | claim·완료 별도 트랜잭션 | `FOR UPDATE SKIP LOCKED` | `NoticeOutboxDispatcherTest`: 두 basis 각각 DELIVERED / 한 행 실패는 그 행만 재시도 / 본문 역직렬화 실패는 `PAYLOAD_DESERIALIZATION_FAILED` 코드로 구분 기록 / 접수 빈 없으면 QUEUED·시도 0 | 구현(74 후속, 2026-11-03) |
| DELETE 거절 | 139 | 앱 롤 DELETE 권한 미부여 | — | — | — | 예정(권한 설정 시) |
| 공고 취소는 재분석 outbox를 만들지 않고 동기 무효화 | 139·002 계약 | `NoticeCancellationService` | 취소 트랜잭션 | 7절과 같음 | 취소 시 139 행 0건 | 예정 |

### 10. 근거 구간 (009)·원천 관측 (018·029·036~038)

| 규칙 | ERD 근거 | 구현 위치(예정) | 트랜잭션 | 잠금 | 검증 테스트(예정) | 상태 |
|---|---|---|---|---|---|---|
| `availability_status`(AVAILABLE·SOURCE_DELETED) 변경은 BE2 전용 서비스 경로로만 | 009 설명 | `EvidenceSpanAvailabilityService` | 근거 상태 변경 트랜잭션 | 009 `FOR UPDATE` | 다른 경로의 상태 변경 없음 / AVAILABLE→SOURCE_DELETED 전환 | 예정 |
| 원천 삭제 후에도 과거 근거 ID·고정 입력 유지, 파기 전 사용 차단은 BE1 공개 조회 계약으로 전달 | 009 설명 | `EvidenceSpanAvailabilityService` + BE1 공개 조회 계약 | 위와 같음 | 위와 같음 | SOURCE_DELETED 근거 행 삭제 없음 / 공개 조회 매핑(AVAILABLE·BLOCKED·DELETED·NOT_FOUND)은 009 값으로 저장하지 않음 | 예정 |
| `raw_values_json` 저장 전 인증키 마스킹·제거(DB 함수는 남은 인증키 이름을 거절하는 마지막 방어선) | 공통 JSON 계약 v3, 018·029·038 | 원천 관측 저장 서비스 + 공통 `SensitiveDataMasker` | 관측 저장 트랜잭션 | 해당 없음 | 인증키 포함 원본 저장 시 마스킹된 값만 저장 | 예정 |
| 036~038 `source_ref_json` 안의 `api_call_id`는 같은 행 `api_call_id` 컬럼과 일치(실제 존재는 FK `V202610281916_02`) | 036~038 설명, 공통 JSON 계약 v3 | 발주계획 하위 관측 저장 서비스 | 관측 저장 트랜잭션 | 해당 없음 | 컬럼과 다른 `api_call_id` JSON 거절 | 예정 |

### 11. 공고 문서 (006)·원본 파일 (007)

DB에는 DOMAIN·CHECK·UNIQUE·FK만 있다. 006 DOMAIN 값은 BE2 구현 시작값(2026-10-28)이며 ERD 반영 전이다. BE3가 2026-10-29 상세회신에서 아래 조건을 붙여 **조건부 수용**했다(ERD 반영·코드 대조는 BE3 진행 예정, 완료 아님). 이전 판의 "BE3 회신(2026-10-28) 동의" 표기는 BE3 문서·명세에서 근거를 확인하지 못해 이번 회신으로 대체한다.

- `document_status` ACTIVE·DELETED는 저장 상태다. ACTIVE가 분석 근거 사용 가능을 보장하지 않는다.
- `document_role`은 두 원천 위치 범위로만 쓴다. 다른 첨부 종류를 둘 중 하나에 임의 배정하지 않고, 필요하면 값을 확장한다.
- `download_status`와 파일 존재·사용 가능 여부 검증은 따로 한다.
- `extraction_status`는 기존 채택 결과를 보존하고, `UNSUPPORTED_FORMAT`을 003 단계 상태로 복사하거나 NOT_APPLICABLE로 통과시키지 않는다.

| DOMAIN | 값 |
|---|---|
| `d_document_document_role` | STANDARD_NOTICE(`stdNtceDocUrl`), SPECIFICATION_ATTACHMENT(`ntceSpecDocUrl1~10`) |
| `d_document_download_status` | PENDING, DOWNLOADED, URL_INVALID, FAILED |
| `d_document_extraction_status` | NOT_STARTED, RUNNING, SUCCEEDED, PARTIAL, FAILED, UNSUPPORTED_FORMAT (NOT_APPLICABLE 없음) |
| `d_document_document_status` | ACTIVE, DELETED(ERD 2.4.4 필수값) |

| 규칙 | ERD 근거 | 구현 위치(예정) | 트랜잭션 | 잠금 | 검증 테스트(예정) | 상태 |
|---|---|---|---|---|---|---|
| `extraction_status`는 현재 채택한 결과의 요약이다. 최신 시도의 진행·실패는 015 최신 시도 행에서 본다 | BE3 조건부 수용(2026-10-29 상세회신), AI 계약 H14·H17 | `DocumentExtractionStatusUpdater` | 결과 채택 트랜잭션 | 006 `FOR UPDATE` | 재시도 접수·진행 중에 006 값 유지 | 예정 |
| 채택 결과(SUCCEEDED·PARTIAL)가 있으면 재시도 진행(RUNNING)·실패(FAILED)·미지원(UNSUPPORTED_FORMAT)으로 덮어쓰지 않는다. 006 값은 새 결과를 채택할 때만 바뀐다 | H14·H17, BE3 조건부 수용 조건(2026-10-29) | `DocumentExtractionStatusUpdater` | 결과 채택 트랜잭션 | 006 `FOR UPDATE` | SUCCEEDED 문서의 재시도 실패 후 SUCCEEDED 유지 / 늦게 온 이전 시도 결과로 바뀌지 않음 | 예정 |
| RUNNING·FAILED·UNSUPPORTED_FORMAT은 채택 결과가 없을 때만 쓴다. UNSUPPORTED_FORMAT은 AI 미지원 또는 형식 판정 불가로 실행하지 못한 사유다 | BE3 조건부 수용 조건(2026-10-29, NOT_APPLICABLE로 통과시키지 않음) | `DocumentExtractionStatusUpdater`, AI 요청 전 지원 범위 판정 | 요청 접수 트랜잭션 | 006 `FOR UPDATE` | `file_format` NULL·미지원이면 AI 요청 없이 UNSUPPORTED_FORMAT | 예정 |
| UNSUPPORTED_FORMAT을 003 `quality_state_json.extraction_status`로 그대로 복사하지 않는다(003은 `d_stage_status` 값만 허용) | 4장 품질 상태 JSON, BE3 조건부 수용 조건(2026-10-29) | 공고 품질 집계 서비스 | 품질 전이 트랜잭션 | 003 `FOR UPDATE` | DB: `fn_check_quality_state_json`이 UNSUPPORTED_FORMAT 거절(`Be2DocumentMigrationTest`, 구현(DB)) | 예정 |
| `previous_document_id` 체인 순환 금지 | 006 트리거(재귀 CTE) | `NoticeDocumentWriter` | 공고 버전 적재 트랜잭션 | 003 `FOR UPDATE` 아래 생성 | A→B→A 지정 거절 | 예정 |
| `download_status = DOWNLOADED`이면 `stored_object_id`가 있고, 그 외에는 없다(ERD에 없는 제약이라 DB 미적용) | 006 컬럼 설명 | `NoticeDocumentDownloader` | 다운로드 완료 트랜잭션 | 006 `FOR UPDATE` | 원본 없이 DOWNLOADED 전환 거절 | 예정 |
| 원본은 형식과 무관하게 007에 보존하고, `mime_type`은 원천 값 그대로 저장하고, 실제 파일 형식·AI 지원 판정과 분리한다 | BE3 조건부 수용(2026-10-29) | `NoticeDocumentDownloader` | 다운로드 완료 트랜잭션 | 해당 없음 | 사전 밖 Content-Type도 저장 | 예정 |

첨부 저장 흐름(77번, 2026-10-30): 다운로드 → 저장 → DB 기록

"BE2 제안·미연결"은 담당자 확인 전 BE2 제안이며 운영 저장 경로에서 부르지 않는다는 뜻이다. 다운로더 변경 승인은 이 정책들의 승인을 뜻하지 않는다. 담당자 회신 전에는 실제 저장 경로에 연결하지 않는다. 상태 구분: 구현(미연결) = 순수 로직과 테스트만 있음, BE2 제안 = BE2가 정할 범위의 제안, BE1 설계 대기, BE3 확인 대기.

BE1 공용 기준 회신(2026-10-30, 첨부 저장): 저장 키 확장자는 키 표기일 뿐 형식 판정이 아니며 원천 파일명 확장자(소문자·영숫자 1~10자)를 쓰고 없거나 부적합하면 `bin`. 006 `original_name`은 BE2가 정하고 원문을 보존(DB에 넣을 수 없는 NUL·제어 문자만 제거)하며 경로 구분자 정제는 표시·다운로드 헤더 생성 때 적용. 공용 intent 테이블·미연결 파일 정리 작업은 BE1이 설계해 공유 예정. `retention_class`(007)·`retention_policy_version`(076)은 모듈별이며 공용 값 사전 없음. `storage_uri`는 `{영역 prefix}/{키}` 논리 경로 제안. 영역 간 파일 공유 금지, BE2 안에서 같은 해시를 재사용하면 삭제 전 참조 확인 필요.

| 규칙 | 근거 | 구현 위치 | 상태 |
|---|---|---|---|
| 파일명 네 값을 구분한다: 원천 파일명(원천 API), 응답 파일명(Content-Disposition), 원문(006 `original_name`), 표시용 이름(화면·다운로드 헤더). 표시용 이름은 원문에서 그때 계산하고 원문 자리에 저장하지 않는다 | BE1 회신, BE1 075 `original_name`·`display_name` 분리 | `AttachmentFileNames` | 구현(미연결) |
| 원문은 NUL·제어 문자(Cc)와 짝 없는 서로게이트만 뺀다. 공백·경로 구분자·서식 문자는 그대로 둔다. 공백뿐이면 없는 값 | BE1 회신, 006 `original_name` 공백 금지 | `AttachmentFileNames.originalName` | 구현(미연결) |
| 표시용 이름은 제어·서식 문자 제거, 경로 구분자가 있으면 마지막 구간만(RFC 6266 4.3), 앞뒤 공백 제거, `.`·`..`·빈 값은 없는 값 | BE1 회신(표시·헤더 생성 시 정제) | `AttachmentFileNames.displayName` | 구현(미연결) |
| 파일명 후보는 원천 파일명 → 응답 파일명 순서. 원문이나 표시용 이름이 남지 않는 후보는 건너뛴다. 고른 값과 출처(SOURCE_API·RESPONSE_HEADER)를 함께 돌려준다 | 006 `original_name` NOT NULL | `AttachmentFileNames.select` | 구현(미연결) |
| 저장 키 확장자는 다운로드 전 원천 파일명(표시용 이름 기준)의 마지막 확장자를 소문자로 읽고, `FileStorage.EXTENSION`(영숫자 1~10자)에 맞지 않거나 없으면 `bin`. 응답 파일명은 키를 정한 뒤에 오므로 쓰지 않는다. MIME·파일 형식 판정에 쓰지 않는다 | 파일 저장 키 생성 규칙 `newKey` | `AttachmentFileNames.storageKeyExtension` | 구현(미연결) |
| 후보가 모두 없을 때 대체 이름: 표준 공고서 `표준공고서`, 규격서 `규격서_{순번}`(원천 필드 번호). 만든 이름임을 GENERATED로 함께 돌려준다 | BE1 회신(006 `original_name`은 BE2 결정) | `AttachmentFileNames.fallbackName` | BE2 제안·미연결(아래 "만든 이름 표시 위치" 미정이라 006에 기록하지 않음) |
| 실패 → `download_status`(현재 코드): INVALID_URL → URL_INVALID, 재시도 가능 사유(RATE_LIMITED·SERVER_ERROR·TIMEOUT(408 포함)·IO_ERROR)는 한도 전 PENDING·한도 도달 FAILED, 그 밖(URL_MISSING·NOT_FOUND·HOST_NOT_ALLOWED·TOO_MANY_REDIRECTS·CLIENT_ERROR·TOO_LARGE·EMPTY_BODY)은 미정(006을 바꾸지 않음). 재시도 한도 값·시도 횟수 기록 위치 미확정(정책은 한도 도달 여부를 인자로 받기만 하고 횟수를 저장하지 않음, 운영 미연결) | 006 DOMAIN 정의(V202610291904_02), BE3 회신(2026-11-02) | `AttachmentDownloadStatusPolicy` | 일부 BE3 합의·나머지 제안, 운영 미연결(아래 "BE3 회신 반영") |
| HTTP 408은 TIMEOUT(재시도 가능)으로 분류하고 응답 코드를 남긴다 | BE3 회신(408·429·일시 네트워크·5xx = 재시도 중 PENDING, 한도 소진 FAILED) | `NoticeAttachmentDownloader.classify` | 구현(미연결) |
| 첨부 자체가 없으면(URL·파일명 모두 없음) 첨부 목록에 넣지 않는다(006 행 근거 없음). 파일명은 있으나 URL이 없으면 첨부 목록에서 빼지 않고(누락·성공 처리 금지), 저장 호출은 다운로드·007 예약 없이 내부 실패 사유 `URL_MISSING`을 결과로 돌려준다. **DB 보존은 미구현**: 006 행 생성·원인 기록은 아직 없고, 결과는 메모리 반환뿐이다. 006 상태 대응은 미정이며 006 상태 값을 추가하지 않는다 | BE3 회신(첨부 없음과 URL 없는 실제 첨부 구분) | `NoticeAttachmentSources`(목록 유지), `NoticeAttachmentStorer.store`(원인 반환) | 목록 유지·원인 반환 구현(운영 미연결), 006 행 생성·원인 저장 위치·006 상태는 미구현·제안 |
| 다운로드 실패를 006 `DELETED`나 추출 `NOT_APPLICABLE`로 바꾸지 않는다. 필수 첨부가 실패·미처리면 분석 입력 완료나 추출 성공으로 통과시키지 않는다(FINALIZED·분석·게시 허용은 별도 검증) | BE3 회신(2026-11-02) | 공고 품질 집계(예정) | 합의, 미구현 |
| 재시도마다 새 키를 만든다. 이미 DOWNLOADED인 006의 원본은 다시 받지 않고 덮어쓰지 않는다. 006 중복은 UNIQUE(공고 버전, `source_document_key`)로 막는다 | 같은 키 저장 금지, 006 UNIQUE | `NoticeAttachmentStorer`(키 매번 생성, 006 연결은 `stored_object_id IS NULL AND PENDING` 조건) | 구현(미연결) |
| 순서: 원천을 임시 파일로 받아 해시·크기 계산 → 키 생성 → 007 UPLOAD_PENDING 예약 커밋 → 트랜잭션 밖 `store` → 한 트랜잭션에서 007 STORED + 006 연결(0행이면 현재 상태로 중복 완료·정리 선점·계약 위반 구분). 정리는 오래된 예약을 DELETE_PENDING 커밋 후 삭제 → DELETED/DELETE_FAILED, 멈춘 삭제는 재처리. 진입점은 트랜잭션 밖에서만 실행 | BE1 공용 저장 기준 회신(2026-11-02) | `notice.attachment` 패키지(`NoticeAttachmentStorer`·`NoticeAttachmentCleanup`·`StoredObjectStore`) | 구현(운영 비활성: 빈·스케줄러 미등록). 선행: ~~BE1 UPLOAD_PENDING 공용 마이그레이션~~ → backend `V202611031000_01` 반영(2026-11-03, 테스트 전용 대체 스크립트 제거·실제 마이그레이션으로 재검증), BE2 설정값(보관 등급·정리 대기 시간·재처리 대기 시간) 미정(정리 대기 시간은 소요 시간·재시도 정책 확인 후 공유) |
| 버려진 예약 정리 사유는 BE1과 같은 `UPLOAD_ABANDONED`. 정리 완료(DELETED) 뒤 늦은 업로드의 보상 삭제까지 실패했을 때 DELETED→DELETE_FAILED(`deleted_at` 비움) 되돌림은 `deletion_reason`이 `UPLOAD_ABANDONED`인 행에만 허용. 다른 사유의 DELETED 행은 되돌리지 않고 로그만 남김. 트랜잭션 경계(예약·정리 선점·정리 결과·되돌림 기록 `REQUIRES_NEW`, 완료는 트랜잭션 밖에서 자기 트랜잭션)는 BE1과 같은 기준 | BE1 합의(2026-11-03) | `StoredObjectStore.reopenForCleanup`(사유 조건), `NoticeAttachmentStorageSettings.UPLOAD_ABANDONED` | 구현(미연결) |

BE3 회신 반영(77번, 2026-11-02). 다운로드 상태 사전은 확정, HTTP 오류별 매핑은 미확정이라 아래는 제안이다.

| 상황 | BE3 회신 | 구분 | BE2 현재·제안 |
|---|---|---|---|
| URL 문법 오류·지원하지 않는 주소 | URL_INVALID | 합의 | 구현(INVALID_URL → URL_INVALID) |
| 원천의 실제 404·410 | URL_INVALID 후보, 인증 실패를 숨긴 404·일시 오류와 구분 기준 필요 | 조건부 | 미정 유지. 구분 기준(BE2 제안): 공고번호 재조회는 보조 근거일 뿐 확정 근거가 아님. 같은 URL·같은 응답이 재시도 간격을 두고 반복되고 인증·서명 흔적(401·403·서명 쿼리 만료 등)이 없을 때만 URL_INVALID 후보, 판단할 수 없으면 확정하지 않고 재시도 후 FAILED(원인 기록) |
| 허용 호스트 밖·허용되지 않는 리다이렉트 목적지 | 다운로드 차단, URL_INVALID와 별도 안전 오류 사유 권장 | 합의(차단)·제안(사유) | 차단은 구현(HOST_NOT_ALLOWED, 리다이렉트마다 재검사). 006 대응 미정 |
| 리다이렉트 횟수 초과 | FAILED와 원인 기록 | 제안 | 미정(TOO_MANY_REDIRECTS) |
| 401·403 | 형식 오류로 단정 금지, 인증·서명 만료 구분 | 조건부 | 현재 CLIENT_ERROR에 섞여 있음 → 사유 분리 제안(미구현) |
| 408·429·일시 네트워크·5xx | 재시도 중 PENDING, 한도 소진 FAILED | 합의 | 분류·정책 구현(408 포함). 한도 값·시도 횟수 기록은 없음, 운영 미연결 |
| 크기 초과 | FAILED, 정책상 크기 초과 사유 | 제안 | 미정(TOO_LARGE) |
| 빈 응답 | 성공 처리 금지, 재시도 정책에 따라 대기 또는 최종 FAILED | 합의(성공 금지)·제안(재시도) | 성공 처리 안 함은 구현(EMPTY_BODY), 재시도 여부 미정 |
| 첨부 자체 없음 | 가짜 006 행 만들지 않음 | 합의 | 목록에 넣지 않음(구현). 006 행 생성 자체가 아직 없음 |
| 파일명은 있지만 URL 없음 | 실제 첨부 관측 보존, 다운로드 불가와 원인 기록 | 합의 | 목록 유지·`URL_MISSING` 반환만 구현. DB 보존(006 행·원인 기록)은 미구현, 저장 위치·006 상태는 제안 |

파일명 출처(BE3 회신): `original_name`만으로는 생성 출처를 알 수 없다. 원천/응답 이름의 우선순위, 생성 이름 표시, 생성 정책 버전의 보존 위치를 제안해 달라는 요청이며 `source_refs_json`에 계약되지 않은 키를 넣지 말고 필요하면 명시적 메타데이터 확장을 협의하자는 권장이다. 승인 전에는 컬럼·JSON 키·마이그레이션을 추가하지 않고, 대체 이름을 006에 쓰지 않는다.

만든 이름 표시 위치(BE2 검토, 2026-10-30): 006에는 `original_name` 외에 이름 출처를 담을 컬럼이 없다. `source_refs_json`의 원소는 공용 출처 계약(`fn_check_source_ref_json`: `schema_version`·`api_call_id`·`record_locator`·`source_field_path` 필수)이라 원천 호출을 가리키는 값이고, "이름을 만들었다"는 서비스 판단은 원천 호출이 아니므로 출처 원소로 넣을 수 없다. 공용 계약이 추가 키를 막지 않지만 정해지지 않은 키를 임의로 넣지 않는다. 그래서 기존 구조로는 보존할 수 없다. BE2 제안: ERD 담당(BE3)에 006 이름 출처 컬럼(예: `original_name_origin`, 값 SOURCE_API·RESPONSE_HEADER·GENERATED) 추가를 요청하고, 반영 전까지 대체 이름을 006에 쓰지 않는다. 이 동안 원천 파일명이 없는 표준 공고서는 다운로드 전에 PENDING 006 행을 만들 수 없다(응답 파일명도 없으면 계속 보류). 반영 뒤 GENERATED 이름은 응답 파일명을 얻으면 바꿀 수 있게 하고, SOURCE_API·RESPONSE_HEADER 원문은 바꾸지 않는 것을 함께 제안한다.

`storage_uri` 논리 경로(BE1 제안 상태, `NoticeAttachmentStorageLocation`에 격리해 예약 행에 기록 — 운영 비활성): `{영역 prefix}/{키}`, 예: `notice-attachments/2026/10/{uuid}.pdf`. 대조 결과: `FileStorage.newKey`는 `yyyy/MM/{uuid}.{확장자}`로 영역 prefix를 넣지 않고, `S3FileStorage`의 객체 키는 `area.prefix() + "/" + key`, `LocalFileStorage`는 `{루트}/{area.prefix()}/{key}`다. 따라서 논리 경로는 S3 객체 키와 같은 문자열이 되고 prefix가 두 번 붙지 않는다. 버킷 이름·로컬 루트는 넣지 않는다. 007에 키를 따로 둘 컬럼이 없어 읽을 때 첫 `/` 앞을 영역 prefix로 나눠야 하므로, 키에 영역 prefix를 넣지 않는 현재 `newKey` 규칙을 유지해야 한다. 운영 연결 전 BE1 확정이 필요하다.

막힌 항목(기본값을 넣지 않음): 006 이름 출처·생성 정책 버전 저장 위치(BE3 회신: 명시적 메타데이터 확장 협의), BE1 UPLOAD_PENDING 공용 마이그레이션(정리 방식은 BE1 회신으로 정해짐), 007 `retention_class` 값(모듈별이라 BE2가 정해야 하지만 근거 명세가 없어 정하지 않음. 007 NOT NULL이라 007 생성도 보류), `storage_uri` 확정(BE1 제안 상태), 실패 상태 대응(BE3 확인 대기), 재시도 한도와 시도 횟수 기록 위치, 006·032 행의 선행 003 생성. 영역 간 파일 공유는 금지이고, BE2 안의 같은 해시 007 재사용은 삭제 전 참조 확인 규칙이 정해질 때까지 활성화하지 않는다(파일마다 새 007).

별도 제안(미확정, 코드·SQL에 넣지 않음)
- 공고 품질 집계: BE3 제안은 "필수 문서 전부 채택 SUCCEEDED / 일부 PARTIAL / 전부 실패 FAILED / 정책상 필수 문서 0건일 때만 NOT_APPLICABLE"이다. 채택 결과 없음은 미완료로 집계한다.
- 필수 문서 선정 기준과 저장 위치(006 컬럼 또는 133 `rules_json`의 `document_role` 기준, 품질 전이 `policy_version`에 연결)는 정하지 않았다. "ACTIVE 문서 전부 필수"는 제안일 뿐이다.
- 006 행이 없다는 것만으로 NOT_APPLICABLE로 처리하지 않는다. 첨부 수집 완료 여부와 정책상 필수 문서 0건을 구분하는 기준이 정해질 때까지 보류한다.
- 007 `file_format`: 공용 `d_file_format`(BE3 제안)과 007 전용 사전(BE1 기존 의견) 중 결정 대기.

### 12. 공고 첨부 연결 (032)

DB에는 공고 버전·문서의 존재를 검사하는 FK와 버전별 `canonical_item_id` UNIQUE가 있다. 다운로드 전 `document_id` NULL을 허용한다. 아래 서비스 검증은 아직 구현하지 않았다.

| 규칙 | ERD 근거 | 구현 위치(예정) | 트랜잭션·잠금 | 검증 계획 | 상태 |
|---|---|---|---|---|---|
| 연결한 006 문서의 opportunity_revision_id가 032의 버전과 같아야 한다 | 032 소속 일치 검증 | `NoticeAttachmentWriter` | 003 FOR UPDATE 아래 첨부 연결 | 다른 버전 문서 연결 거절 | 예정 |
| 확정 버전의 canonical 첨부 항목을 재수집으로 덮어쓰지 않는다 | 확정 입력 불변 원칙 | `NoticeAttachmentWriter` | 기존 공고 버전 적재·확정 경로와 동일 트랜잭션 | FINALIZED 변경 거절, 변경 내용은 새 버전 처리 | 예정 |

### 13. 사전규격 문서 (022)

DB에는 상태 DOMAIN·CHECK·UNIQUE·FK만 있다. 아래 서비스 규칙은 아직 구현하지 않았다.

상태 사전(BE3 최종 회신, 2026-10-30 — 2026-10-29 조건부 수용의 확인 종료):

| 컬럼 | DOMAIN | 값 | SQL |
|---|---|---|---|
| `download_status` | 006 `d_document_download_status` 재사용 | PENDING, DOWNLOADED, URL_INVALID, FAILED | `V202610291909_02` |
| `document_status` | 006 `d_document_document_status` 재사용 | ACTIVE, DELETED(022에는 `deleted_at`이 없어 삭제 시각 CHECK 없음) | `V202610291909_02` |
| `extraction_status` | **022 전용 `d_pre_spec_documents_extraction_status`** | NOT_STARTED, RUNNING, SUCCEEDED, FAILED, UNSUPPORTED_FORMAT (**PARTIAL 없음**) | `V202610301000_02`(전용 DOMAIN 생성 + 컬럼 타입 변경) |

022는 결과를 행 안 한 칸(`extracted_text`·`extraction_metadata_json`)에만 저장하고 영역 단위 채택이 없어 006과 의미가 달라 전용 사전으로 나눴다. 006 `d_document_extraction_status`(PARTIAL 포함)는 바꾸지 않는다. 타입 변경은 테이블 파일(`V202610291909_02`)과 분리한 새 파일에서 한다(작성 당시 공유 DB 적용 여부 확인 전이었고, 이후 미적용 확인 후에도 불필요한 수정을 하지 않았다. 머리말 "2차 마이그레이션 묶음 버전 상태").

BE3가 수용한 처리 원칙(2026-10-30). 쓰기 서비스는 아직 없으므로 상태는 모두 "예정"이다.

| 규칙 | 근거 | 구현 위치(예정) | 트랜잭션·잠금 | 검증 계획 | 상태 |
|---|---|---|---|---|---|
| SUCCEEDED는 입력 원본(022 `stored_object_id`·해시)에 대해 사전에 정한 필수 추출 범위를 전부 처리하고 검증 기준을 통과한 결과를 채택했을 때만 쓴다. 비어 있지 않은 텍스트만으로 성공 처리하지 않는다 | BE3 수용(2026-10-30) | `PreSpecDocumentExtractor` | 022 `FOR UPDATE` | 일부 페이지 실패·잘림 결과는 SUCCEEDED가 되지 않음 | 예정(구체 범위·검증 기준은 BE2·AI 후속 계약) |
| 필수 범위를 채우지 못한 부분 추출 결과는 채택하지 않는다. 채택 결과가 없으면 FAILED이고 `extracted_text`에 부분 본문을 넣지 않는다 | BE3 수용(2026-10-30), PARTIAL 제외 | `PreSpecDocumentExtractor` | 022 `FOR UPDATE` | 부분 결과 후 FAILED·본문 NULL | 예정 |
| 전 범위를 처리해도 유효한 텍스트가 없으면 FAILED, 형식 미지원은 UNSUPPORTED_FORMAT으로 사유를 나눈다. 003 품질 상태나 NOT_APPLICABLE로 자동 치환하지 않는다 | BE3 수용(2026-10-30) | `PreSpecDocumentExtractor` | 022 `FOR UPDATE` | 스캔 PDF(문자 층 없음) → FAILED, 미지원 형식 → UNSUPPORTED_FORMAT | 예정 |
| 채택된 성공 결과가 있으면 재시도 진행·실패·미지원으로 상태·본문을 덮어쓰지 않는다. RUNNING·FAILED·UNSUPPORTED_FORMAT은 채택 결과가 없을 때만 쓴다 | BE3 수용(2026-10-30) | `PreSpecDocumentExtractor` | 022 `FOR UPDATE` | 재시도 실패 후 기존 본문·상태 유지 | 예정 |
| 원본 변경은 재시도가 아니다. 같은 022 행의 `stored_object_id`를 바꾸지 않고 새 관측(021·022 새 행)으로 처리하며, 이전 행의 결과를 현재 원본 결과로 표시하거나 복사하지 않는다 | BE2 제안(2026-10-30 회신에 포함) | `PreSpecDocumentDownloader`·사전규격 수집기 | 020 `FOR UPDATE` 아래 관측 갱신 | 재다운로드 해시가 다르면 새 관측 생성 | 예정 |
| 재시도 이력 저장 위치(015는 `opportunity_revision_id` 필수라 022에 쓸 수 없음) | — | 미정 | — | — | 후속 설계 |

후속 항목(이번 MR에 넣지 않음):
- **DB CHECK**(ERD 10-30 022 계약에 반영, 실행 SQL은 후속 작업): ERD 표현 그대로 `CHECK (((extraction_status = 'SUCCEEDED') = (extracted_text IS NOT NULL)) IS TRUE)`, `CHECK ((extracted_text IS NULL OR extracted_text ~ '[^[:space:]]') IS TRUE)`.
  - 정규식은 공백 문자(스페이스·탭·줄바꿈 등)만으로 된 본문을 거절한다. 이전 판의 `btrim(extracted_text) <> ''`는 스페이스만 제거해 탭·줄바꿈만 있는 본문을 통과시키므로 쓰지 않는다.
  - 이 검사는 최소 형식 검사이며 추출 범위·정규화·인코딩 유효성은 서비스의 성공 채택 경로가 담당한다(ERD 10-30).
  - 후속 구현: `V202610301430_02__add_be2_pre_spec_documents_extraction_text_checks.sql`(`ck_pre_spec_documents_succeeded_text`·`ck_pre_spec_documents_extracted_text_not_blank`). **선행 의존성: 2차 묶음의 `V202610301000_02`(022 전용 추출 상태 DOMAIN)** — 2차 묶음이 backend `6f4aec9`로 병합·배포되어 충족(2026-10-30).
  - 버전 기준(2026-10-30 재확인): backend `6f4aec9` 최대 `V202610301000_02`(2차 묶음 배포분), 다른 열린 MR에 이보다 높은 버전 없음 → `V202610301430_02` 유지. 병합 직전 다시 확인한다.
  - 검증: 일회용 PG16에 backend 마이그레이션 50개 적용(운영 재현) 후 이 파일 적용·validate·재실행 0건 확인.
  - `NOT VALID`를 쓰지 않는다. 위반 행이 있으면 마이그레이션이 실패하고 전체 롤백된다(별도 PG16 검증 DB에서 확인). 최초 작성 시점(2026-10-30 오전)에는 운영 DB에 022 테이블이 없었으나, 2차 묶음 배포(backend `6f4aec9`)로 생겼다. 현재 운영 022 행 수·위반 여부는 확인하지 않았다. **병합·배포 전에 배포 담당이 운영 022의 행 수와 두 CHECK 위반 행 유무를 읽기 전용으로 확인**한다.
  - 공백 판정은 DB의 LC_CTYPE에 따른다. `en_US.utf8` 검증 DB에서 U+3000·U+2003은 공백으로 거절되지만 U+00A0(NBSP)·U+200B·U+FEFF만으로 된 본문은 통과한다. ERD 표현의 한계이며, 운영 DB의 LC_CTYPE 확인과 서비스 정규화 경로의 처리 여부는 후속 확인 사항이다.
- **후속 계약에 기록할 보완 사항(BE3 최종 회신)**
  - 이전 성공 결과가 분석 고정 입력·근거로 쓰였다면 새 결과로 교체한 뒤에도 재현할 수 있게 보존한다.
  - 종료된 시도의 동일·상충 결과는 `attemptId`와 결과 지문으로 판정한다. 보존하지 않은 과거 결과와의 동일성까지 판정한다고 정의하지 않는다.
  - 과거 시도의 늦은 응답은 현재 결과에 반영하지 않는다.
  - 실행 중단·시간 초과·재시작·늦은 응답 차단 기준은 쓰기 서비스 구현 전에 확정한다.
  - `extraction_metadata_json`의 키, 전체 시도 이력, 이전 성공 결과 보존 구조는 후속 설계다.
  - 구체적인 필수 추출 범위와 검증 기준은 BE2·AI 후속 계약으로 정한다.
| `download_status = DOWNLOADED`이면 `stored_object_id`가 있다(DB 미적용) | 022 컬럼 설명 | `PreSpecDocumentDownloader` | 022 `FOR UPDATE` | 원본 없이 DOWNLOADED 전환 거절 | 예정 |
| `document_status = DELETED`의 삭제 시각은 022에 컬럼이 없어 기록하지 않는다 | 022 컬럼 구조 | — | — | — | ERD 그대로 |

### 14. 자격 조건 (010)

DB에는 DOMAIN·CHECK·UNIQUE·복합 FK만 있다. 아래 규칙은 아직 구현하지 않았다.
트리 구조(BE3 조건부 수용, 2026-10-29): `rule_kind = 'LOGICAL'`과 `logical_operator`가 그룹을, CONDITION이 잎을 표현한다. CONDITION은 연산자를 두지 않고 LOGICAL 자식 구조와 함께 검증 계약에 포함한다. `parent_rule_id IS NULL AND is_mandatory`인 루트가 필수 조건 그룹이며, LOGICAL 노드도 같은 버전에서 102 결과 1행을 가진다. FINALIZED 공고 버전 안의 010 행 ID는 바뀌지 않는다. 확정 후 새 추출 결과의 반영 방식은 BE3와 B안(결과 세트·채택 포인터) 방향으로 협의 중이며 구조 확정 전에는 010~106 쓰기 서비스를 만들지 않는다.

| 규칙 | ERD 근거 | 구현 위치(예정) | 트랜잭션·잠금 | 검증 계획 | 상태 |
|---|---|---|---|---|---|
| 상위 체인 순환 금지 | 010 트리거(재귀 CTE) | `EligibilityRuleWriter` | 003 `FOR UPDATE` 아래 버전 단위 적재 | A→B→A 거절 | 예정 |
| 확정 버전의 010 INSERT·UPDATE·DELETE 거절, FINALIZED 행 ID 불변 | 010 트리거(현행 ERD), 1.2 잠금. B안 확정 시 결과 세트 기준으로 변경 | `NoticeRevisionWriter` | 003 `FOR SHARE` 후 상태 확인 | 확정 버전 쓰기 거절 | 예정 |
| NOT 노드 자식 1개, AND/OR 최소 자식 수 | 010 "판정정책 버전으로 검증" | `EligibilityTreeValidator` | 버전 확정 전 검사 | NOT 자식 2개 거절 | 예정(최소 자식 수는 정책 버전 확정 대기) |
| CONDITION 잎은 `logical_operator`를 두지 않는다(ERD CHECK는 LOGICAL 방향만) | BE3·AI 트리 구조 | `EligibilityRuleWriter` | 위와 같음 | CONDITION + 연산자 거절 | 예정 |
| 적용 문맥(`application_scope`·`subject_role`)은 노드마다 명시하고 상위에서 상속하지 않는다. AI 값이 기존 사전에 대응하지 않으면 사전에 추가하지 않고 `review_required = true`로 남긴다 | AI 회신, 기존 DOMAIN | `EligibilityRuleMapper` | — | 대응 없는 값은 검토 필요로 저장 | 예정 |
| 기준일을 확정할 수 없으면 `basis_date` NULL, 원문은 보존 | AI 회신 | `EligibilityRuleMapper` | — | 모호한 기준일 NULL 저장 | 예정(원문 보존 위치는 `predicate_json` 계약 확정 대기) |
| 예외 연결은 추적용이며 판정 의미는 논리 트리(NOT 등)로 표현한다. 불명확한 조건은 임의 완성하지 않고 `review_required = true` | AI 회신 | `EligibilityRuleMapper` | — | 예외만 있고 트리 없는 조건 거절 | 예정 |
| REQUIREMENTS 매핑: ELIGIBILITY → 010, EVALUATION → 012, SUBMISSION → 106, TASK → 011(사전 확정 대기). UNCLASSIFIED는 원본 결과·검토 이력에 보존하고 자동 배치하지 않는다 | AI 회신 | `RequirementsResultMapper` | 결과 채택 트랜잭션 | UNCLASSIFIED 항목이 010~012·106에 생기지 않음 | 예정 |
| 참조 항목·근거의 공고 버전 소속 일치 | 010 트리거 설명 | `EligibilityRuleWriter` | — | 다른 버전 근거 거절 | 예정 |

### 15. 추출 후보 ↔ 채택 대응 (`extraction_candidate_mapping`, 2026-11-10)

BE3 1단계 추출 후보를 BE2 채택 고정 ID(010 조건·012·S3 대표 011)에 대응한다(BE3 포트 `NoticeExtractionCandidateMappingSource.findMapping(noticeVersionId, DocumentExtractionResponse)`). 마이그레이션 `V202611100900_02`. ERD 번호는 아직 없다(아래 ERD 변경 요청).

스위치 `sai42.notice.candidate-mapping.enabled`(기본 false): 꺼져 있으면 계산·저장 없이 항상 승인 대기(empty)다. 켜면 자동 대응된 공고에서 BE3 유료 2·3단계가 열릴 수 있으므로 BE3와 시점을 맞춘다.

| 규칙 | 근거 | 구현 위치 | 트랜잭션·잠금 | 검증 | 상태 |
|---|---|---|---|---|---|
| 대응 규칙(`candidate-matcher/v1`): 후보 인용마다 009를 하나로 찾고(문서·쪽·인용문 포함), 인용별 013 대상의 교집합이 하나면 대응(`EVIDENCE_013`). 자격 후보가 여럿으로 갈리면 후보 제목·인용문이 조건 원문과 공백 정규화 뒤 완전히 같은 하나(`EXACT_TEXT`). 평가 후보가 013으로 안 맞으면 012 제목이 같고 같은 문서·쪽인 하나(`TITLE_EXACT`, 임시) | BE3 11-09 확정 | `ExtractionCandidateMatcher` | 읽기 전용 | BE3 표본 8개 전부 대응 | 구현 |
| LOGICAL 묶음(010)은 대응 대상에서 뺀다. 과업은 S3 대표 011로만 대응하고 MERGED 구성원의 근거는 대표로 모은다 | BE3 11-09 확정 | `ExtractionCandidateMatcher` | — | 대표 대응 | 구현 |
| 한 고정 ID에 후보 둘 이상이면 모두 대응 취소(`FIXED_ITEM_SHARED`) | BE3 포트 불변식 | `ExtractionCandidateMatcher` | — | 포트 레코드 생성 통과 | 구현 |
| 추출 후보 전부와 채택 과업 전부가 대응될 때만 값을 준다. 하나라도 남으면 `PENDING_REVIEW`로 저장하고 empty(승인 대기) | BE3 11-09 확정 | `NoticeExtractionCandidateMappingAdapter` | 저장 트랜잭션 | 과업 후보 하나를 빼면 empty | 구현 |
| 같은 키(공고 버전, 추출 체크섬, 채택 묶음, 포인터 세대)는 한 행만 두고 처음 저장한 값을 돌려준다(`approved_at` 고정). 채택이 바뀌면 새 키라 새로 계산한다 | BE3 포트 계약 | `ExtractionCandidateMappingStore.saveIfAbsent` | UNIQUE + `ON CONFLICT DO NOTHING` | 같은 입력 두 번 = 같은 값 | 구현 |
| 승인 행(`APPROVED`)은 남은 후보·남은 과업이 없어야 한다 | DB CHECK | — | — | 미완 행을 APPROVED로 바꾸면 거절 | 구현(DB) |
| 사람 검토(`REVIEWED`) 승인 경로 | BE3 포트 `ApprovalSource.REVIEWED` | 미정 | — | — | 예정(담당·화면 미정) |

### 16. 9.6 과업 근거 (011 → 013 → 009, 2026-11-10)

| 규칙 | 근거 | 구현 위치 | 트랜잭션·잠금 | 검증 | 상태 |
|---|---|---|---|---|---|
| 채택 과업(S3 대표 011)의 허용 공고 근거 = 대표 011과 그 대표로 MERGED된 구성원 011의 013 `DIRECT`·`EQUIVALENT`가 가리키는 009 합집합(중복 없음) | BE3 11-09 요청 | `CoreTaskEvidenceSpans` | 읽기 전용 | 대표 + MERGED 구성원 근거 합집합 | 구현(BE3 포트 `CoreTask.evidenceSpanIds` 연결은 BE3 MR 병합 뒤) |
| 근거가 있는 과업과 0건인 과업이 섞이면 과업 영역 NOT_READY·`TASK_EVIDENCE_EMPTY`. 전부 0건이면 013 도입 전 채택으로 보고 그대로 준다 | BE3 11-10 확정 | `NoticeFixedInputPortAdapter` | — | 일부 0건 보류, 전부 0건 READY | 예정(브랜치 `S15P31A509-be2-task-evidence-port`) |

### 17. 팀 메모 삭제 (148 `company_notice_memos`, 2026-11-10)

| 규칙 | 근거 | 구현 위치 | 트랜잭션·잠금 | 검증 | 상태 |
|---|---|---|---|---|---|
| 메모를 삭제하면 `deleted_at`을 채우면서 본문을 `[삭제된 메모]`로 즉시 덮어쓴다(원문 보관 없음). 기업 정리 때는 삭제 표시된 행까지 실제로 지운다 | 약관 v0.3 검토 | `NoticeMemoService.delete`, `CompanyNoticeDataCleanup` | `version` 낙관적 잠금 | 삭제 뒤 DB 본문이 원문이 아님 | 구현 |

### ERD 변경 요청(ERD-CR 대상, 반영 전)

상태 열은 BE3 2026-10-29 상세회신 기준이다. "조건부 수용"은 ERD 반영·코드 대조 완료를 뜻하지 않는다.

| 대상 | 현재 ERD(10-29) | 요청 내용 | SQL | 상태 |
|---|---|---|---|---|
| 006 사전 4개 | 팀 확정 사전(`document_status` DELETED만 필수 명시) | BE2 구현값 표기(11절 표). `extraction_status`는 "현재 채택 결과 요약, 최신 시도는 015, 003 `d_stage_status`와 다른 사전" 설명 추가 | `V202610291904_02` | 조건부 수용(11절 조건) |
| 007 `mime_type` | DOMAIN `d_stored_object_mime_type` | text(원천 값 보존)로 전환, 사전 폐기. `file_format`은 별도 결정 | `V202610291903_02` | 조건부 수용(형식 판정 분리) |
| 022 `mime_type` | DOMAIN `d_pre_spec_documents_mime_type` | text(원천 값 보존)로 전환, 사전 폐기 | `V202610291909_02` | 조건부 수용 |
| 022 `download_status`·`document_status` | `d_pre_spec_documents_download_status`·`_document_status` | 006 DOMAIN 재사용으로 표기, 022 전용 사전 폐기 | `V202610291909_02` | **확정**(BE3 최종 회신, 2026-10-30) |
| 022 `extraction_status` | `d_pre_spec_documents_extraction_status`(값 미기재) | 같은 이름의 022 전용 사전 유지, 값 NOT_STARTED·RUNNING·SUCCEEDED·FAILED·UNSUPPORTED_FORMAT 표기(PARTIAL 없음), 상단 "조건부 항목 — 022 상태 DOMAIN 재사용" 절 정리 | `V202610301000_02` | **확정**(BE3 최종 회신, 2026-10-30). ERD 022 컬럼표 반영 완료(10-30판 ERD, backend `8621fd7`에 반영) |
| 010 `rule_kind` | 팀 확정 사전(LOGICAL만 필수 명시) | LOGICAL·CONDITION으로 표기 | `V202610291911_02` | 조건부 수용(CONDITION 연산자 없음·LOGICAL 자식 구조 검증) |
| 032 `attachment_role` | `d_notice_attachment_attachment_role` | 006 `d_document_document_role` 재사용으로 표기 | `V202610291907_02` | 조건부 수용(같은 원천 역할 범위) |
| `extraction_candidate_mapping`(새 테이블) | 없음 | 추출 후보 ↔ 채택 대응 저장 테이블을 ERD에 추가(15절). 키 (opportunity_revision_id, extraction_checksum, adoption_bundle_id, pointer_seq), DOMAIN `d_extraction_candidate_mapping_status`(APPROVED·PENDING_REVIEW)·`d_extraction_candidate_approval_source`(AUTO_MATCH·REVIEWED), FK 003·채택 묶음 | `V202611100900_02` | 요청(2026-11-10, 운영 반영됨) |

## BE3

(BE3 테이블 마이그레이션과 함께 추가. `docs/BE3/be3-db.md`의 DB 함수 유지 범위와 함께 정리)
