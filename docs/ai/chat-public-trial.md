# 공개 데이터 체험·회원 대화 연결

FE → 인증된 BE `/api/v1/conversations` → 내부 Python `/internal/chat/answer` 순서다. FE는 내부 AI 주소·키·GMS 키를 받지 않는다. 기존 생성/이력/SSE/취소 계약은 chat-api-sse-contract.md를 따른다. 생성/목록의 dataBasis는 PUBLIC_ONLY 또는 COMPANY_SHARED다.

ADMIN_CANDIDATE + PUBLIC_ONLY만 체험을 만든다. 공개 공고·공개 근거·공고 검색만 사용한다. 기업 프로필/문서/추천/저장/준비/정보응답 쓰기는 사용하지 않는다. 공개 대화는 회원 승격 후에도 PUBLIC_ONLY다. 후보는 기존 COMPANY_SHARED 이력을 볼 수 없다.

계정 생애 누적 수락 5회·입출력 합계 20,000토큰이다. 새 대화·기업·날짜 변경은 초기화 조건이 아니다. 같은 clientMessageId 재조회는 추가 차감하지 않는다. 사용자 범위·DB 예산 잠금으로 동시 접수를 직렬화하고 잔여 토큰을 선예약한다. 검증된 정수 usage로 미사용 예약을 반환한다. 송신 전 취소는 토큰을 반환하고 수락 횟수는 유지한다. 송신 후 취소·파기와 비용 정산은 분리한다. 뒤늦게 검증된 사용량이 오면 정산하되 답변을 재저장하지 않는다. 사용량을 모르면 예약을 보존한다.

Java는 accessMode=PUBLIC_TRIAL/tokenBudget를 내부 Python에 전달한다. 양쪽에서 회사 근거·도구·참조와 예산을 검사한다. 송신 보안은 transmission_security를 사용하며 공급자 요청은 store:false다. 이 옵션만으로 외부 공급자의 무보관 정책을 보장하지 않는다. Java/Python을 함께 배포하며 옛 Python에 새 필드를 먼저 보내지 않는다.

최신 backend의 파기 tombstone·잠금 순서·send_state·유한 SSE 큐를 유지했다. 이미 큐에 접수된 데이터는 파기 후 늦게 도착할 수 있다. 소켓에 넘긴 데이터를 회수한다고 보장하지 않는다. 신규 migration은 V202611102100_01__add_chat_public_trial.sql이다. 게시/적용 전 원격 및 운영 Flyway 최종 번호를 다시 대조한다. app의 예산 테이블 SELECT/INSERT/UPDATE 권한과 기존 비활성 BE2/BE3 권한 보존을 확인한다.

## 체험 상태 API

`GET /api/v1/conversations/access?companyId=<uuid>&conversationId=<선택 uuid>`

인증 및 현재 기업 접근 권한을 확인한다. conversationId가 있으면 본인 대화·같은 기업·파기 여부를 다시 확인하고 그 대화에 고정된 범위를 사용한다. GET은 사용량 행을 생성하거나 횟수를 소비하지 않는다.

```json
{"success":true,"data":{"available":true,"blockedReason":"NONE","dataBasis":"PUBLIC_ONLY","remainingAttempts":5,"remainingTokens":20000,"attemptLimit":5,"tokenLimit":20000,"quotaScope":"USER_LIFETIME"}}
```

연결 회원 신규 대화는 COMPANY_SHARED, quotaScope=MEMBER_DAILY다. 체험 잔여 필드는 없으며 기존 회원 일일 예산이 적용된다. available은 현재 권한·체험 쿼터·BE의 AI 설정 존재 여부이며 실시간 공급자 성공 보장은 아니다.

| blockedReason / 오류 code | 의미 | FE 처리 |
|---|---|---|
| NONE | 새 질문 접수 가능 | 입력 허용 |
| CHAT_UNAVAILABLE | BE 내부 AI 주소·키 미설정 | 입력 차단·운영 연결 안내 |
| CHAT_TRIAL_EXHAUSTED | 수락 5회 또는 토큰 예산 부족 | 체험 종료, HTTP429/retryable=false |
| CHAT_TRIAL_BUSY | 체험 요청 처리 중 | 추가 질문 차단·이력 조회, HTTP429/retryable=true |
| CHAT_TRIAL_USAGE_UNCERTAIN | 송신 후 결과/사용량 미확인 | 자동 재전송 금지·운영 확인, HTTP429/retryable=false |

소속·역할 제한은 기존 403, 다른 소유자/다른 기업/파기된 대화는 404다. 일반 속도 제한 TOO_MANY_REQUESTS와 체험 한도 코드를 구분한다. remainingTokens는 실사용과 미확정 예약을 모두 제외한 보수적 잔여치다. 1,024 이하이면 다음 요청을 열지 않는다. 더 커도 질문·이력·근거 입력이 예산에 맞지 않으면 거절될 수 있다.

## FE 연결 순서

1. 회사/계정 변경 시 이전 채팅 메모리를 폐기하고 access를 조회한다. 본문은 localStorage에 저장하지 않는다.
2. POST 생성 후 고정 clientMessageId로 POST SSE를 연다. 토큰 만료 갱신에도 같은 키를 유지한다.
3. message.completed를 받아야 완료다. EOF만으로 완료로 처리하지 않는다. 중단·오류·이후 진입은 상세 이력으로 복구하고 자동 생성 재시도를 하지 않는다.
4. 종료·취소·오류 뒤 access와 이력을 조회한다. 이력 페이지와 이전 메시지 페이지를 제공한다. 참조는 허용 화면 코드 또는 서버 UUID 공고 링크만 사용한다.

인증된 내부 GET /internal/chat/ready는 설정 상태를 확인하며 모델을 호출하지 않는다. 실제 공급자 응답·화면 종단·추천 품질은 로컬 합성 성공과 별도로 기록한다. 합성 Java/Python 왕복 시험은 CHAT_TEST_AI_PYTHON을 명시한 로컬 Python 환경에서만 실행하며 GMS를 사용하지 않는다.
