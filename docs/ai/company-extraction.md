# 기업 문서 후보 추출 — 로컬 제안 계약 (작업111)

2026-11-11 기업 문서 추출 선별 후속: backend `5cca06ab`의 BE1 사전 v6를 공통 허용 목록·명세·오류 응답에 일치시켰다. 보안 HTTP v1은 이미 v6를 허용했으며, `company-extract-ko-0.3-secure-structured1`·마스킹·정확 바이트 송신 계약을 유지한다. 구형 내부 순수 함수의 프롬프트는 `company-extract-ko-0.2`로 올려 최종 input에 JSON 안내를 포함한다. 내부 경로도 전송 블록이 0개면 `NOT_EXECUTED / NO_USABLE_TEXT`, `modelRequest=null`이며, 모델 응답을 붙여 보내도 거절한다. 구형 major0 HTTP는 계속 차단한다. 배포·실모델·추출 품질 검증은 별도다.

> 2026-11-10 작업331: HTTP 기업 추출은 보안 major1 계약만 받는다. 아래 major0 설명은 오프라인 보관 응답 재생용이다. 새 송신 정책·BE 동시 적용·미지원 문서 제한은 [기업 문서 송신 보안](company-transmission-security.md)을 먼저 확인한다.


2026-11-02 / AI(Claude) 로컬 제안, BE1·BE 합의 전. 기준 커밋 `8b67fa5`. 코드 `ai-lab/notice_ai/company_extraction/`.
2026-11-04 작업188: backend `8c3762936fbfe3b1bfdaf19d162493568219e757` / v5 대조·수용, v4/v3 유지. 최신 근거·영향은 §8.
2026-11-03 작업130: backend `fd2fefb`(항목 사전 `2026-11-02.v4`) 대조, v4 수용·v3 유지(§3, §6).

**상태:** 명세·요청 조립·결정적 후처리·라우터·합성 시험 완료(기계적 경로). 실제 GMS 응답 품질은 측정하지 않았다. 작업114에서 공통 앱(`integration_api/app.py`)에 등록했다(공통 인증·상한·요청 ID·오류 봉투, 오류 `meta.apiVersion`은 공통 앱 값). API 9.3을 대체한다고 확정하지 않았다.

## 1. 범위

- 1차 추출 범위: 계약서·실적증명서(PROJECT), 인증서(CERTIFICATION). 텍스트가 읽힌 PDF/HWPX/DOCX의 ParsedDocument(`parse-local-0.1`, `documentDomain=COMPANY`)가 입력.
- 하지 않음: OCR·스캔 확장, 기업 RAG, 최종 추천, 재무비율, 인력/4대보험, 개인정보 추출, 프로필 자동 반영.
- BE1 075 `document_type` 중 `PROJECT_EVIDENCE`→PROJECT, `CERTIFICATE`→CERTIFICATION만 처리. `PORTFOLIO`·`FINANCIAL`·`OTHER`는 422 `DOCUMENT_TYPE_UNSUPPORTED`.

## 2. 흐름 (GMS 호출 주체는 BE)

1. BE → `POST /internal/v1/company-extractions/prepare`: target(companyId, documentId, contentVersion, parseResultId, fileSha256, documentType)·요청 유형·버전·ParsedDocument → `modelRequest.request`(그대로 보낼 Responses 본문)와 `requestSha256`, 입력 범위(`input`).
2. BE가 호출 전 횟수 확보·예산 확인 후 GMS 호출, 원응답 보관. 같은 문서·내용 버전의 자동 재시도와 다시 처리를 합해 기본 최대 3회다. 자동 재시도는 요청 미전송이 확실한 연결 실패와 429만 허용한다. `Retry-After`를 따르고, 없으면 기본 30초 × 누적 호출 수만큼 기다린다. 읽기 시간 초과·5xx·응답 중 끊김·결과 불명확 호출은 횟수에 남기며 자동 재시도하지 않는다. 응답 수신 후 후처리만 실패하면 보관 응답으로 후처리만 재생한다. 예산 장치 연결·검증 전에는 `DOCUMENT_EXTRACTION_ENABLED=false`다. 이 문구는 기존 BE 기본값을 설명하며 공고 재시도 정책이나 실행 설정을 변경하지 않는다.
3. BE → `POST /internal/v1/company-extractions/postprocess`: 같은 입력 + `stage{status, reason, requestSha256, response}` → AI_DRAFT 후보.
4. BE1은 후보를 확인 대기로 저장(6.13). AI 결과만으로 프로필·DB에 채택하지 않는다(`automaticProfileAdoptionAllowed=false`).

