# AI 대화 연결 (2026-11-10)

기준: frontend `0ffc678e`, backend `3d3e9aaf`의 `docs/ai/chat-api-sse-contract.md`, `docs/ai/chat-sse.md` 및 ConversationController/Service.

## 적용 범위

기존 하단 입력창, 크기를 조절하는 우측 패널, 전체화면 UI를 그대로 사용한다. 실제 서버 계정은 대화 생성·목록·이력·질문·취소 API를 사용하며 로컬 답변이나 회사정보 변경 함수를 호출하지 않는다. 명시적인 데모 계정의 기존 동작은 유지한다.

- `POST /conversations`: 일반 화면은 GENERAL, 실제 공고 상세는 NOTICE + 화면의 noticeId. 200 재사용과 201 생성을 모두 처리하고 기존 이력을 먼저 복원한다.
- `GET /conversations`: 서버 순서와 nextCursor를 유지한다. 목록 더보기를 지원한다.
- `GET /conversations/{id}`: messages, hasMoreMessages, nextMessageCursor를 사용한다. 이전 메시지 더보기와 새로고침 복원을 지원한다.
- `POST /conversations/{id}/messages/stream`: fetch POST SSE. 하나의 질문에 UUID clientMessageId 하나를 유지한다.
- `POST /conversations/{id}/messages/{clientMessageId}/cancel`: 명시적인 중지 동작에서 호출한 뒤 스트림을 닫고 이력을 확인한다.

기존 API_BASE, Bearer, HttpOnly refresh 쿠키, 공통 single-flight 토큰 갱신을 공유한다. 스트림을 열기 전 명확한 401 TOKEN_EXPIRED에만 인증 갱신 후 같은 요청을 한 번 보낸다. 네트워크 오류, SSE 오류, 완료되지 않은 연결 종료에서는 질문을 자동 재전송하지 않는다.

## 응답과 복구

- UTF-8 바이트, CRLF, 여러 줄 data가 청크 중간에서 나뉘어도 이벤트 단위로 처리한다.
- started/progress는 대기 상태, delta.text는 답변, completed는 완료를 나타낸다. 주석 heartbeat는 표시하지 않는다.
- heartbeat를 포함해 45초간 데이터가 없으면 전송 연결만 정리하고 이력을 확인한다. 서버 취소 요청과는 다르다.
- 중단된 연결은 GET 이력으로 복구한다. RESERVED가 남아 있으면 3초 간격, 최대 30회 조회한 뒤 수동 상태 확인을 제공한다. 질문 POST 재시도는 하지 않는다.
- 접수·완료 신호를 받지 못한 질문이 최신 이력에도 없으면 오류 종류와 관계없이 임시 질문·답변 대기 줄을 제거하고 입력을 복원한다. 이력 조회도 실패하면 접수 여부를 단정하지 않고 다음 조회까지 복구 정보를 유지한다. 그사이 사용자가 작성한 새 입력은 덮어쓰지 않는다.
- 현재 서버는 ASSISTANT 행의 clientMessageId가 null이므로, 시간순 USER/ASSISTANT 쌍과 서버 messageId로 임시 메시지를 대체한다. 이력 본문·근거가 권한 때문에 변경됐으면 최신 조회 값이 우선한다.
- 닫기·전체화면 전환·다른 대화 선택은 생성 취소가 아니다. 사용자/기업 변경 시 클라이언트 요청을 정리하고 이전 응답을 새 화면에 섞지 않는다.
- sessionStorage에는 사용자·기업별 conversationId 포인터만 저장한다. 답변·근거·토큰은 저장하지 않는다. 재진입 시 이력을 서버에서 다시 받는다.

## 근거와 정보 요청

