# BE 입력 조립·보관 계약과 006/022 대응 — 제안 (작업105, 작업114 보완)

2026-11-02 Claude. **미합의 제안**이다. BE 저장·권한·Java JCS·실제 GMS 호출은 구현·검증하지 않았다. 로컬 harness가 BE 역할을 대신해 같은 순서를 실행했다(`runs/20261102-115444-e2e-http`).

## 1. 문서 파싱 (BE → AI, 비동기)

1. BE가 원본 저장 후 `POST /internal/v1/document-processes`(100 계약 그대로: serviceJobId·attemptNo·documentDomain·documentId·contentVersion·noticeVersionId·accessScope·짧은 만료 URL·sha256).
2. `GET …/{aiJobId}` polling → `SUCCEEDED`면 `GET …/result`를 **바이트 그대로** 저장(봉투 `resultContentSha256` 포함). 같은 결과 재조회·서버 재시작 후에도 같다(시연 확인).
3. 새 시도 = 새 serviceJobId + 더 큰 attemptNo. 결과는 항상 새 `parseResultId`. 파서가 바뀌면(105의 HWPX 교체 등) `parseIdentitySha256`·blocksSha256이 달라지므로 **기존 저장 결과를 갱신하지 말고 새 결과로 보관**한다.
4. 표 셀·목록 표식·문자 문제는 `parsedDocument.extensions.integration.blocks[blockId]`, 원문 위치는 블록 `location`/`locationKind`(형식별 스키마: `schemas/IntegratedParsedDocument.json`). BE 블록 저장소에 `tableId,row,column,rowSpan,columnSpan`과 page 없는 위치(HWPX 구역·문단, DOCX 문단·표 순번)를 담을 칸이 필요하다(ERD에 없음).

## 2. 공고 후처리 입력 조립 (BE 보관 → AI, 동기)

| 순서 | BE가 하는 일 | 보관해야 할 것 |
|---|---|---|
| a | 공고 버전의 NOTICE 파싱 결과를 **정해진 문서 순서**로 모은다(사용 불가 상태 문서도 manifest에 포함) | 문서 순서 |
| b | `POST /internal/v1/structuring/source-projection` {title, noticeVersionId, parseResults} 또는 같은 규칙을 BE에서 재현(README `source-projection-1`) | `sourceManifest`(inputManifestSha256 포함), 투영 `blocks`, `documents[].rawBlocksSha256·textChangedBlockIds`, `projectionSha256` |
| c | `POST …/structuring/postprocess` (sourceScope FULL, stages NOT_EXECUTED) | 응답 `nextModelRequest`: 1단계 요청 본문·`requestSha256`·`promptUnits` |
| d | **그 본문 그대로** GMS 1회 호출(예산 확인 후, 자동 유료 재시도 없음) | 원응답(Responses 객체 전체), 요청 본문 SHA |
| e | postprocess 재호출(stage1 RESPONDED + requestSha256 + 원응답) | `nextModelRequest`(2단계 본문·SHA) |
| f | 2단계 GMS 호출 → postprocess(stage1·stage2 RESPONDED) | 최종 후처리 응답(`inputSha256`·`resultContentSha256` 포함) |

규칙:
- 1단계 숫자 `[n]`의 의미는 **공고 promptUnits**(`seg-v2:<manifest sha 앞12>:n`)에 고정된다. 파싱 결과 문서별 `units[].unitId`(`seg-v2:<문서 blocksSha 앞12>:n`)를 promptUnits로 쓰거나 개수가 같다고 복사하지 않는다(시연: 키 교집합 0).
- 문서·순서·파서·투영 규칙 중 하나라도 바뀌면 manifest·요청 SHA가 바뀐다. 과거 원응답을 새 입력에 붙이면 422 `MODEL_REQUEST_MISMATCH`(시연: 공개 J 저장 응답을 새 파싱에 붙여 거절 확인). 과거 응답은 과거 입력과 함께 보관·재생만 한다.
- REFERENCED_ONLY를 쓰려면 c의 `promptUnits`를 그대로 보관해 보낸다(없으면 422 `PROMPT_UNITS_REQUIRED`).
- 근거 표시: 후처리 `evidence`의 blockId·documentId·parseResultId로 저장된 파싱 결과의 블록을 찾는다(`projection.relink_evidence`와 같은 방식). 투영에서 제어문자가 공백이 된 블록은 quote ≠ raw text다(`textChangedBlockIds`).