`GET .../spec`은 프롬프트 원문·`instructionsSha256`·항목·BE1 매핑을 준다. 인증·본문 상한·`X-Request-Id`·오류 봉투는 공통 앱(단독 실행 시 `install_error_handlers`)과 같다(`NOTICE_AI_INTERNAL_TOKEN` Bearer, 422는 필드 경로만, 입력 원문 미노출).

## 3. 버전 고정

| 항목 | 값 | 다르면 |
|---|---|---|
| `extractionSchemaMajor` | HTTP는 1만 허용(0은 내부 순수 함수 회귀용) | HTTP의 0은 422 `SECURE_CONTRACT_REQUIRED` |
| `fieldSetVersion` | `company-fields-local-0.1`(로컬 초안 namespace, BE1 사전 아님) | 422 `EXTRACTION_VERSION_UNSUPPORTED` |
| `promptVersion` | HTTP: `company-extract-ko-0.3-secure-structured1`, 내부 major0: `company-extract-ko-0.2` | 〃 |
| `profileFieldsVersion` | BE1 `ProfileFields.VERSION` = `2026-11-05.v6`(현재), `2026-11-04.v5`·`2026-11-02.v4`·`2026-11-01.v3`(이전, 유지) | 〃(`details.fields.profileFieldsVersion.supported`에 네 값) |
| 모델 | `gpt-6.1-sol`, max_output_tokens 4000, json_object, store=false | 요청 본문 변경 → 후처리 `MODEL_REQUEST_MISMATCH` |

`profileFieldsVersion`은 GMS 요청 본문에 들어가지 않는다. v3·v4·v5·v6 요청은 `requestSha256`·후보·값·상태가 같고, 결과의 `versions.profileFieldsVersion`과 그 때문에 `inputSha256`·`resultContentSha256`만 다르다(시험 `ProfileFieldsV4`·`ProfileFieldsV5`). v3 유지 근거: v3→v4 변경은 `ProfileFields.java`의 특허 분리(`patents` 의미, 신규 `patentCandidates`)뿐이고 이 모듈이 쓰는 PROJECT·CERTIFICATION 대상은 바뀌지 않았다. BE1이 이 모듈의 대상을 바꾸거나 v3 전송을 멈추면 v3를 내린다. `GET .../spec`의 `profileFieldsVersions`·`notProducedBe1Keys`가 이 표와 같다.

입력 상한 30,000자(로컬 값, 측정 아님). `options.onOverflow=REJECT`(기본)는 422 `INPUT_TOO_LONG`, `TRUNCATE_AT_BLOCK`은 블록 단위로 잘라 보내고 `input.truncated=true`, 결과는 COMPLETE가 될 수 없다(`PARTIAL/INPUT_TRUNCATED`).

## 4. 원문 포인터와 값

- 모델 입력: `[n] 텍스트`, 표 셀은 `[n] (표 t r행 c열) 텍스트`. 모델은 필드마다 `{"text": 원문 그대로, "src": n}`(열거형은 `value` 추가)만 낸다.
- 후처리는 `text`가 블록 `[src]` 안에 있는지(공백 무시) 확인하고, **저장된 블록 원문을 인용(quote)으로 복원**한다. 값(금액·날짜·비율)은 복원한 원문 부분 문자열에서 결정적으로 읽는다. 모델 문장·계산값은 쓰지 않는다.
- 금액: 아라비아·한글 숫자(삼억오천만, 3억 5,000만) → 원 정수. 두 금액이 다르면 null. `(단위: 천원)` 문맥이면 곱하지 않고 null(`AMOUNT_UNIT_SCALE_IN_CONTEXT`). 지분 금액은 원문에 적힌 것만, 지분율로 계산하지 않는다.
- 날짜: 한 값에 날짜 하나만 ISO로. 범위 전체·상대(계약일로부터)·연월만·두 자리 연도는 null + 사유.
- 열거형: `performanceStatus`(CONTRACTED/IN_PROGRESS/COMPLETED), `partyRole`(SOLE/JOINT_LEAD/JOINT_MEMBER/SUBCONTRACTOR)은 근거 원문에 해당 단서어가 있어야 한다. 완료는 준공·완료·검수 표현만, `준공예정` 등은 거절. 종료일 경과로 완료를 추정하지 않는다.
- confidence는 만들지 않는다(`null`). 078 `confidence`는 NULL 허용.

