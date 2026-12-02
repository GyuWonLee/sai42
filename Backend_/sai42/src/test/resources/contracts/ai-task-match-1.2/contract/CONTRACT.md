# 9.6 과업 근거 출처 계약 — task-match-1.2

2026-11-10, 협의 문서 5·6번 반영. AI 로컬 구현/자체 검증본이며 운영 릴리스나 BE 합류 완료가 아니다. 기준은 backend 3d3e9aaf 기반 AB312 통합본이다. 기존 AB312·타 작업 사본은 보존한다.

## 경로와 버전

- 준비: POST `/internal/v1/task-matches/prepare`
- 후처리: POST `/internal/v1/task-matches`
- 두 요청 모두 `schemaVersion: task-match-1.2`
- 준비/후처리 응답 `promptVersion: task-match-prompt-1.2-secure1`
- 송신 정책 `transmission-ko-1.0`, `store:false`, AI 송신/자동 재시도 없음, `modelCalls:0`
- 인증·공통 오류 봉투·응답 근거/기업 프로젝트 검증은 기존 경로와 동일하다.

## 1.1 대비 바뀐 칸

| 위치 | 1.2 정의 |
|---|---|
| 요청 `schemaVersion` | `task-match-1.2` |
| 요청 `fixedInput.tasks[].evidenceSource` | 과업 단위 필수·null 금지. `ADOPTED_013` 또는 `EXTRACTION_CITATION`. 개별 근거 ID에 붙이는 값이 아니다. |
| 요청 `fixedInput.evidenceFallbackReason` | 키 필수. 모든 과업이 `ADOPTED_013`이면 JSON null, 모든 과업이 `EXTRACTION_CITATION`이면 `ADOPTION_HAS_NO_013`. |
| 요청 `fixedInput.tasks[].noticeEvidenceIds` | 각 과업 최소 1개·중복 금지. 기존 상한 200 유지. 전체/일부 빈 목록 모두 요청 거절. |
| 준비/후처리 응답 `schemaVersion`·`promptVersion` | 각각 위의 새 식별자. |
| 후처리 응답 `wireRequestSha256` | 새로 추가. 준비 응답의 동일 필드는 1.1에도 있었다. 아래 정의의 GMS 요청 바이트 SHA이며 GMS 응답의 SHA가 아니다. |

`matches[]`의 필드는 바꾸지 않는다. 모델이 출처·대체 사유를 생성하거나 응답에 되풀이하도록 요구하지 않는다. BE3는 고정 요청/원장/101을 출처의 기준으로 쓴다. 새로운 요청·프롬프트·출력 필드가 해시에 포함되므로 1.2의 새 지문을 생성한다. 기존 보관 결과를 덮어쓰지 않는다.

1.1 HTTP 지원은 보존하되 새 필드로 1.1 요청을 확장할 수 없다(null도 거절). 1.1에는 새 대체 경로를 열지 않는다. 1.0 HTTP 생성 차단도 유지한다. 옛 순수 함수는 보관 응답 재생용이다.

## 출처 및 대체 사유

한 요청의 모든 과업은 같은 출처여야 한다. `ADOPTED_013`과 `EXTRACTION_CITATION` 혼합은 HTTP 422로 거절한다. 일부 과업만 013이 없는 경우를 대체로 채우지 않는다.

`ADOPTED_013`: 같은 채택 R의 대표·MERGED 구성원 011에 연결된 013 DIRECT/EQUIVALENT→승인009 합집합. CONTEXT는 제외한다.

`EXTRACTION_CITATION`: BE2의 정상 포트 응답으로 **해당 채택에 013이 없음**을 확인한 경우에만 선택한다. 같은 공고·채택 버전의 보관된 1단계 추출 응답에서 각 대표·MERGED 구성원에 대응된 과업 후보의 승인009만 허용한다. 다른 과업 후보·자격·평가 인용을 섞거나 모든 추출 인용을 모든 과업에 공통 배정하면 안 된다. 과업별 허용 목록을 고정한 뒤에도 어느 하나가 비면 유료 송신 전 보류한다.

조회 실패·누락·버전 불일치·013 부재 확인 불가는 `ADOPTION_HAS_NO_013`로 바꿀 수 없다. BE2 포트의 실제 신호 형식은 아직 미확정이다. AI는 DB/원장을 조회하지 않으므로 신호 진위·채택 버전·과업 후보 매핑·009 승인/권한을 독립 확인하지 않는다. 코드만 맞는 요청을 AI가 받는 것으로 이 조건들이 증명되지 않는다. BE3가 고정·최종화 시 검증한다.

