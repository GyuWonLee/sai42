# 9.6 보관 응답 재검증 계약·운영 준비

2026-11-11. BE3 수정 설계 초안(채점 재사용 선행, §2-5)을 기준으로 한 AI·인프라 제안이다.
이 문서의 재시도·경보 값은 운영 적용 전 기준이며 이 MR이 BE3 보류 처리나 경보를 활성화하지 않는다.

## AI 호출·멱등 범위

- 준비: `POST /internal/v1/task-matches/prepare`.
- 보관 응답 검증: `POST /internal/v1/task-matches`. 설계에서 부르는 `/validate`는 이 검증 동작을 뜻한다. `/validate`라는 별도 경로는 없다.
- 스펙: `GET /internal/v1/task-matches/spec`. 공용 Bearer 인증과 본문 상한을 동일하게 적용한다.
- 동일한 전체 JSON 요청과 보관 `modelResponse`, 동일 코드·프롬프트·전송정책 버전이면 동일 응답 본문/결과 지문을 반환한다. 검증 캐시나 이전 AI 프로세스 상태가 필요하지 않다. AI는 GMS를 호출하거나 재시도하지 않는다(`modelCalls=0`).
- 본문 `requestId`만 바꾸면 그 필드의 echo는 달라지지만 `resultId`·`resultContentSha256`은 유지된다. HTTP 상관 헤더도 결과 동일성의 근거로 삼지 않는다. 정확한 전체 응답 비교에는 본문 requestId도 고정한다.
- BE가 원 송신 바이트와 `request_sha256`, 고정 입력/실행 구성 체크섬을 원장에 결합해야 한다. AI의 `modelRequestSha256` 검증만으로 원장 보관 응답과의 결합을 대신할 수 없다.
- 변경된 과업·근거·프로필·모델이나 배포 후 달라진 프롬프트/전송정책에서 옛 지문을 그대로 사용하면 거절한다. 새 prepare 지문으로 덮어써 옛 응답을 강제 수용하지 않는다. 원 버전으로 복구할지 사람 확인으로 닫을지 운영자가 판단한다.
- BE 가중치·원장 manifest는 AI 요청에 모두 포함되지 않는다. AI가 보지 못하는 항목의 불변성은 BE3가 확인한다.

## GMS 요청/응답 모델명 확인 — 검토 후속

현재 검증은 요청 `model`과 보관 응답 `model`의 정확 일치를 요구한다. 다르면
`422 / MODEL_IDENTITY_MISMATCH / retryable=false`이며 같은 응답 재검증으로 해소되지 않는다.
요청 해시를 다시 만들거나 응답 모델명을 덮어써 이 검사를 우회하지 않는다.

2026-11-10 18:13 KST의 기존 GMS 분류·채점 합성 실측(작업322) 두 건을 직접 대조했다.
두 요청 모두 `gpt-6.1-sol`, 두 원응답의 `model`도 `gpt-6.1-sol`이었다.
각각 HTTP200·RESPONDED·finish_reason=stop이며 영수증의 요청/응답 SHA256이 보관 파일과 일치한다.
새 유료 호출은 하지 않았다. 식별 메타데이터와 지문만 확인했으며 원응답 본문은 이 문서/시험에 복사하지 않는다.

| 기존 실측 | 요청 모델명 | 응답 모델명 | 원응답 파일 SHA256 |
|---|---|---|---|
| 322 without-temperature-classification | gpt-6.1-sol | gpt-6.1-sol | `8c853c820b81f3849f143a64744215f87febac8f10e954bc095bf6eb100629e2` |
| 322 without-temperature-scoring | gpt-6.1-sol | gpt-6.1-sol | `b53c354c11efc505511fcdeb20e08852a9cd2d54965f80d90e3c07dffccceba6` |