### 필드 상태

| status | 뜻 |
|---|---|
| EXTRACTED | 원문 위치 확인, 값 확정(검토 사유가 있을 수 있음) |
| UNRESOLVED | 원문 위치는 맞지만 값 하나로 정할 수 없음 → `value=null` + 사유 |
| REJECTED | 포인터·문맥·형식 오류 → 값 버림, `rejectedReason` |
| NOT_IN_RESPONSE | 모델이 내지 않음(문서에 없다는 증명 아님) |

### 거절·검토 사유(주요)

| 구분 | 코드 |
|---|---|
| 필드 거절 | `QUOTE_NOT_IN_CITED_SOURCE`(+`foundInOtherBlocks`), `FIELD_SOURCE_OUT_OF_RANGE`, `FIELD_SOURCE_NOT_SENT`(잘린 입력), `FIELD_SHAPE_INVALID`, `LABEL_CONFLICT`(예: 발급일 라벨의 값을 validUntil로), `RANGE_START_USED_AS_END`/`RANGE_END_USED_AS_START`, `VALUE_IS_LABEL`(표 머리글·항목명), `ENUM_VALUE_INVALID`, `ENUM_CUE_MISMATCH`(계약만 있는데 COMPLETED), `STATUS_CUE_NEGATED`, `PERSONAL_DATA_PATTERN`, `FIELD_ROW_MISMATCH`(사업별 행 표에서 다른 행 값) |
| 필드 검토 | `LABEL_NOT_FOUND`, `LABEL_AMBIGUOUS`, `FIELD_FROM_DIFFERENT_TABLE`, `FIELD_ACROSS_OTHER_RECORD`, `FIELD_ACROSS_OTHER_CANDIDATE`, `FIELD_IN_OTHER_CANDIDATE_SPAN`, `FIELD_ON_OTHER_PAGE`, `AMOUNT_SOURCE_SHARED_ACROSS_CANDIDATES`, `CURRENCY_NOT_STATED`, `VAT_TEXT_PRESENT`, `DATE_*`, `AMOUNT_*` |
| 후보 검토 | `SHARE_AMOUNT_INCONSISTENT`(전체×지분율≠지분금액, 값은 그대로), `SHARE_EQUALS_TOTAL_IN_JOINT_CONTRACT`, `SHARE_GREATER_THAN_TOTAL`, `COMPANY_SHARE_AMOUNT_NOT_STATED`, `SOLE_ROLE_WITH_PARTIAL_RATE`, `DATE_ORDER_INVALID`, `COMPLETED_STATUS_IN_CONTRACT_DOCUMENT`, `ISSUE_DATE_EQUALS_VALID_UNTIL`, `VALID_UNTIL_NOT_STATED`, `DUPLICATE_CANDIDATE`, `NO_KEY_FIELD`(→ 후보 REJECTED) |

검증은 원문 위치·라벨 문맥·형식만 확인한다. 의미상 사실(이 금액이 정말 이 사업 몫인지)을 증명하지 못하므로 모든 후보는 `AI_DRAFT`, `reviewRequired=true`, `userConfirmation=PENDING`이다. 라벨 단어 목록은 합성·공개 표본 기준의 작은 고정 목록이며 측정된 사전이 아니다.

## 5. 상태 — 처리 완전성과 내용 유효성은 다른 축

| 필드 | 뜻 |
|---|---|
| `typeStatuses.{PROJECT,CERTIFICATION}` | SUCCEEDED / NOT_FOUND_IN_PROCESSED_INPUT(`candidateCount=0`, 정상 0건) / PARTIAL(일부 후보 거절) / FAILED(`candidateCount=null`) / NOT_EXECUTED / NOT_REQUESTED |
| `overallStatus` | 처리 완전성만: COMPLETE / PARTIAL(`INPUT_TRUNCATED`, `SOURCE_PARTIALLY_PARSED`, `SOME_TYPES_NOT_COMPLETED`) / FAILED(`INCOMPLETE_RESPONSE`, `INVALID_JSON`, `INVALID_MODEL_OUTPUT_SHAPE`, 호출 실패) / NOT_EXECUTED |
| `contentCheck.status` | NO_REJECTIONS / HAS_REJECTIONS / NOT_EVALUATED, 거절·미확정 필드 수와 사유 집계 |

