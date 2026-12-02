# 대화 SSE 전송 계약

작업289, backend `99e2cb49` 기준. 모델 토큰 스트리밍이 아닌 HTTP 이벤트 전송 개선이다.

## 요청과 이벤트

`POST /api/v1/conversations/{id}/messages/stream`의 요청 본문과 인증은 유지한다.

1. 최초 요청의 권한·입력·멱등·예산 검사는 응답 전 기존 `claim`에서 실행한다. 실패하면 기존 HTTP 오류 응답이다.
2. 수락하면 `text/event-stream`, `Cache-Control: no-store`, `X-Accel-Buffering: no`로 응답한다.
3. `message.started`를 생성 완료 전에 전송한다. `messageId`와 `replayed`를 포함한다.
4. 신규 생성에 한해 `message.progress`의 `phase: GENERATING`을 보낸다. 생성 중에는 15초마다 SSE 주석 `:keep-alive`를 보내 nginx의 65초 무응답 제한에 걸리지 않도록 한다. 이 이벤트는 생성 진행 안내이며 검증된 답변이나 토큰 수가 아니다.
5. 기존 생성·JSON 검증·저장이 끝난 뒤 근거를 다시 인가한다. 정보 요청 처리를 마친 후 재인가를 한 번 더 수행한다.
6. `evidence` → `delta` → `references` → `info.requested`(있는 경우) → `message.completed` 순서로 보낸다. 답변 `delta`는 검증된 전체 본문 한 개이며 인위적으로 토큰처럼 나누지 않는다.
7. 생성 실패·결과 미준비·근거 회수·후속 처리 실패는 `error`의 `code: HISTORY_RECOVERY_REQUIRED`, `status`(현재 DB 실행 상태), `retryable: false` 후 연결을 마친다. 현재 상태를 인가해 조회할 수 없으면 UNKNOWN이다. RESERVED는 생성 중 이력 재조회, FAILED/UNKNOWN/CANCELLED는 해당 상태에 맞는 복구 안내에 사용하고 무조건 재송신하지 않는다. 원본 예외·공급자 응답은 전송하지 않는다. `message.completed`는 보내지 않는다.

## 재접속·취소·실행 제한

- 네트워크 단절·90초 연결 제한은 명시적 취소와 다르다. 이미 시작한 생성을 중단하거나 새 모델 호출로 재시도하지 않는다. 검증·저장 가능한 결과는 이력으로 남긴다.
- 클라이언트는 끊김/오류 후 `GET /api/v1/conversations/{id}`로 상태와 이력을 조회한다. 전송을 재시도할 때 같은 `clientMessageId`를 유지한다. 실행 중인 같은 요청은 새 생성 없이 복구 안내로 끝나고, 완료한 같은 요청은 보관 결과를 재인가해 전송한다.
- 명시적 취소는 기존 `POST /{id}/messages/{clientMessageId}/cancel`을 사용한다. 작업자 시작 전에 이미 취소/만료된 실행은 공급자를 호출하지 않는다. 호출 중 취소는 기존 DB 상태 조건으로 늦은 성공 저장을 막는다. 이미 전송된 공급자 호출의 즉시 중단·비용 반환을 보장하지 않는다.
- 동시 작업은 프로세스당 최대4개다. 포화/종료 중에는 메시지·예산 예약 전 기존 `TOO_MANY_REQUESTS` 오류로 거절한다. 전용 고정 작업자만 사용하며 전역 MVC 실행기는 변경하지 않는다. claim은 공유 생명주기 읽기 잠금으로 동시 실행하며 전역 직렬화하지 않는다. 종료 시에만 쓰기 잠금을 잡는다. 요청 MDC는 작업자에 복사하고 종료 시 비운다.
- 정상 애플리케이션 종료에서 신규 작업을 막고 최대60초 동안 진행 작업 종료를 기다린다. 강제 프로세스 종료에 대한 새 복구/정산 정책은 추가하지 않는다. 기존 RESERVED 만료·UNKNOWN·장부 규칙을 유지한다.
- 공급자 토큰 스트리밍, 유료 실호출, 운영 프록시/FE 종단, 예산 정산 후속 작업256 통합은 이 변경의 완료 범위가 아니다.

## 검증 구성

- `ConversationStreamHttpTest`: 실제 Tomcat/DispatcherServlet·HTTP 소켓·현행 SecurityConfig/CurrentUserArgumentResolver 사용. JWT 검증과 영속 서비스만 모의 처리한다. 생성 전 이벤트, 중복/재전송, 단절, 취소, 오류 비노출, 근거 회수, 인증401, 처리 상한을 확인한다.
- `ConversationStreamPersistenceTest`: 새 전용 PostgreSQL에 실제 Flyway·ConversationService·비동기 작업자를 연결한다. 공급자/소속 확인만 모의 처리해 실제 저장·재조회·취소 전후 경계를 확인한다.
- 기존 대화·공고조회 회귀시험 및 bootJar는 작업289 실행 결과에 기록한다. 이는 추천 품질·사람 검수·운영 배포 검증이 아니다.
