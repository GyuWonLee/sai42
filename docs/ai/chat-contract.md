# 챗봇 소비자 계약 · 186

2026-11-04. 실제 연결할 FE가 없다는 사용자 정정에 따라 FE 실연동 검증은 이번 완료 기준에서 제외한다. 기존 화면 사본은 인계 코드에 포함하지 않는다.
기준: backend 8c37629, 프로필 항목 사전 2026-11-04.v5. 경로는 기존 6.14~6.16을 유지하며 부가 필드·문서 단계 조회는 이 구현의 추가 계약이다. 팀 전체 합의 완료를 뜻하지 않는다.

## 공개 API

공개 호출은 기존 Bearer 인증을 사용한다. companyId 입력이 있어도 현재 연결 기업·본인 대화를 BE가 다시 확인한다. FE가 Python을 직접 호출하지 않는다.

| 메서드/경로 (`/api/v1` 기준) | 계약 |
|---|---|
| POST /conversations | companyId, conversationType GENERAL/NOTICE, NOTICE의 noticeId. 새 대화201, 같은 소유자/기업/공고 활성 대화 재사용200 |
| GET /conversations | companyId, type?, cursor?, size 1~100. data.items/nextCursor/hasNext. 항목에 conversationId/type/noticeId/title/startedAt/lastMessageAt/lastMessagePreview. 미리보기도 현재 근거 사용권 재확인 |
| GET /conversations/{id} | cursor?=이전 메시지 sequence, size 1~100 기본50. messages(오래된 순), hasMoreMessages, nextMessageCursor, informationRequests |
| GET .../{id}/suggested-questions | data 문자열 배열. 고정 템플릿, 추가 LLM 호출 없음 |
| GET /conversations/suggested-prompts | 대화방 없이 화면 맥락 제안 0~3개. 아래 절 |
| POST .../{id}/messages/stream | content, clientMessageId(UUID). POST fetch/ReadableStream. 아래 SSE |
| POST .../{id}/messages/{clientMessageId}/cancel | 현재 RESERVED 호출을 CANCELLED로 확정. 중단이 이미 공급자에 도달한 호출의 요금 취소를 보장하지 않음 |
| POST .../{id}/info-requests/{requestId}/responses | responseType, 아래 유형별 값 |
| GET .../{id}/info-requests/{requestId}/documents/{documentId}/status | 이 요청에 실제 연결한 같은 기업의 현재 비삭제 문서만 조회 |

### GET /conversations/suggested-prompts (2026-11-16 추가)

대화방 없이 화면 맥락으로 먼저 보여 줄 제안 질문. 규칙 기반 후보(항목 이름·건수)를 만들고, `sai42.chat.prompt-llm.enabled=true`이면 LLM이 화면에 맞게 고르고 다시 쓴다(기본 OFF → 규칙 문장).

- 요청: `companyId`(필수), `page` = `home`·`notice`·`prepare`·`company`(필수), `noticeId`(`notice`에서 필수, `prepare`에서는 선택 필터). 그 외 값·누락은 422.
- 권한: 입력 서비스(회사 단위 필요 정보, 참여 준비 목록)가 회사 연결 회원을 확인한다. 미연결은 그 서비스의 403/404를 그대로 낸다.
- 응답: `data` 배열 0~3개. 항목 `key`(중복 노출 방지, 건수가 바뀌면 키도 바뀐다), `prompt`(말풍선 문장), `request`(누르면 대화로 보낼 질문), `basis`.
- `basis`와 입력
  - `REQUIRED_INFORMATION`: §14 `GET /companies/{id}/required-information` 항목. 채우면 남은 필수 부족 조건이 없어지는 공고 수(`resolvesNoticeCount`)가 있으면 그 수, 없으면 `noticeCount`. 0건 항목은 제외. 인증은 대상 이름(예: 직접생산확인서)을 쓴다.
  - `NOTICE_SOURCE_CHECK`: 공고 화면에서 그 공고가 미분류(원문 확인) 조건에 걸린 경우.
  - `PREPARATION`: 진행 중(IN_PROGRESS) 준비의 `requiredCount - completedRequiredCount` > 0.