**COMPLETE는 채택 신호가 아니다.** 거절된 값이 있어도 처리가 끝났으면 COMPLETE일 수 있다(공고 후처리의 트리 INVALID/COMPLETE 사례와 같은 구조, 작업111 §5 재현). 소비자는 후보·필드 상태와 `contentCheck`를 함께 본다.

## 6. BE1 대조표 (기존 v4 대조 + 아래 명시한 v5 갱신, 확인 vs 초안)

확인한 원문(작업130, 129 고정 사본 `be-source/fd2fefb/`): `ProfileFields.java`(VERSION `2026-11-02.v4`, 27행), `PerformanceRecord`·`ProfileItem`(8b67fa5와 같음), `SupplementFields.java`(6.11 직접 입력 형식, 신규), `ProfileFinalizer.memberProject`(회원 수행 이력 → PerformanceRecord), API 6.11 항목별 형식 표·6.13·9.3, ERD 069/075/077/078/089. 처음 대조는 8b67fa5(v3). BE1 항목 사전 v2~v4 원문과 인증 코드표는 "저장소 밖 공유"로 **찾지 못했다**.

6.11 형식은 회원 직접 입력(USER_SUPPLEMENT) 경로다. 6.13 문서 확인이 어떤 형식으로 프로필에 쓰는지는 명세에 없으므로, 아래 6.11 키는 가장 가까운 기존 칸이며 문서 추출 매핑 합의가 아니다.

| AI 필드 | BE1 대상 | 상태 |
|---|---|---|
| PROJECT.projectName | `PerformanceRecord.title` / 089 `project_name` / 6.11 project `title` | 대상 확인 |
| client | `agencyName` / 089 `client_name` / 6.11 `client` | 대상 확인 |
| contractDate | 089 `contract_date`(6.11 키 없음) | 대상 확인 |
| periodStart / periodEnd | `startDate`/`endDate`, 089 `start_date`/`end_date`, 6.11 `periodStart`/`periodEnd` | 대상 확인 |
| totalAmount | 089 `total_amount`; `amount` + `amountScope=TOTAL_CONTRACT` | 대상 확인 |
| shareAmount | `amount` + `COMPANY_SHARE` + `amountBasis=SOURCE_STATED`. 6.11 project는 한 기록에 금액 1개 + `amountScope`. 전체·지분 금액이 둘 다 있는 문서에서 무엇을 남길지(089 `contract_amount`/`total_amount`) 미정 | **BE1 결정 필요** |
| shareRate | 069 `share_rate` / `PerformanceRecord.shareRate`(0~100, 소수 6자리). v5 6.11 project `shareRate`가 선택 입력이며 UNVERIFIED로 전달한다(§8). 계산에는 쓰지 않는다 | 대상 확인 |
| partyRole | 069 `party_role` / `PerformanceRecord.PartyRole`(값 4개 같음), 6.11 `partyRole` | 대상 확인 |
| performanceStatus | BE1 확인 저장: COMPLETED→completionStatus=COMPLETED, IN_PROGRESS→IN_PROGRESS, CONTRACTED·누락→생략(null). completedDate는 COMPLETED일 때만 전달. AI_DRAFT는 회원 확인 전 채택하지 않음 | 대상 확인(221) |
| contractorName / holderName | 저장 필드 아님. 회사명 대조 확인용 | 로컬 제안 |
| CERTIFICATION.certificationNo | `certifications` scope `certNo`(6.11 `{certType, certNo?}`, 번호 없으면 BE1이 `itemKey`) | 대상 확인 |
| validFrom / validUntil | `certifications` value `validFrom`/`validUntil`(6.11·`SupplementFields.validity`, 선택 `YYYY-MM-DD`). 문서 확인 경로의 형식은 확인 필요 | 대상 확인(v4에서 갱신) |
| certificationName | 6.11 형식에 이름 칸 없음. scope `certType`은 코드이며 이름→코드 표가 없다 | **BE1 결정 필요** |
| issuer | `certifications` value(자유 객체, issuer 키 없음) | **BE1 결정 필요** |
| issueDate | `ProfileItem.effectiveDate` 후보(인증의 기준일 의미 미정, 6.11 키 없음) | **BE1 결정 필요** |

