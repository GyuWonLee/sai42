# 9.6 전달 계약 — 작업286 실행 규격

2026-11-09 / `task-match-1.0` / 공유 후보·운영 미반영

이 패키지는 현재 작업286 구현을 그대로 설명한다. 작업287 구조화 v1 및 task-matches/v1 참고 규격과 자동 호환되지 않는다. 현재 pull한 backend 기준은99e2cb49이며 이번에 제품 소스·운영을 수정하지 않았다.

## 파일 안내

| 파일/경로 | 용도 |
|---|---|
| schemas/prepare-request.schema.json | POST /internal/v1/task-matches/prepare 요청 |
| schemas/prepare-response.schema.json | 준비 응답 |
| schemas/validate-request.schema.json | POST /internal/v1/task-matches 검증 요청 |
| schemas/validate-response.schema.json | 정상 검증 응답 |
| schemas/error-response.schema.json | 공통 오류 봉투 |
| prepare/request.json, response.json | 준비 단계 합성 한 쌍 |
| wire-cases/01~07 | 현재286 실행 규격의 합성7쌍 |
| wire-cases/08~10 | 잘림·거절·EXTRACTION_FAILED 추가 표본 |
| reference-287/ | 기존287 규격과7쌍의 변경 없는 참고 사본. 실행 요청으로 혼용 금지 |
| infra/ | 설치 후보 원본·객체 목록·저장된 실제 권한 조회 기록·재검사 SQL |
| validation.json, manifest.json | 재생 검증 결과·파일 SHA256 |

스키마는 구조 검증용이며 과업 집합·근거 소속 등 업무 검증을 대체하지 않는다. 요청 스키마 두 개가 같은 것은 현재286이 동일 Request 모델을 사용하기 때문이다. prepare 호출에는 modelRequestSha256/modelResponse를 보내지 않고, 검증 호출에는 두 값을 모두 넣는다. 검증 단계의 modelResponse 누락은409다.

## prepare가 완성하는 본문과 원장 고정값

반환 modelRequest는 GMS Chat Completions에 보낼 JSON 본문 전체다. model, system/user messages, response_format={type:json_object}, max_tokens=8000, stream=false를 포함한다. BE3가 프롬프트·모델·파라미터를 변경하면 요청 지문이 달라지므로 동일 준비 결과로 검증하지 않는다. 8000은 구현의 후보 출력 한도이며 실제 GMS 지원 실측값이 아니다.

원장에 다음을 함께 고정한다.

- 준비 API 요청·응답 원문, schemaVersion=`task-match-1.0`, promptVersion=`task-match-prompt-1.0`.
- fixedInput 전체: companyId/dataBasis/profileRevisionId/companyProfileVersion/noticeVersionId, tasks/projects/companyComparisonCompleted. tasks[].id는 BE2가 고정한011 대표 UUID다.
- modelRequest 전체와 modelRequestSha256. 모델·파라미터는 modelRequest에 포함돼 지문에 반영된다.
- BE3 PLAN/CALL ID·attempt/fence·원천 봉투/채택 고정 식별자와의 대응. 이 값들은 현재 AI 모델에 새 필드로 넣지 않았으며 BE3 원장이 연결을 보장한다.
- 실제 송신 바이트의 SHA256, 원응답 바이트의 SHA256·길이·공급자 HTTP상태·종료/실패 메타데이터. **modelRequestSha256은 기존 제한형 canonical JSON 지문이며 실제 HTTP 바이트 SHA256과 같다고 가정하지 않는다.**

prepare의 requestId는 추적용이며 GMS 본문·프롬프트 버전에 넣지 않는다. 검증 요청에는 동일 고정 입력·model·준비 지문을 보낸다. 응답의 model이 요청 model과 정확히 같아야 하므로 공급자 alias가 다른 이름으로 돌아오면 현재 MODEL_IDENTITY_MISMATCH다. alias 허용 정책은 미확정이다.

입력으로 받은 원문은 모델의 지시가 아닌 데이터로 취급하도록 system 메시지에 명시했다. 실제 GMS 호출·판단 품질을 검증한 것은 아니다.

## 원응답 바이트 보관과 전달 경계