## 3. 리랭킹 입력

- 후보: COMPANY 파싱 결과의 문서 units(`company_candidates`: candidateId=unitId, text=투영 규칙 텍스트, source.spanKeys=저장 블록 spanKey, scope.companyId). 권한 필터는 BE가 호출 전에 한다. 다른 기업 후보가 섞이면 422 `CANDIDATE_SCOPE_MISMATCH`.
- scorer는 요청이 명시(`BM25_ONLY`|`CROSS_ENCODER`). 모델 불가 시 503 `AI_MODEL_NOT_READY`, BM25 자동 대체 없음. 점수는 같은 질의 안 순서용 원점수이며 자격 판정·확률·질의 간 평균 대상이 아니다.
- 순위 결과 → `relink_candidates`로 단위·블록 위치 복원.

## 4. 006 / 022 대응 (문서 상태 → BE 추출 상태)

| documentStatus · coverage | 006 문서 `extraction_status` | 022 사전규격 `extraction_status` |
|---|---|---|
| PARSED · COMPLETE | SUCCEEDED | SUCCEEDED |
| PARTIAL (missingUnits 있음: 스캔·도형 쪽, 큰 그림 쪽, U+FFFD 쪽, 쪽 상한·시간 예산) | PARTIAL, 누락 단위·사유는 coverage 그대로 표시 | **채택하지 않음 → FAILED**(022에는 PARTIAL 없음) |
| NO_TEXT · NOT_PROCESSED (스캔만) | FAILED (OCR 필요 사유 표시) | FAILED |
| NO_TEXT · COMPLETE (빈 문서) | FAILED (정상 0건으로 처리하지 않음) | FAILED (전 범위 처리했으나 유효 텍스트 없음) |
| UNSUPPORTED_FORMAT (PNG/JPEG OCR 꺼짐·OCR 사용 불가, HWP, 형식 불일치, DOCX 파서 미준비) | UNSUPPORTED_FORMAT | UNSUPPORTED_FORMAT |
| PARSE_FAILED (손상·암호화, `PARSER_TIMEOUT`) | FAILED | FAILED |
| 작업 FAILED / CANCELLED (결과 없음) | 기존 채택 값 유지, 015 최신 시도에만 기록 | 같음 |

공고 후처리: 사용 문서 중 PARTIAL이 하나라도 있으면 `overallStatus`는 최대 `PARTIAL / SOME_DOCUMENTS_PARTIALLY_PARSED`(시연 공고 B 확인). 022 채택 판단에는 이 결과를 완료로 쓰지 않는다. **이것은 계약 예시이며 BE DB 채택 로직을 구현한 것이 아니다.** AI는 채택 상태를 쓰지 않는다. `coverage.state=COMPLETE`는 요청 형식 범위를 처리했다는 뜻이지 의미 누락이 없다는 증거가 아니다. `overallStatus=COMPLETE`여도 자격 트리·요약이 구조 검증에 실패했을 수 있다(6절).

## 5. BE 결정이 필요한 항목

1. 표 셀·쪽 없는 위치·목록 표식 저장 칸(블록 저장소 ERD).
2. `source-projection`을 AI 경로로 쓸지, BE가 같은 규칙을 재현할지(재현 시 `projectionSha256`·manifest sha로 교차 확인 권장).
3. promptUnits·요청 본문·원응답·SHA 보관 위치와 보관 기간.
4. 022 미채택 결과를 실패 시도 근거로 남기는 저장 계약(098 조율안 3절).
5. 기존 PARSED 결과(구 HWPX 파서)를 새 파서로 재처리할지 여부와 시점 — 재처리하면 기존 원응답은 재생 전용이 된다.