생성하지 않는 BE1 키(`notProducedBe1Keys`): `certifications` scope `certType`(6.11 허용 값 목록 SME_CONFIRMATION…ISO_27001…OTHER는 있으나 인증명→코드 표가 없어 사용자·BE1이 확인 때 정한다), `patents`/`patentCandidates`(v5는 KIPRIS 등록 특허·후보 미생성, 회원 직접 입력은 itemKey 유지. 기업 문서는 특허 출처가 아님), 6.11 `completionStatus`(AI가 직접 생성하지 않으며 BE1 확인 저장에서 performanceStatus를 변환).

- 요청서의 `{value, scope, basisDate}`: BE1 공개 DTO에서 `basisDate` 이름은 찾지 못했다. `ProfileItem`은 `value`·`scope`·`effectiveDate`를 쓴다(fd2fefb에서도 수집기·`ProfileFinalizer` 내부 이름이 basisDate, 6.11 409 `details`는 `effectiveDate`). 미확인으로 둔다.
- 078 저장 제안(초안): 필드 1행 = `field_code`=`PROJECT.totalAmount`(로컬 namespace), `item_order`=후보 순서, `candidate_id`=`fieldCandidateId`(`cand-….필드`), `proposed_value_json`=value(UNRESOLVED·REJECTED는 SQL NULL), `raw_text`=sourceText, `location_json`=evidence(spanKey·blockId·location·match), `confidence`=NULL, `proposal_status`=PROPOSED(EXTRACTED·UNRESOLVED)/INVALID(REJECTED). 078에 거절·검토 사유 칸이 없다 → BE1 결정 필요.
- 6.13 예시는 필드 단위 candidateId(`candidate-amount-1`), 9.3 예시는 사업 단위 후보다. 결과는 둘 다 지원하도록 `candidateId`(기록)와 `fieldCandidateId`(필드)를 함께 준다. 어느 단위로 확인받을지 BE1 결정 필요.
- 077: `run_status` ← 호출 결과, 완전성 상태 ← `overallStatus`, `item_count` ← Σ`candidateCount`(실행 안 됨·실패는 NULL, 0은 정상 0건).

## 7. 시험·예시

- `python -m unittest discover -s notice_ai/company_extraction/tests -t .`(작업 디렉터리 `ai-lab`) — 합성 문서 3종(+천원 단위 변형)·손으로 만든 응답. 모델 품질 측정 아님.
- `python -m notice_ai.company_extraction.export --out <새 폴더>` — OpenAPI·JSON Schema·BE1 매핑·버전표(`be1-versions.json`)·예시(정상·반례). 예시는 현재 버전 v5로 만든다.
- 패키지 `openapi.json`은 생성값과 같아야 한다(`Api.test_package_openapi_is_generated_value`). 요청·결과 모델 스키마를 바꾸면 공통 앱 `integration_api/openapi.json`도 바뀌므로 함께 재생성한다.
- 실제 증빙 문서 일반화(서식 다양성, 스캔, 표 병합)는 미확인.

## 8. 작업188 — v5 영향·소비 계약 (2026-11-04)

기준 BE `8c3762936fbfe3b1bfdaf19d162493568219e757`의 파일을 직접 읽고 v4 `fd2fefb`와 대조했다. PROJECT·CERTIFICATION의 **이 AI 초안 형식**은 유지한다. BE 전체 계약이 동일하다는 뜻은 아니다. API/ERD는 `docs/사이42_API명세서_2026-11-04.md`와 `docs/사이42_통합ERD_최종v4_2026-11-04.md`다. 아래 Java 위치는 `Backend_/sai42/src/main/java/a509/sai42/company/` 상대 경로다.

### 공통 의미와 반영 경로