출처는 비교 등급·가중치·분모를 변경하지 않는다. 추출 인용을 013 채택 관계의 확정으로 간주하지 않는다. 과업 문맥 모호는 `NOTICE_TEXT_AMBIGUOUS`, 기업정보 부족은 기존 비교불가 정책을 사용한다. `NO_EVIDENCE`는 기업 비교 완료 전제이며 공고 근거 부재를 대신하는 값이 아니다. 증명된 빈 과업은 기존처럼 BE에서 9.6 호출 없이 처리한다.

## SHA 정의와 실제 송신

`wireRequestSha256 = lowercase_hex(SHA-256(B))`

여기서 B는 **개인정보 보호 처리 및 store:false 적용 후의 `modelRequest` 전체를 GMS에 송신할 HTTP 본문 UTF-8 바이트**다. AI 준비/후처리 HTTP 봉투, Authorization 헤더, requestId, HTTP 전송 프레이밍·압축 바이트는 해시 대상이 아니다.

기준 직렬화는 기존 `transmission_security.wire_bytes`와 동일하다.

```python
json.dumps(modelRequest, ensure_ascii=False, sort_keys=True,
           separators=(",", ":"), allow_nan=False).encode("utf-8")
```

재귀 객체 키 정렬·배열 순서 보존, BOM·종단 개행·들여쓰기 없음. 비ASCII를 그대로 UTF-8로 인코딩하고 `/`를 추가 이스케이프하거나 문자열/Unicode를 정규화하지 않는다. `messages[].content` 안의 JSON 문자열도 불변 데이터다. 바깥 JSON만 다르게 직렬화해도 바이트 SHA가 달라질 수 있다.

AI의 값은 **준비한 송신 바이트의 예상 해시**다. BE가 실제 송신 본문을 같은 바이트로 만들고 SHA를 대조·기록해야 실제 송신 지문이 된다. 후처리 응답 값은 동일 고정 요청에서 재구성한 값이며 실제 네트워크 송신 영수증이 아니다. 모델명·메시지·상한 등 payload를 바꾸면 재준비해야 한다.

`modelRequestSha256`은 기존 canonical JSON 알고리즘을 유지한다. 후처리 요청에는 준비 응답의 이 값을 그대로 넣는다. `wireRequestSha256`을 대신 넣지 않는다. 두 알고리즘은 이번 표본에서 값이 같을 수도 있으나 의미는 분리한다. `inputSha256`, `resultContentSha256`, 원문 quoteSha256의 정의는 바꾸지 않았다. BE3 별도 고정 봉투 SHA 알고리즘도 이번 변경 대상이 아니다.

## 오류

필수 출처 누락/null/미지원 값, 혼합 출처, 빈 과업 근거, 사유 키 누락/출처 불일치: HTTP 422 `VALIDATION_ERROR`. 세부 내부 검증 문구를 외부 오류 코드로 가정하지 않는다.

응답이 다른 과업 또는 허용집합 밖의 009를 인용하면 HTTP 422 `EVIDENCE_NOT_ALLOWED`, 전체 응답 거절이다. 허용집합이 비면 검사를 생략하는 경로는 1.2에 없다. 준비 이후 출처/근거 등을 바꿔 기존 canonical SHA를 재사용하면 `MODEL_REQUEST_MISMATCH`다.

## 교환 표본과 BE3 확인

모든 표본은 합성이다. 모델명 synthetic-model은 실제 호출용 모델이 아니다.

- `fixtures/adopted/`: 비대체 2과업. prepare.request/response.json 및 finish.request/response.json.
- `fixtures/extraction/`: 대체 2과업. 같은 네 파일.
- 각 `model-request.bin`: GMS 본문으로 예정한 바이트 그대로(개행 없음). 준비·후처리 응답 wire SHA와 대조한다.
- `fixtures/rejected/`: 혼합 출처·빈 과업 근거·출처 누락·다른 과업의 근거 인용 및 예상 오류.
- `request.schema.json`·`finish-request.schema.json`: 새 요청 JSON Schema. runtime의 과업 ID/참조 중복 등 의미 검증도 함께 적용한다.

BE3는 가짜 9.6 서버에서 출처별 두 쌍의 wire SHA·응답 근거 검증을 대조하고 PG16에서 원장 등록값/101 fixed_input_json을 확인한다. BE2 정상 부재 신호, 실패/누락/버전불일치 보류, 대표·MERGED 매핑, 실제 승인009 대조는 BE fixture가 별도로 필요하다. BE3 원장·101에는 출처·사유·과업별 허용009·원천 추출 응답 요청ID/체크섬을 고정한다. 원천 요청ID/체크섬 등 추적 전용 값은 AI/GMS에 추가 송신하지 않는다.

UNKNOWN 자동 재송신 금지·취소/파기 후 늦은 저장 차단은 BE 실행기에서 두 경로 모두 검증한다. 이번 Python 패키지가 그 Java/DB 보장을 구현했다는 뜻은 아니다. 양쪽 계약/로컬 검증 완료 전에는 BE3 대체 경로를 보류한다.