## 6. 공고 후처리 결과의 네 가지 축 (작업114 추가)

| 축 | 필드 | 뜻 | 뜻하지 않는 것 |
|---|---|---|---|
| 처리 완전성 | `overallStatus`·`pendingParts` | 요청 영역·단계가 실행됐는가 | 결과가 구조적으로 맞다 |
| 구조 유효성 | `derivedStatuses`(원천), 최상위 `validity`(요약) | 자격 트리·요약이 로컬 구조 검사를 통과했는가 | 내용이 맞다, 사람이 확인했다 |
| 자격 충족 | 없음(AI가 만들지 않음) | — | `automaticEligibilityDecisionAllowed`는 항상 false |
| 사람 검수 | `humanReview` | 항상 `PENDING`으로 반환 | — |

`validity`(evidence-api-0.1.1부터):

```json
"validity": {"status": "HAS_INVALID_PARTS", "basis": "derivedStatuses",
             "invalidParts": [{"part": "ELIGIBILITY_TREE", "status": "INVALID", "errors": ["MISSING_ROOT", "..."]}],
             "notValidatedParts": []}
```

- `invalidParts`: `derivedStatuses` 중 status=`INVALID`인 부분 전부(현재 `ELIGIBILITY_TREE`·`SUMMARY`). `errors`는 트리의 `validationErrors`, 요약의 `reason` 그대로.
- `notValidatedParts`: 미실행(`NOT_EXECUTED`)·실패(`FAILED`)라 검사 결과가 없는 부분. INVALID와 다르다.
- `NO_INVALID_PARTS`는 "거절된 파생 결과가 없다"일 뿐 모든 항목 검증 완료나 사용 허가가 아니다. `REVIEW_REQUIRED` 트리도 사람 검수 전 초안이다.
- `overallStatus`·기존 enum·`eligibilityTree`(INVALID면 `tree=null`, `rejectedTree` 보존)는 바뀌지 않았다. 재현: 1·2단계 모두 정상 응답 + 트리 root 누락/NOT 자식 2개 → `COMPLETE` + `HAS_INVALID_PARTS`(시험 `evidence_api/tests/test_validity.py`).
- 같은 입력이라도 0.1.1 결과의 `resultContentSha256`은 0.1.0과 다르다(필드 추가). 과거 run은 다시 쓰지 않는다.

소비자 주의(제안, BE 소비 코드는 확인 필요):
- **자격 트리를 쓰는 곳**(자격 표시·판정 보조)은 `eligibilityTree.tree`가 있는지와 `derivedStatuses.ELIGIBILITY_TREE.status`(또는 `validity.invalidParts`)를 확인한다. `overallStatus=COMPLETE`만 보고 트리를 쓰지 않는다.
- **006 문서 처리 상태·022 사전규격 채택·기업 후보 저장**은 목적과 계약이 다르다. 이들에 자격 트리 유효성을 일괄 조건으로 걸지 않는다. 022에서 트리만 INVALID인 결과의 다른 영역을 채택할지는 BE·팀 결정 사항이다(4절의 PARTIAL 미채택 규칙은 그대로).

## 7. 기업 문서 후보 추출 경로 (작업111 구현, 작업114 공통 앱 등록)

| 경로 | 내용 |
|---|---|
| `GET /internal/v1/company-extractions/spec` | 고정 프롬프트·항목·BE1 매핑 초안(`LOCAL_DRAFT_NOT_TEAM_AGREED`) |
| `POST …/prepare` | 저장된 ParsedDocument → BE가 그대로 보낼 GMS 요청 본문·`requestSha256`(호출하지 않음) |
| `POST …/postprocess` | 같은 입력 + BE가 보관한 원응답 → `AI_DRAFT` 후보(원문 인용 복원·값 검사) |