- 모든 AI 필드의 출처는 `target`의 기업 문서·contentVersion·parseResultId·fileSha256와 `evidence{blockId,spanKey,location,quote,quoteSha256,match}`다. 원문과 해시를 대조하고 필드별 포인터를 복원한다(`source.py:51`, `checks.py`의 `_evidence`, `service.py:187`). 이는 의미 사실 검수나 BE evidenceId 발급이 아니다.
- AI 후보는 `AI_DRAFT`, 사용자 확인 `PENDING`, 자동 반영 false다. 후보/필드 확인 단위는 BE1 결정 필요. API:2519~2542의 6.13은 ACCEPT/CORRECT/REJECT와 프로필+outbox 트랜잭션을 규정하나 문서 후보→프로필 필드 변환 형식은 정하지 않는다. 9.3(API:3250~3287)은 목표 계약이며 아직 의미 추출 미구현이라고 명시한다. 로컬 AI 모듈의 기계적 완료와 BE 저장 실연동은 별개다.
- 아래 PROJECT scope는 직접 입력의 `project` `{itemKey}`(서버가 항목 ID로 발급), 인증 scope는 `{certType,certNo}` 또는 번호 부재 시 `{certType,itemKey}`를 말한다(`SupplementFields.java:108~140,239~240,257`). AI는 프로필 scope를 받거나 만들지 않는다. `certType`·`otherKey`를 LLM 자유 생성으로 결정하지 않는다. 인증 코드 OTHER의 추가 분류/병합 규칙은 미합의다.
- 기준일은 `ProfileItem.effectiveDate`(api/ProfileItem.java:18~25,35)이며 scope를 대신하지 않는다. AI 문서의 개별 날짜와 BE 기준일을 자동 동일시하지 않는다. 스냅샷은 확정 당시 사전 버전을 보존한다(api/CompanyProfileSnapshot.java:25~26,40).
- 아래 `반영`의 P는 **BE가 사용자 확인 후 문서 매핑을 결정할 대상 후보**다. 6.11 직접 입력은 기존 별도 경로일 뿐 6.13 구현을 대신하지 않는다. 직접 입력은 연결 회원 확인→`ProfileItemService` 저장·재확정→회원용 수행 이력/인증으로 가며 공개 공공 값과 구분한다. AI는 이 경로를 호출하지 않는다.

### 필드별 영향표

| AI 키 | BE 대상·값 형태 | scope / 기준일 | 출처·확인·반영 | v4→v5 차이·근거 |
|---|---|---|---|---|
| PROJECT.projectName | `title` 문자열 | project itemKey / 별도 날짜 없음 | 문서 포인터·P | 추출 동일. Finalizer:297~316, Supplement:399~400 |
| PROJECT.client | `agencyName`, 직접 입력 `client` 문자열 | project itemKey / 없음 | 문서 포인터·P | 동일. Finalizer:311~312 |
| PROJECT.contractorName | 기업명 문자열, 저장칸 없음 | 프로필 scope 없음 / 없음 | 회사 귀속 확인용 초안 | 동일. 자동 기업 매칭 금지 |
| PROJECT.contractDate | 089 `contract_date`, ISO 날짜/null | project 별도 기록 / 계약일 | 문서 포인터·P, 6.11 키 없음 | 동일. ERD:4977 |
| PROJECT.periodStart | `startDate` / `periodStart`, ISO 날짜/null | project itemKey / 시작일 | 문서 포인터·P | 동일. Finalizer:312 |
| PROJECT.periodEnd | `endDate` / `periodEnd`, ISO 날짜/null | project itemKey / 종료일 | 문서 포인터·P | 동일. 종료 경과≠수행 완료. Finalizer:312, Performance:37 |
| PROJECT.totalAmount | 089 `total_amount`; 정수 원/null → `amount` + TOTAL_CONTRACT 후보 | project itemKey / 금액기준 시각 별도 | 문서 포인터·P | 동일. 전체금액≠기업 지분금액. Performance:14~21, Finalizer:300~303, ERD:4982 |
| PROJECT.shareAmount | 정수 원/null → `amount` + COMPANY_SHARE·SOURCE_STATED 제안 | project itemKey / 제출시각과 원문 시점 구분 | **BE1 결정 필요**, 전체와 동시 존재 시 보존 방식 미합의 | 동일. Finalizer:300~315, ERD:4980~4982 |
| PROJECT.shareRate | 소수 %/null; `shareRate` (0~100, 소수6자리) | project itemKey / 별도 기준일 없음 | 문서 포인터·P | **6.11 선택 키 추가**. Supplement:406~410, Finalizer:308~313. 회원 입력은 UNVERIFIED·금액 계산 안 함. AI 필드/파싱 변경 없음 |
| PROJECT.partyRole | SOLE/JOINT_LEAD/JOINT_MEMBER/SUBCONTRACTOR | project itemKey / 없음 | 문서 단서·P | 동일. Performance:166~171, Finalizer:304~305. 역할만으로 금액 scope 추정 안 함 |
| PROJECT.performanceStatus | CONTRACTED/IN_PROGRESS/COMPLETED 초안 | project별 / 원문 완료 표현 | BE1 CandidateValues에서 회원 확인 후 completionStatus로 변환 | COMPLETED→COMPLETED, IN_PROGRESS→IN_PROGRESS, CONTRACTED·누락→생략. 공고별 실적 인정 판정과 별개 |
| CERTIFICATION.certificationName | 문자열; 이름→certType 표 없음 | cert scope는 BE/사용자 결정 / 없음 | **BE1 결정 필요** | 동일. ProfileFields:66~67, Supplement:167~171,239~240 |
| CERTIFICATION.certificationNo | 식별문자열/null → scope.certNo 후보 | cert scope / 없음 | 문서 포인터·P | 동일. Supplement:108~140,239 |
| CERTIFICATION.issuer | 문자열; 명시적 issuer 계약 없음 | cert scope / 없음 | **BE1 결정 필요** | 동일. Supplement:239~240,393~396는 유효기간만 검사 |
| CERTIFICATION.holderName | 기업명 문자열, 저장칸 없음 | scope 없음 / 없음 | 기업 귀속 확인용 초안 | 동일. 자동 귀속 확정 안 함 |
| CERTIFICATION.issueDate | ISO 날짜/null; effectiveDate와 같다고 확정 못함 | cert scope / 발급일과 BE 기준일 별도 | **BE1 결정 필요** | 동일. ProfileItem:22,35, Supplement:393~396에 발급일 없음 |
| CERTIFICATION.validFrom | ISO 날짜/null → value.validFrom 후보 | cert scope / 유효 시작일 | 문서 포인터·P, 문서 확인 매핑 미합의 | 동일. Supplement:393~396 |
| CERTIFICATION.validUntil | ISO 날짜/null → value.validUntil 후보 | cert scope / 유효 종료일 | 문서 포인터·P | 동일. 발급일 대체 금지. Supplement:393~396 |
| 비대상 patents | KIPRIS 등록 특허 목록 | 빈 scope / 최신 성공 수집 | v5는 회원 확인 없이 공공 출처 확인 | **변경됨**. ProfileFields:24~26, Finalizer:431~454. AI 미생성 |
| 비대상 patentCandidates | v5 신규 미생성, v4 과거 스냅샷만 | 과거 scope 보존 | 추출/채택 대상 아님 | ProfileFields:70~76. 임의 삭제·생성 안 함 |
| 비대상 회원 patents | 회원 직접 입력 | itemKey / 회원 입력 기준 | UNVERIFIED, 공공 목록과 별개 | 동일. ProfileFields:26, Finalizer:250~254. AI 미생성 |