- evidence: 문서명, 쪽/위치, 발췌문을 기존 근거 UI로 표시한다.
- references: 계약의 SCREEN 4종과 UUID NOTICE 링크만 내부 경로로 연결한다. 임의 URL은 실행하지 않는다.
- 추천 질문은 `GET /conversations/{id}/suggested-questions`로 조회한다. 사용자가 질문을 선택하면 기존 SSE 경로로 전송한다.
- `info.requested`에는 서버가 허용한 응답 방식을 표시한다. 연결 회원의 선택을 `POST /conversations/{id}/info-requests/{requestId}/responses`로 저장하고, 회사 정보 반영 여부는 응답의 `profileApplied`로 확인한다.
- 자료를 연결하면 `GET /conversations/{id}/info-requests/{requestId}/documents/{documentId}/status`로 처리 단계를 확인한다. 처리 중에는 5초 간격으로 최대 12회 조회하며 수동 새로고침도 가능하다. 대화 이력에 연결 자료 ID가 없어 화면을 새로고침한 뒤에는 자료함에서 확인한다.

대화 API의 연결 회원 권한에 맞춰 승인 대기·연결되지 않은 회원은 입력을 제한한다. 서버 오류를 예시 응답으로 대체하지 않는다.

## 검증 및 남은 확인

자동 시험은 `npm test`, 프로덕션 빌드는 `npm run build`로 실행한다. 추가 시험에는 인증 갱신, SSE 청크 분할·완료 판정, 중지, 오류 복구, 중복 방지, 페이지 더보기, 권한 회수, 요청 정리, 허용 링크 검증이 포함된다.

로컬 계약 모의 서버와 실제 브라우저에서 일반/공고 대화, 공고 대화 200 재사용, 패널↔전체화면, 새로고침, EOF 복구, 취소, 모바일 화면을 확인했다.

**실제 AI 서버 검증은 미실시**: 2026-11-10 현재 테스트 서버가 아직 준비되지 않았다. 연결 가능한 API 주소, 연결 회원 계정, 기업·공고 ID, AI 응답 가능 상태가 제공되면 같은 흐름을 실제 서버에서 확인해야 한다. 개발 환경은 기존 `SAI42_API_PROXY_TARGET`, 별도 기본 URL은 기존 `VITE_API_BASE_URL`을 사용한다. 서버 내부 AI 설정은 변경하지 않았다.

## 2026-11-12 BE2·AI 통합 확인

기준: frontend `f17fb7ab`, backend `215848d0`의 공개 Controller/DTO. Python 내부 API는 프론트에서 호출하지 않는다.

- 추천 질문: `GET /conversations/{id}/suggested-questions`. 처음에는 사용자가 추천 질문 보기를 누르면 대화를 생성/재사용하고 이력을 복원한다. 질문 선택 때만 SSE POST를 보낸다. 서버 실패를 임의 추천 질문으로 대체하지 않는다.
- 추가 정보: `POST /conversations/{id}/info-requests/{requestId}/responses`. 서버 `allowedResponses`와 `status`에 따라 직접 입력·자료 연결·미보유/증빙 없음/잘 모름·나중에 확인을 제공한다. 현재 직접 입력 대상은 서버가 발급하는 `companySize`다. 정의되지 않은 필드의 입력 형식은 추정하지 않고 회사 정보로 안내한다.
- 직접 입력과 미보유·증빙 없음은 사용자 확인 후 전송한다. 미보유 진술은 요청 항목·기업·선택 기간으로 범위를 제한한다. `applicationStatus=APPLIED`만으로 프로필 반영을 표시하지 않고 `profileApplied`와 `statementRecorded`를 구분한다.
- 자료 목록은 커서로 다음 페이지를 조회한다. 연결한 자료는 상태 API로 업로드·파싱 상태 제공 여부·추출·확인·반영을 따로 표시한다. 처리 중에는 최대 1분간 조회하며, 이후 사용자가 새로고침할 수 있다.
- 서버 대화 이력에는 응답에 연결한 documentId가 포함되지 않는다. 자료 상태 연결은 현재 메모리 세션에서 유지하며, 새로고침한 뒤에는 자료함에서 확인하거나 요청에 자료를 다시 선택할 수 있다. 응답·문서 내용을 브라우저 저장소에 추가로 저장하지 않는다.
- 공개 데이터 체험 계정에는 추가 정보 저장을 허용하지 않는다. 회사/계정 변경 시 요청을 취소하고 이전 결과를 반영하지 않는다. 네트워크 오류·409 충돌에는 자동으로 응답 POST를 재전송하지 않는다.

화면 검증과 운영 확인 범위는 `BE2_AI_INTEGRATION_2026-11-12.md`를 따른다.