- 순서는 공고와 같다: prepare → **BE가 GMS 호출·원응답 보관** → postprocess. AI는 GMS를 호출하지 않는다.
- 공통 앱의 Bearer 인증·본문 상한·X-Request-Id·오류 봉투가 그대로 적용된다(추가 미들웨어 없음).
- 상태: `overallStatus`는 처리 완전성, `contentCheck`는 값 거절 여부(공고의 `validity`에 해당하는 별도 축). `candidateCount` null=미실행·실패·미요청, 0=처리한 입력에서 못 찾음. 인용 불일치는 요청 거절이 아니라 해당 값 `REJECTED`(`QUOTE_NOT_IN_CITED_SOURCE`). 해시·버전·문서 상관 필드·요청 SHA 불일치는 422.
- 모든 후보는 `humanReview=PENDING`, `automaticProfileAdoptionAllowed=false`. 사용자 확인(API 6.13) 전 프로필에 반영하지 않는다.
- BE1 미확정(제안 상태 유지): 지분/전체 금액 저장 칸, 계약만 체결·수행 완료 구분(`completion_status`), 인증 코드·certType·날짜 의미, `basisDate`↔`effectiveDate` 대응, 후보 ID(`candidateId`/`fieldCandidateId`)·거절·검토 사유 저장. 상세 `docs/ai/company-extraction.md` 6절.

## 8. 버전 표기 (작업114)

- 오류 본문 `meta.apiVersion` = **응답한 앱**의 버전. 공통 앱에서는 모든 경로가 `integration-api-0.1.0`. 단독 앱은 자기 값(`evidence-api-0.1.1`, `company-extraction-api-0.1.0`). 이전에는 단독 기업 앱 오류가 evidence 버전을 표기했다.
- 성공 본문의 모듈 버전은 `versions.*`(공고 `evidenceApiVersion`, 기업 `companyExtractionApiVersion` 등)와 스키마 필드(`postprocessSchemaVersion`, `extractionSchemaVersion`)에 있다. 앱이 바뀌어도 같은 입력의 결과는 같다.
- `/health/ready`의 `versions`에 `companyExtractionApi`·`companyExtractionSchema`가 추가됐다.
- 경로 추가는 앱 버전을 올리지 않았다(기존 응답 불변). 같은 입력의 결과가 바뀐 공고 후처리만 evidence-api를 0.1.1로 올렸다.
- OCR 선택 기능(작업117)도 같은 규칙으로 버전을 올리지 않았다. OCR 블록이 없는 입력의 결과는 키·해시가 같다(작업121에서 114 코드와 대조). OCR을 켠 파싱 결과는 `versions.ocrEngineVersion`이 `parseIdentitySha256`에 들어가 구별된다. 신규 위치 종류·`ocrSources`에 대한 BE 호환은 미확인(`docs/ai/ocr.md` 8절).

## 9. OCR 선택 기능 (작업117, 기본 OFF)

운영자 환경 설정으로만 켜며 요청 필드는 없다. 켜진 경우의 결과 차이는 `docs/ai/ocr.md`. 이 문서의 4절 매핑에 대한 영향만 적는다.

- OCR로 읽은 단위는 `OCR_TEXT_UNVERIFIED`로 missingUnits에 남아 문서는 **최대 PARTIAL**이다. 전부 스캔인 PDF는 OFF에서 NO_TEXT, ON에서 PARTIAL이 된다(006 FAILED → PARTIAL 후보, 022는 PARTIAL을 채택하지 않는 기존 규칙 그대로). 이 변화를 006에 반영할지는 BE·팀 결정이며 AI는 COMPLETE로 승격하지 않는다.
- PNG/JPEG는 OFF/사용 불가면 UNSUPPORTED_FORMAT, OCR 결과가 있으면 PARTIAL, 글자 없음이면 NO_TEXT, 헤더 손상·픽셀 상한이면 PARSE_FAILED.
- OCR 블록은 `location.source=OCR`이며 결과의 `ocrSources`는 OCR 근거 위치 목록이다. **저장·자동 채택 차단을 구현한 것이 아니다.** 사용자 확인 화면·BE 저장 칸(검토 사유)은 미합의.