### BE 확장과 문서·구현 간 차이

1. `PerformanceRecord`의 `linkStatus/completeness/periodStatus/amountComposition` 및 `SUM_OF_YEARLY_AMOUNTS`는 NTIS 연속 과제·연도 행 범위다(api/PerformanceRecord.java:35~38,59~62,104~107,186~191,197 이후). `periodStatus=PERIOD_ENDED`는 실제 완료가 아니다. 회원/조달용 호환 생성자는 이 필드를 null로 둔다(:127~134). 기업 문서에서 이 값·연도 합계를 만들지 않는다. 공통 BE DTO의 추가를 AI 후보 DTO의 추가로 옮기지 않았다.
2. 직접 입력 `projectType`은 PROCUREMENT/RND/OTHER→목록 분류(`ProfileFinalizer.java:100~102,306~307`, `SupplementFields.java:401~404`, API:2271~2273). **AI의 PROJECT라는 추출 유형만으로 PROCUREMENT나 RND를 정하지 않는다.**
3. 연결 회원 누구나 직접 입력 수정·삭제 가능(`ProfileItemService.java:105,147~154`), 재확정은 `finalizeForMemberChange`(:203~204)로 이동했다. 권한·트랜잭션·outbox는 BE 소유이며 이 모듈에 추가하지 않는다.
4. 2026-11-11 BE1 확인 저장 소스 대조로 완료 상태의 미확인 사항(Q4)을 정리했다. CandidateValues는 회원 확인 시 COMPLETED/IN_PROGRESS를 completionStatus로 옮기고 CONTRACTED·누락은 생략한다. completedDate는 COMPLETED일 때만 옮긴다. AI 초안을 확인 없이 완료 확정 상태로 채택하지 않는다.
5. 항목 사전 원문·인증 이름→코드 매핑은 확보 못했다. v5 확장으로 certType/issuer/issueDate/shareAmount를 합의 완료로 승격하지 않는다. performanceStatus 매핑은 위 확인 저장 대조로 별도 확정했다. 078의 거절·검토 사유 저장 위치와 candidateId 확인 단위, 요청 버전 선택 정책도 BE1 확인 필요다.
6. 지분율 정밀도는 기존 경계가 남아 있다. AI `values.rate`는 원문 `12.1234567%`를 EXTRACTED·AI_DRAFT `12.1234567`로 보존하지만 BE `SupplementFields.project`/`PerformanceRecord.validShareRate`는 소수 6자리를 넘으면 거절한다. 추출값 확정과 BE 입력 유효성은 별개이며 소비자는 이 초안을 직접 입력으로 곧바로 보내거나 임의 반올림하지 말고 사용자·BE 검증을 거쳐야 한다. 이번에는 기존 파서/검사 의미를 바꾸지 않았다(`share-precision-boundary.json` 재현).

