# BE2 → BE3 채택 묶음 · 대표 011 · 허용 근거 009 표본 (2026-11-09, BE3 리뷰 반영판)

작성: BE2 / 대상: BE3 (요청 4번 "같은 채택 묶음의 대표 011과 허용 근거 009", 5번 "대표 006 ↔ 009 대응과 채택 묶음·포인터·manifest", BE3 리뷰 "P·R·채택 묶음·manifest가 한 사례에서 이어지는 표본")

기준 코드: backend `24b6e15c` + 브랜치 `S15P31A509-be2-seal-null-fields`(`5d7b4659`, 리뷰 반영)

이 표본은 **실제 BE2 코드로 테스트 DB에서 만든 값**입니다. id·해시는 그 실행값입니다. 만든 순서는 다음과 같습니다.

1. 문서 3개를 파싱 저장해 P와 009를 만들었습니다.
   - 제안요청서(SYNA)
   - 과업지시서(SYNB)
   - 제안요청서 사본: 요청 입력에 넣지 않은 문서
2. AI 계약 예시 `02-final` 응답을 검증하고 R로 저장했습니다. 순서는 011·010·012·106 → 013 → 봉인 v2입니다.
3. S1(입력 2개) → S2 → S3 → S4(균등) → 채택 묶음 B → 포인터를 만들었습니다.
4. 각 행을 그대로 뽑았고, BE3 포트 `NoticeFixedInputSource.fixedInput` 응답도 같이 넣었습니다.

첨부: 같은 폴더 `BE3전달_채택근거표본_2026-11-09/1_ready_with_evidence.json`. 앞서 보낸 같은 이름의 파일을 대체합니다.

파일 구조
- `labels`: 011 item_id → id, 문서 3개 id
- `adoption`: 묶음 B id, 포인터 차수
- `sealHash`
- `manifest`: BE2 원본 행
- `be3Port`: BE3가 받는 값
- `rejectedWhenEvidenceUnresolved`: 근거 미해결로 거절된 사례

---

## 1. 한 사례로 이어지는 P → R → 채택 묶음

| 단계 | 파일 위치 | 값 |
|---|---|---|
| P | `manifest.parseResults_P` | 문서 3개의 P(`prs-…`, 입력 파일 지문) |
| R | `manifest.resultSet_R` | `AI_STRUCTURING`, `seal_schema_version = notice-result-set-seal/v2`, `ai_result_id`·`result_content_sha256`·`content_hash` |
| RI | `manifest.resultSetInput_RI` | `PARSE:<prs SYNA>`·`PARSE:<prs SYNB>` 둘 다 `PROCESSED`, 문서 id·P id 연결 |
| S1·S2 | `inputSelection*`, `reviewSnapshot_S2`, `review*Adoption_S2` | 입력 2개 필수, 두 입력 모두 이 R로 채택 |
| S3 | `coreTaskSelectionItems_S3` | `D-4 → core-1`, `T-5 → core-2`, `D-6`은 `MERGED → core-1` |
| S4 | `weightPackage*_S4` | 균등(`equal-weight/v1`) |
| 묶음·포인터 | `bundle_B`, `pointer` | `task_readiness = READY`, `pointer_seq = 1`, 묶음 `content_hash` = `be3Port.contentHash` |

## 2. 대표 011 → 013 → 009 → 006 (`manifest.representativeTasks_011_013_009_006`)

| core_task_key | 011 | 009 | 006 |
|---|---|---|---|
| core-1 | D-4 | `prs(SYNA):SYNA-p4-b4`·`b5`·`b6` (DIRECT) | 제안요청서.pdf |
| core-2 | T-5 | `prs(SYNB):SYNB-section0-P0001`~`P0006` (DIRECT) | 과업지시서.hwpx |
| (MERGED → core-1) | D-6 | `prs(SYNB):SYNB-section0-P0001`~`P0006` (DIRECT) | 과업지시서.hwpx |

- 행마다 009 `content_hash`·`quote_text`·`location_json`, 006 `opportunity_revision_id`(= 공고 버전)가 들어 있습니다.
- `be3Port.tasks`는 2개(core-1·core-2)이고, `taskId`는 대표 011 id입니다.

## 3. 허용 근거 009 (`manifest.allowedEvidence_013`, 집계 `allowedEvidence_013_by_entityType`)

| entity_type | link_role | 연결 | 009 |
|---|---|---|---|
| ELIGIBILITY_RULE | DIRECT | 8 | 4 |
| EVALUATION_CRITERION | DIRECT | 5 | 5 |
| REQUIREMENT | DIRECT | 15 | 9 |
| SUBMISSION_REQUIREMENT | DIRECT | 2 | 2 |

- 허용 009는 이 묶음 R의 013이 가리키는 009 전부입니다.
- 예시 응답에 `equivalentEvidenceKeys`가 없어서 EQUIVALENT는 0건입니다.
- 013은 봉인 전에 저장하고, 봉인 해시(v2)에 `evidenceLinks`로 들어갑니다. 봉인 뒤 013 쓰기는 DB가 거절합니다.

## 4. 같은 쪽·위치의 다른 문서 (`manifest.samePageLocation_twoDocuments_009`)

| 009 span_key | 문서 | 013 연결 |
|---|---|---|
| `prs(SYNA):SYNA-p2-b3` | 제안요청서(요청 입력) | 있음 |
| `prs(사본):SYNA-p2-b3` | 제안요청서 사본(요청 입력 아님) | 없음 |

- 블록 ID·쪽·위치·원문이 같아도 009는 문서·P로 구분됩니다.
- 013은 요청 입력 문서의 009만 가리킵니다.

## 5. 근거 미해결 거절 (`rejectedWhenEvidenceUnresolved`, BE3 리뷰 1번)

- 사례: 같은 응답인데 요청 입력에서 SYNB만 뺐습니다. 이러면 T-5·D-6 근거가 이 R의 입력 밖에 있게 됩니다.
- 결과: `EVIDENCE_UNRESOLVED`
  - `detail`에 항목·근거별 사유(`EVIDENCE_SOURCE_MISMATCH`) 12건이 담깁니다.
  - R은 만들어지지 않습니다(`resultSetCreated = 0`).
- 같은 응답을 다시 받아도 009가 불변이라 같은 사유로 거절됩니다(테스트 `근거를_대조하지_못한_항목이_있으면_R을_만들지_않고_거절하며_재전달도_같은_판단이다`).
- 그래서 근거가 빠진 항목이 채택 가능한 R로 넘어가는 경로가 없습니다.

## 6. 이 표본에 없는 것

- **1단계 추출 후보 ↔ 채택 항목, 인용 → 009(`citationSpans`)**: BE3 추출 결과가 있어야 대응을 만들 수 있습니다. 실제 추출 결과 표본을 주시면 같은 묶음으로 만들어 드리겠습니다.
- **AI 운영 응답**: AI `postprocess/v1`은 운영 반영 전이라 계약 예시로 만들었습니다. AI가 `evaluationStage`를 추가한 새 02-final 예시를 주셨으니, 다음 갱신 때 반영합니다.
- **공고 배점 기반 가중치**: 별도 정책 합의 뒤에 만듭니다.
