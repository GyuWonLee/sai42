# 리랭커 오프라인 평가 준비 (작업111, BE3 전 범위)

2026-11-02 / AI(Claude) 로컬 준비. 코드 `ai-lab/notice_ai/rerank_evaluation/`. 모델 로딩·다운로드·GPU·GMS 없음.

**상태:** 자료 형식·합성 평가 자료(AI 라벨 초안)·사람 검수표·BM25 예측·비교 계산기 완료. 사람 검수 0건, CROSS_ENCODER 예측 미실행, 추천 품질 측정 아님.

## 1. 자료 형식 (`rerank-eval-set-local-0.1`)

- `queries[]`: `queryId`, `kind`(EVALUATION_ITEM / TASK_ITEM — 따로 집계), `itemRef`(RFP 평가항목·과업 ID), 원문 `text`·`textSha256`, 공고 출처.
- `candidates[]`: 기업 실적·설명·근거 `text`, `kind`(PERFORMANCE_RECORD / COMPANY_DOCUMENT_UNIT / COMPANY_PROFILE_ITEM), 출처(documentId·contentVersion·parseResultId·spanKeys 또는 profileRevisionId), `facts`(claimType·partyRole·amountScope — 오류 묶음용, 라벨 아님).
- `labels[]`: 모든 질의×후보 쌍에 하나씩.
  - `relevance` 2 관련 / 1 부분 관련 / 0 무관 — 순위 지표에만 사용.
  - `trap`: SURFACE_ONLY, PRODUCT_NOT_BUILD, CONTRACT_NOT_COMPLETED, SUBCONTRACT_ROLE, SHARE_AMOUNT, PROPOSAL_NOT_AWARDED, PERIOD_OR_VALIDITY.
  - `recognition`(실적 인정 초안): RECOGNIZABLE / NOT_RECOGNIZABLE / UNDETERMINED / NOT_APPLICABLE — **관련성과 별개**, 공고 기준·사람 확인 전에는 판정 아님.
  - `labelSource` AI_DRAFT/HUMAN, `reviewStatus`, `reviewer`, `reviewedAt`, `reason`, `labelBasis`(EXPLICIT / DEFAULT_NO_OVERLAP).
- `evalSetSha256` = 질의·후보 ID와 textSha256의 해시(라벨 제외). 예측은 이 값이 같아야 비교된다.

합성 자료 `synthetic-company-001-v1`: 질의 6(평가 3·과업 3), 후보 11(작업111 합성 계약서·실적증명서·인증서 + 제품 보유·세미나·하도급·제안만·무관 설명), 라벨 66(명시 17, 기본 무관 49). 전부 AI 초안이며 골드셋이 아니다.

## 2. 예측 형식 (`rerank-eval-pred-local-0.1`)

`systemId`, `origin`(REAL_API_OUTPUT / SYNTHETIC_HANDMADE / 이후 REAL_MODEL_OUTPUT), `scorer`, `evalSetSha256`, `results[{queryId, status, ranked[{candidateId, rank, rawScore}], firstStage{keptCandidateIds}}]`. rerank-local-0.1 응답은 `predict.from_rerank_response`로 변환한다.

- BM25_ONLY: 기존 `evidence_api.rerank`를 그대로 호출(모델 없음), `returnAllScores=true`.
- BM25 후보+CROSS_ENCODER: `init`이 같은 질의·후보로 `request-CROSS_ENCODER.json`(`directRerankMax=8`, firstStage AUTO)을 만든다. 실행은 공유 CPU lock을 잡는 별도 실행에서 한다(이번 미실행).

## 3. 계산 규칙

- 질의별 Recall@K·MRR(관련=2 기준), nDCG@K(이득 2^rel−1), 관련 후보마다 HIT / BELOW_K / FIRST_STAGE_MISS(1단계 BM25에서 탈락) / NOT_RANKED, 관련 후보보다 위에 오른 혼동 후보(trap).
- 관련(2) 라벨이 없는 질의는 Recall·MRR 없음(0 아님).
- 예측이 없는 질의는 그 시스템에서 빠지고, 시스템 비교는 **모든 시스템이 응답한 질의만**(paired) 쓴다. 예측이 없는 시스템을 0점으로 만들지 않는다.
- 다른 `evalSetSha256`, 자료 밖·중복 후보, 순위 번호 오류, 같은 systemId 중복은 비교를 거부한다.
- 라벨이 전부 사람 검수가 아니면 보고서는 `PRE_REVIEW_REFERENCE`(검수 전 참고). rawScore는 scorer 간 비교·합산하지 않고, 낮은 점수를 자격 미충족·근거 없음으로 바꾸지 않는다.

## 4. 실행 (작업 디렉터리 `ai-lab`)

```
python -m notice_ai.rerank_evaluation.evaluate init --out <새 run>
python -m notice_ai.rerank_evaluation.evaluate score --set <run>/eval-set.json --pred <run>/pred-BM25_ONLY.json [--pred <CE 예측>] --k 5 --out <새 폴더>
python -m notice_ai.rerank_evaluation.evaluate import-review --set <eval-set.json> --sheet <검수한 csv> --out <새 폴더>
python -m unittest discover -s notice_ai/rerank_evaluation/tests -t .
```

검수표(`review-sheet.csv`, UTF-8 BOM)는 질의·후보 원문, 출처, AI 초안과 판단 이유, 빈 `humanRelevance/humanTrap/humanRecognition/humanReason/reviewer/reviewedAt` 칸을 가진다. 다섯 칸이 모두 채워진 행만 HUMAN_REVIEWED로 가져온다.

## 5. BE3 이후

같은 자료로 BE3/LLM 기준선·리랭커 결합 결과를 비교해 품질·비용·지연으로 채택을 정한다. 임계값 산정·점수 합산·최종 추천 비교는 이번 범위가 아니다.