### 버전·지문·통합 안내

v5 현재 + v4/v3 명시적 유지. 예전 고정 요청 소비자를 유지하고, 문서 PROJECT/CERTIFICATION의 후보 형식이 동등함을 합성 입력 4종에서 비교한다. BE1이 사용 대상 의미를 바꾸거나 이전 버전 전송 종료를 확인하면 해당 이전 버전을 내린다. 알 수 없는 날짜·대소문자·와일드카드는 422다. 특허 처리 의미가 모든 버전에서 같다고 주장하지 않는다.

`fieldSetVersion`, `promptVersion`, `checksVersion`, 모델 `gpt-6.1-sol`·출력상한은 유지한다. 모델 본문·requestSha256·후보는 v5/v4/v3 동일. 입력 wrapper의 profileFieldsVersion이 바뀌므로 inputSha256·versions echo·resultContentSha256은 다르다. sourceContext·파싱·공고 후처리 API 및 공통 OpenAPI 변경 없음. export의 현재 예시만 v5가 되며 정규화 전후 대조는 run에 남긴다.

2번은 이 작업의 변경 파일만 최신 통합본에 반영한다. `required_suites.json`은 새 `ProfileFieldsV5` 4개 ID를 기존 기업 suite에 병합하고 다른 작업 등록을 보존한다. `.gitlab-ci.yml`, Backend_, infra/DB 설정 변경은 0개다. 실제 6.13 저장 adapter·확인 매핑은 BE 담당 인계 항목이며 이 작업에서 Java/DB 연결은 구현하지 않았다. 재현은 기존 AI 환경에서 `python -B -X utf8 -m unittest discover -s notice_ai/company_extraction/tests -t .`, `python -B ci/run_required.py --strict-env --out <새 폴더>`다. source-only patch/package와 변경 지문은 `output/ai-company-v5-compat-20261104/run-01/`에 있다. 전체 통합·Linux·실 GMS 품질·사람 검수 완료가 아니다.

## 2026-11-11 완료일·무기한 확장과 확인 저장 매핑

- 기준: BE1 확인 저장 head 36ddaf46170605f0ab60961fdbefa1d6ed224a9e, 매핑805882c7. 현재 대조 소스이며 운영 배포 완료를 뜻하지 않는다.
- extractionSchemaMajor=1 / company-extraction/v1 유지. fieldSetVersion=company-fields-local-0.2, promptVersion=company-extract-ko-0.4-completion-validity1, transmissionPolicyVersion=company-structured-ko-1.1을 명시 선택한다. 기존0.1 기본은 유지한다.
- PROJECT.completedDate는 실제 완료일(YYYY-MM-DD) 초안. 계약기간 종료일·준공예정일을 대체하지 않는다. 확인 저장은 완료 상태일 때만 허용한다.
- CERTIFICATION.noExpiry는 원문에 무기한이 명시된 경우만 value=true. validityType/INDEFINITE는 최종 필드가 아니다. 날짜 누락은 모름이며 noExpiry를 추론하지 않는다. 시작 조건은 별도다.
- BE1은 noExpiry=true만 복사하고 validUntil 동시 입력을422로 거절한다. CORRECT로 회원이 충돌을 해소할 수 있다. AI는 동시에 추출된 두 값을 VALIDITY_CONFLICT로 거절하므로 이 초안과 BE 확인 API의 입력 충돌 처리는 별도 층이다.
- CandidateValues/문서 확인 저장 매핑은 BE1 소유다. AI는 원문 근거가 있는 후보와 새 버전 선택·정확바이트 송신검증을 담당한다.