현재 검증 요청의 modelResponse는 **JSON 객체**다. FastAPI가 파싱하므로 원래 공백·키 순서·숫자 표기를 보존하거나 원응답 바이트 해시를 대조하지 않는다. *.gms.synthetic.json은 이번에 생성한 합성 JSON 바이트이며 실 GMS 캡처가 아니다.

BE3가 원응답 바이트를 그대로 보관하는 방침은 유지할 수 있다. 다만 ‘바이트 그대로 AI에 전달하고 AI도 동일성을 검증’하려면 다음 확장이 필요하다.

1. 별도 버전에서 modelResponseBase64와 modelResponseBytesSha256를 전달하고 modelResponse와 동시 전송을 금지한다.
2. AI가 엄격한 base64·크기·SHA256·UTF-8·중복 JSON 키 검증 뒤 파싱한다.
3. 검증 응답에 접수한 원응답 바이트 지문을 반환해 CALL 보관본과 대조한다.
4. 바이트 동일성과 공급자 응답의 CALL 출처 확인을 구분한다. 출처 연결은 BE3 원장 책임이다.

이는 **통합 계약 제안이며 현재286의 구현/공유 스키마에 없는 기능**이다. 현재 v1 검증에 base64 필드를 보내면422 VALIDATION_ERROR다. 원응답 바이트 해시가 이미 검증된다고 보고 연결하지 않는다.

## 오류와 재시도

오류 봉투: `{success:false,error:{code,message,stage,retryable,details},meta:{requestId,apiVersion}}`. HTTP의 meta.requestId는 X-Request-Id 추적값이며 요청본문 requestId와 별개다. 제공 오류 표본을 HTTP로 재현할 때 X-Request-Id를 해당 요청 requestId와 같게 보내면 된다. 원문/토큰을 오류에 넣지 않는다.

| HTTP | code | 의미·처리 |
|---|---|---|
|409|MODEL_RESPONSE_REQUIRED|보관 응답이 없음. 응답을 확보한 뒤 후처리하며 자동 GMS 재송신 근거가 아님|
|422|TASK_SET_MISMATCH|누락·중복·예상 밖 taskId. 전체 거절|
|422|EVIDENCE_NOT_ALLOWED|과업/선택 프로젝트 밖 근거·프로젝트. 전체 거절|
|422|DUPLICATE_RESULT_REFERENCE|같은 근거·프로젝트 참조 중복|
|422|MODEL_RESPONSE_INCOMPLETE|finish_reason가 stop이 아님(length 포함)|
|422|MODEL_REFUSAL|refusal 값 또는 content_filter 종료|
|422|EXTRACTION_FAILED|추출 실패를 정상 비교 불가로 저장하지 않음|
|422|MODEL_RESULT_INVALID|comparable·relevance·사유 조합/필수 근거 오류|
|422|MODEL_REQUEST_MISMATCH|보관한 준비 지문과 재구성 요청 불일치|
|422|MODEL_IDENTITY_MISMATCH|모델 이름 불일치|
|422|MODEL_RESPONSE_INVALID|choices/메시지/JSON 구조 오류·잘못된 값·중복 JSON키|
|422|HASH_VALUE_UNSUPPORTED|기존 canonicalizer의 지원 수치 범위를 벗어남|
|422|VALIDATION_ERROR|요청 구조/타입 오류(공통 핸들러)|
|401|AUTHENTICATION_REQUIRED|내부 Bearer 인증 실패|
|413|PAYLOAD_TOO_LARGE|통합 HTTP 요청 상한 초과|

현재9.6 업무 오류의 retryable은 **모두 false**다. 같은 입력/보관 응답을 다시 검증해도 해결되지 않으므로 103을 쓰지 않고 분석 실패로 두는 BE3 방침과 맞는다. 입력·프롬프트·응답을 교정해 새 시도를 만들 때는 원장/예산 승인이 별도 필요하다.

일시적 AI HTTP 연결 장애는 **같은 보관 응답의 검증 HTTP만** 재시도할 수 있다. 송신 여부/응답이 불명인 GMS CALL은 UNKNOWN으로 조사하고 자동 재송신하지 않는다. 401은 인증 교정 후 같은 보관 응답을 재검증할 수 있다. 413은 입력/상한 계약을 바꾸기 전 동일 요청을 반복하지 않는다. 운영 timeout 수치·백오프는 아직 확정하지 않았다. retryable=false가 GMS 재호출 허용을 뜻하지 않는다.