- 화면별: `company` 필요 정보 상위 3 · `notice` 그 공고(`noticeId` 또는 `parentNoticeId` 일치)가 걸린 필요 정보 + 원문 확인 · `prepare` 남은 필수 서류 · `home` 필요 정보 상위 2 + 준비 1.
- 문장은 입력에 있는 건수·이름만 쓰고, 자격 충족을 단정하지 않는다("확인할 수 있다/확인하지 못했다"만). 공고 제목은 30자에서 자른다.
- 빈 배열이면 FE가 고정 안내 문구를 쓴다. 로그는 화면·제안 수만 남기고 문장·입력값은 남기지 않는다.
- LLM 문장(선택, `SuggestedPromptWriter`)
  - 입력: 후보별 `label`·규칙 문장·허용 숫자와 `page`만. 회사 ID·원문·회사 값·개인정보 없음. 모델 `sai42.chat.prompt-llm.model`(= `GMS_CHAT_MODEL`, 없으면 gpt-6-luna), 켜기 `SAI42_CHAT_PROMPT_LLM_ENABLED=true`, 주소·키는 `sai42.analysis.llm.*` 공용.
  - 지연: 화면을 막지 않는다. 캐시가 있으면 즉시 LLM 문장, 없으면 규칙 문장을 돌려주고 생성은 단일 백그라운드 작업으로 한다. 다음 같은 입력부터 LLM 문장이 나간다.
  - 캐시: 회사·화면·공고·후보 키/문장 해시(데이터가 바뀌면 새로 생성). 성공 24시간, 검증 탈락 1시간. 인스턴스 메모리(재시작 시 비움).
  - 예산: `ai_chat_budgets` 키 `suggested-prompt:company:<id>` 하루 `company-daily-calls`(기본 20)회. 대화 예산과 별도. 출력 상한 `max-output-tokens`(기본 800).
  - 검증(항목별): JSON·후보 ID·중복, 길이(prompt 120·request 150자, 한 줄), 허용 숫자 외 숫자, prompt의 label 누락, 자격 단정 표현 → 그 항목은 규칙 문장. 전부 탈락이면 규칙 문장 전체. LLM이 고른 순서·선택을 따르며 key·basis는 후보 것을 유지한다.
  - 로그: 결과 종류(CACHE·GENERATED·FALLBACK_INVALID·PROVIDER_FAILED·BUDGET_EXCEEDED)·건수·토큰 수만.
- 한계: 필요 정보 항목의 `notices`는 최대 20건이라, 걸린 공고가 20건을 넘는 항목은 공고 화면에서 빠질 수 있다. 공고 분석 전 여부·홈 맞춤 공고 수는 아직 입력에 없다.

상세 메시지: messageId, role(USER/ASSISTANT), content, status, clientMessageId, result. result에 evidence/references/toolOutcomes/model/usage가 있을 수 있다. 사용 불가능한 근거 답변은 본문 안내와 빈 result로 바뀐다. 다른 소유자·기업·회수된 소속은404로 존재 비노출.

## SSE

모델 응답 전체를 버퍼링해 검증·재인가·저장한 뒤 한 번의 delta로 전달하는 제한 모드다. 공급자 토큰 streaming 완료로 표시하지 않는다.

```text
event: message.started
data: {"messageId":"<uuid>","replayed":false}

event: evidence
data: {"evidenceId":"<id>","sourceType":"NOTICE_DOCUMENT","title":"공고서.pdf","quote":"허용 원문","documentId":"<uuid>","version":"<hash>","location":{"page":1}}

event: delta
data: {"text":"검증된 답변"}

event: references
data: {"items":[{"type":"SCREEN","route":"COMPANY_PROFILE","label":"COMPANY_PROFILE"}]}

event: info.requested
data: {"requestId":"<uuid>","field":"companySize","reason":"확인 필요","status":"OPEN","allowedResponses":["DIRECT_INPUT","DOCUMENT","NOT_AVAILABLE","LATER"],"scope":{"target":"COMPANY","field":"companySize"}}

event: message.completed
data: {"messageId":"<uuid>","finishReason":"STOP","grounded":false}
```