확인된 별칭 차이가 없으므로 임의 스냅숏명 허용이나 접두어 일치 규칙을 추가하지 않는다.
회귀시험은 위 공개 모델명과 합성 과업 응답으로 정상 재검증·같은 결과를 확인하고,
미확인 스냅숏명/다른 모델명/모델명 누락은 반복 재검증해도 거절됨을 확인한다.
현재 시점의 운영 환경변수·GMS 라우팅은 이번에 조회하지 않았다. 위 표는 과거 실측이며
9.6 운영 호출의 실측이나 현재 운영 구성 확인을 대신하지 않는다.

운영 활성화 전에는 선택한 요청 모델명과 기존 측정의 endpoint/라우팅·모델 구성이 같은지 확인한다.
다른 모델/별칭이나 변경된 공급자 구성이면 해당 구성의 신뢰할 수 있는 기존 실측이 필요하다.
차이가 실제 확인되면 요청명→허용 응답명의 정확한 대응과 적용 버전을 계약으로 고정하고,
원래 보관 요청/송신 지문을 보존한 재검증 시험 및 BE3 원장 model_version 소비 확인 후 적용한다.
자료가 없으면 모델 동일성 확인을 미완료로 두고, 새 실측이 필요할 경우 유료 호출 승인을 별도로 받는다.

## 검증 호출 실패 분류

아래는 **GMS 완전 수신·보관 후 AI 검증 호출**에만 적용하는 BE3 구현 권고다. GMS 송신 실패·부분 수신·UNKNOWN의 유료 재송신 정책과 별개다.

| 상황 | 권고 처리 |
|---|---|
| 연결 오류·시간 초과 | 보관 응답 유지, 후처리 보류 후 제한 재시도 |
| HTTP 429·502·503·504 | 동일. 429의 유효한 Retry-After가 있으면 그 시각보다 먼저 재시도하지 않음 |
| HTTP 500 | 동일. 공용 앱의 `AI_INTERNAL_ERROR`는 `retryable=true`로 반환됨. 반복 500은 횟수 제한과 경보로 종료 |
| 401·403 | 인증/접근 설정 오류 경보. 자동 재시도 대상에서 제외 |
| 그 밖의 4xx, 요청/송신 지문 불일치, 성공 응답 형식 오류 | 거절·실패. 예: 409 `MODEL_RESPONSE_REQUIRED`, 422 `MODEL_REQUEST_MISMATCH` |
| 그 밖의 HTTP 상태·정의되지 않은 5xx | 자동 일시 장애로 확대하지 않고 오류 보존·담당 확인 |

502/504와 일부 429/503은 프록시가 생성할 수 있어 JSON 오류 봉투가 없더라도 HTTP 상태를 판별한다.
`retryable=true`만으로 모든 상태를 재시도하거나 AI에서 자동 재시도하지 않는다.

## 재시도·경보 기준 제안

- 최초 검증 이후 추가 재시도 최대 6회, 대기 간격 `1, 2, 4, 8, 16, 30분`. 합계 61분이며 30분은 개별 간격 상한이다. 실제 종료 시각에는 호출 시간·대기열 지연·lease·Retry-After가 더해진다.
- `next_retry_at`은 backoff, 유효한 Retry-After, 원장 재점유 가능 시각 중 가장 늦은 시각 이상으로 둔다. 30분 상한 때문에 Retry-After나 lease보다 일찍 재점유하지 않는다.
- 첫 보류 시각을 재시도마다 초기화하지 않는다. 30분 이상 보류면 경고, 횟수 소진은 실패 경보, 인증/권한 오류는 즉시 설정 경보로 분리한다. 성공 뒤 보류 경보를 해제한다.
- analysisId·attempt·검증 HTTP 상태·retryCount·최초 보류 시각·nextRetryAt만 구조적으로 관측한다. 원문·근거·보관 응답·토큰을 로그/경보에 넣지 않는다. 연결 오류에는 HTTP 상태가 없음을 명시한다.
- BE3 보류 저장/로그가 아직 구현되지 않았으므로 실제 경보 규칙·집계는 아직 연결되지 않았다. 이벤트/지표 계약 확정 후 운영 모니터에 등록하고 합성 보류/성공/소진으로 경보 발생·해제를 확인한다. 이 문서를 경보 설치 완료로 보고하지 않는다.