## 103·101 매핑

- matches[].taskId = 요청한011 대표 UUID. 기대 집합과 정확히 같아야 한다.
- matches[].relevance = DIRECT/PARTIAL/INDIRECT/NO_EVIDENCE, comparable=false일 때null.
- matches[].nonComparableReason = NOTICE_TEXT_AMBIGUOUS/COMPANY_INFORMATION_INSUFFICIENT(정상 비교 불가). EXTRACTION_FAILED는 성공 응답으로 내보내지 않는다.
- matches[].reason = 1~1000자, 내부 전용. 공개용으로 검증/가림 처리된 문장이 아니다.
- matches[].companyEvidenceIds = BE1 056 근거 UUID, noticeEvidenceIds = 고정 과업의 공고근거 UUID, projectIds = 선택한 기업 프로젝트 UUID.
- modelVersion/promptVersion은 정상 응답 최상위. resultId는 현재 `task-<64자리 hex>`의9.6 결과 봉투 ID이며011/056/BE2 R resultId로 사용하지 않는다.
- 101 전체/비교 가능 수·적합도·가중치 정책은BE3가 계산/보관한다. weightsUsed=false, aggregateOwner=BE3. 증명된 빈 과업은 호출하지 않는다.

## 통합 계약 초안·남은 결정

합의된 경계는 AI 준비→BE 원장 송신/보관→AI 검증의3단계이며, 새 wire 조립은 기존 BE3 소비 인터페이스 내부 구현체에 둔다.

| 식별/근거 | 통합 초안 |
|---|---|
|BE2 구조화 resultId|현재287은 FINAL UUIDv5, PREPARING은null. R 결과 봉투 식별자로 유지|
|9.6 resultId|현재286은task-hex. UUID 통일 여부 미확정. 각 엔드포인트 필드 타입을 먼저 구분하며 무조건 UUID로 파싱하지 않음|
|011 대표 taskId|BE2 고정채택의 대표 UUID를 요청/응답에서 그대로 사용. AI itemId/결과봉투ID에서 재생성하지 않음|
|056 companyEvidenceIds|BE1 고정 프로필에 속한 근거 UUID. 원문 spanKey와 혼용하지 않음|
|noticeEvidenceIds|BE2 채택 근거 UUID로 범위 제한. 구조화의 문자열 evidenceKey와 연결하는 매핑은 BE2 저장 경로가 제공|
|근거 범위|구조화의문서/parseResultId/블록·quote해시와BE3의고정인용ID/문자범위대응을 명시. 기존WHOLE_BLOCK에없는offset을만들지않음|
|검증 입력 원응답|base64+바이트해시 확장 버전과 오류/크기 상한을 합의한 뒤 구현|

동일화란 결과 ID와 근거 ID를 모두 같은 문자열로 바꾼다는 뜻이 아니다. 같은 과업·고정근거를 일관되게 가리키도록 각 식별자의 종류·범위·매핑을 확정한다. 이 초안은 BE2/BE3 합의·통합 릴리스 완료가 아니다.

## BE3 갱신 기록(11-09 AI 후속 패키지)

- 실 GMS(`gpt-6.1-sol`)가 `max_tokens`를 HTTP 400으로 거절해 준비 본문이 `max_completion_tokens=8000`으로 바뀌고 promptVersion이 `task-match-prompt-1.0.1`이 됐다(schemaVersion `task-match-1.0` 유지). prepare·wire-cases 표본을 새 지문으로 교체했다.
- 응답 model이 요청 model과 정확히 같았다(실측 1건). 별칭 허용은 넓히지 않는다.
- `http-defaults.json`: AI 준비·보관 응답 검증 HTTP 초기 기본값(미배포, 실측 아님). GMS 유료 호출 재시도에는 쓰지 않는다.
- `task-match-1.1`(원응답 base64, 디코딩 1MiB 상한)은 예약 제안이며 지원 전이다.