evidence/info.requested는 없을 수 있다. references의 SCREEN 허용값은 COMPANY_PROFILE, DOCUMENTS, NOTICE_LIST, RECOMMENDATIONS. NOTICE 참조는 서버 조회 결과의 UUID/id와 제목만 전달한다. 임의 URL 실행·링크는 금지한다.
재전송은 같은 clientMessageId를 유지한다. RESERVED/UNKNOWN/FAILED/CANCELLED는 자동 재호출하지 않으며 error/HISTORY_RECOVERY_REQUIRED 이벤트 후 이력으로 복구한다. EOF만으로 완료 판정하지 말고 message.completed를 확인한다. HTTP 오류도 별도로 처리한다.

## 정보 응답·문서 단계

- DIRECT_INPUT: confirmed=true, value. 필드는 요청에 고정되고 현재 구현은 companySize/빈 scope. 기존 ProfileItemService의 사전값·충돌 확인·프로필 최종화·outbox를 재사용한다.
- DOCUMENT: documentId. 기존 업로드 API `/companies/{companyId}/documents`의 반환 ID를 사용한다. 연결 성공은 PENDING이며 파싱/추출/검수/프로필 반영 성공이 아니다.
- NOT_AVAILABLE: notAvailableReason=CONFIRMED_NOT_HELD/EVIDENCE_UNAVAILABLE/UNKNOWN. 앞 두 유형은 confirmed=true와 statementScope={field,target:"COMPANY",periodStart?,periodEnd?}가 필요하다. 날짜/범위 보존, 임의 otherKey 합병 없음.
- LATER: 확정값 변경 없이 DEFERRED. UNKNOWN/LATER/DOCUMENT는 confirmed 생략 가능.

**applicationStatus=APPLIED만 보고 프로필 반영으로 표시하면 안 된다.** 직접 입력은 profileApplied=true, 미보유/증빙 없음은 statementRecorded=true/profileApplied=false다. 후자는 기존 정보응답 테이블에 범위 있는 진술을 저장하고 기존 outbox writer로 COMPANY_INFO_RESPONSE_RECORDED를 기록한다. 기존 양의 기업 프로필 값은 덮어쓰지 않는다. dispatchRequestId는 기록 ID이며 BE3 처리 완료가 아니다. changedResource.type=INFORMATION_REQUEST_RESPONSE 소비는 연결 모듈과 확인이 필요한 추가 계약이다.

문서 단계 조회: uploadStatus, processingStatus, parsingStatus, extractionStatus, confirmationStatus, profileApplicationStatus. 현재 저장소에는 파싱만의 별도 성공 상태가 없어 parsingStatus=NOT_SEPARATELY_RECORDED를 쓴다. 현재 content_version의 최신 extraction run과 실제 review/보완값 연결을 조회한다. 문서 버전이 바뀌면 이전 성공을 현재 성공으로 표시하지 않는다.

## 조회 도구와 모델 경계

모델에 SQL·임의 URL·기업 ID 선택권을 주지 않는다. 서버가 허용 읽기 조회를 최대2종 선택한다. 공고 검색과 기업 프로필/문서 상태는 기존 권한 서비스로 조회한다. BM25는 허용 후보 안의 기준선이며 전역 검색/색인 또는 추천 정확도 검증이 아니다.
추천/저장·준비는 소유 모듈이 ChatLookupProvider를 구현한다. 없으면 UNAVAILABLE, 실제 빈 목록은 EMPTY, 실패는 FAILED. 사용자가 해당 실제 서비스가 아직 없다고 확인했다. 이 adapter 계약과 실패 처리를 실제 추천 조회 완료로 세지 않는다.

내부 Python 경로는 POST /internal/chat/answer, 서버 비밀 Authorization만 사용한다. content/type/evidence/history/tools 허용목록, Luna 고정, 출력1000토큰 상한, 입력·후보·이력·본문 크기 상한을 강제한다. 내부 키·GMS 키를 FE에 전달하지 않는다. 운영 runtime은 기본 유료 비활성이며 승인된 probe 2회와 일반 운영 활성화를 구분한다.