## RECOVERY 연결 준비

기존 워커 프로세스에서 분리된 RECOVERY 풀을 쓰는 구성을 제안한다. 별도 스케줄러는 우선 요구하지 않는다.
확인한 `Be3LedgerConnection`은 WORKER 최대2·RECOVERY 최대1·COST_APPROVAL 최대1, minimumIdle=0·autoCommit=true다.
복제본 N개이면 WORKER+RECOVERY 최대 `3N`개이며 앱 기본 풀·배포 중 구/신 복제본·관리 접속 여유를 별도로 더한다.
사용하지 않는 COST_APPROVAL 연결을 복구를 위해 켜지 않는다.

환경변수 이름만 아래와 같이 준비한다. 값은 기존 보호된 운영 비밀 파일에서 주입하고 MR/명령 출력/협업 기록에 남기지 않는다.

| 용도 | 환경변수 |
|---|---|
| WORKER | `BE3_LLM_WORKER_JDBC_URL`, `BE3_LLM_WORKER_USERNAME`, `BE3_LLM_WORKER_PASSWORD` |
| RECOVERY | `BE3_LLM_RECOVERY_JDBC_URL`, `BE3_LLM_RECOVERY_USERNAME`, `BE3_LLM_RECOVERY_PASSWORD` |

고정 LOGIN은 각각 `sai42_be3_llm_worker`, `sai42_be3_llm_recovery`다. 기존 application 설정 매핑도 함께 확인한다.
현재 application.yml의 max-pool-size는 WORKER 2·RECOVERY 1로 고정돼 있다. 위 BE3 접두어의 별도 MAX_POOL_SIZE 환경변수는 매핑되어 있지 않다.
현재 backend `e9ef0722`의 RECOVERY 빈 생성 조건은 `sai42.analysis-recovery.enabled=true`다.
새 제안 스위치 `sai42.analysis.task-match.postprocess-resume.enabled`와 독립적이므로 BE3는 새 스위치가 켜질 때 복구 연결/명령이 준비되도록 조건과 주입을 일치시켜야 한다.
이 의존성 해결을 위해 운영의 기존 복구 스위치를 임의로 켜면 다른 재시작 복구 경로도 작동할 수 있다.

V202611111200_03에는 RECOVERY의 `RESUME_VALIDATION`·`VALIDATE` 허용이 이미 있다. 신규 migration 필요 없음은 **실운영 적용 이력·고정 grants·제한 LOGIN 시험** 확인을 조건으로 한다.
WORKER 역할 전체 상속이나 테이블 직접 UPDATE로 우회하지 않는다. 이 MR은 DB에 접속하거나 권한/비밀을 변경하지 않는다.

## BE3 선행 구현·통합 확인

- 수정 초안 §2-5: 현재 채점 재사용 경로 없음. 기존 VALIDATED 시도에서 원장이 재송신을 막지만 재실행이 점유 단계에서 막힌다는 것은 BE3의 코드 추정이며 시험 확정 전이다.
- BE3가 같은 채점 요청·계획/근거·실행 구성의 보관 VALIDATED 결과를 재검증·REUSED 기록하도록 먼저 구현한다. 이 MR은 채점 재사용을 구현하지 않는다.
- 그 뒤 보류→재점유→resumeStored→저장·최종화, 반복 통신 장애, 동시 워커·lease 충돌, 검증 완료 뒤 업무 TX 실패/프로세스 재시작을 제한 LOGIN/PG16에서 확인한다.
- 성공·거절 모두 GMS 송신 0회, 시도 증가/재점유와 채점 REUSED 근거를 기록한다. 다른 고정 입력·버전은 거절한다. 원장 지문/권한 시험과 AI HTTP 멱등 시험을 구분한다.
- 기본 스위치 OFF를 유지한다. 실제 BE 컨테이너→배포 AI의 인증 spec/prepare/검증 왕복, 운영 역할·접속 여유·경보를 확인한 뒤 별도 운영 활성화를 진행한다.
