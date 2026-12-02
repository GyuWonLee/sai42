# 문서 파싱 API (로컬, parse-local-0.1)

작업100. PDF·HWPX를 받아 기존 CPU 파서로 원문 블록·위치·처리 범위·seg-v2 구간을 돌려주는 비동기 API. **로컬 구현이며 BE·팀 합의 전.** OCR·의미 추출·LLM 호출·채택은 하지 않는다. 기존 공고 구조화 서버(`notice_ai.api`)와 별개 앱·저장소다.

## 실행

```powershell
cd ai-lab
.venv-notice-api\Scripts\python -m notice_ai.parse_api            # 127.0.0.1:8766 고정 바인딩
.venv-notice-api\Scripts\python -m notice_ai.parse_api --port 8770 --data-dir <폴더>
```

- 환경: 기존 `.venv-notice-api`를 수정 없이 사용(fastapi 0.162.0, pydantic 2.14.2, uvicorn 0.54.0, pymupdf 1.28.2, lxml 6.1.3 — `api/requirements-api.lock.txt`). 새 패키지 없음.
- 기본 데이터 폴더: `output/ai-parse-api-20261102/runs/server-default/` (`jobs.sqlite`, `results/`, `work/`).
- 인증: `NOTICE_AI_INTERNAL_TOKEN`이 있으면 `Authorization: Bearer <값>` 필수. 없으면 로컬 시험 모드(운영 인증 아님).

## 경로

| 경로 | 응답 |
|---|---|
| `POST /internal/v1/document-processes` | 202 `Accepted`(`requestDisposition` CREATED/EXISTING_JOB). 413 FILE_TOO_LARGE(신고 크기), 409 IDEMPOTENCY_KEY_REUSED·STALE_PROCESSING_ATTEMPT, 422 VALIDATION_ERROR·PARSE_SCHEMA_UNSUPPORTED |
| `GET .../{aiJobId}` | 상태. `status` QUEUED/PROCESSING/SUCCEEDED/FAILED/CANCELLED, `stage` DOWNLOADING/VALIDATING/PARSING/SEGMENTING/WRITING_RESULT, `progress`(참고값) |
| `GET .../{aiJobId}/result` | SUCCEEDED 뒤 저장 바이트 그대로. 409 AI_JOB_NOT_COMPLETED / AI_RESULT_NOT_AVAILABLE, 410 RESULT_EXPIRED |
| `POST .../{aiJobId}/cancel` | 상태. QUEUED는 즉시 CANCELLED, PROCESSING은 다음 쪽·단계 경계에서 중단 |
| `GET /health/live`, `/health/ready` | ready는 파서 import·데이터 폴더 쓰기·작업 스레드 확인 |

OpenAPI: `openapi.json`(이 폴더, 시험이 앱과 같은지 확인). 예시·JSON Schema: `output/ai-parse-api-20261102/`.

## 결과 구조

- 봉투(`ParseResultEnvelope`): 상관 필드·`file`(검증 해시·크기·신고/감지 형식)·`parseIdentitySha256`·`parsedDocument`·`resultContentSha256`(JCS, `envelope.content_sha256` 재사용).
- `parsedDocument`: 공통 계약 필드 그대로. 추가 값은 `extensions.parseApi`(형식, 쪽/구역별 처리 기록 `processingUnits`, `segmentation`(중복 쪽·제외 블록·별칭·전체 대응), `scan`, `ocr`, `error`, `locationSpec`).
- 블록 `text`는 기존 파서 출력(앞뒤 공백 제거) 그대로, `normalizedText`(NFC·폭 0 문자 제거·공백 축약)는 별도.
- 처리 단위 표기: PDF `page:N`, HWPX `section:Contents/sectionN.xml`, 파일 전체 `file`.

## 상태 판정

| 상황 | documentStatus | coverage |
|---|---|---|
| 모든 쪽에서 텍스트(또는 내용 객체 없는 빈 쪽) | PARSED | COMPLETE |
| 일부 쪽이 이미지만(스캔 의심)·벡터만·쪽 오류·쪽 상한·시간 예산 초과 | PARTIAL | PARTIAL, 쪽과 사유 명시 |
| 텍스트 블록 0 | NO_TEXT | 사유에 따라 NOT_PROCESSED/COMPLETE |
| 신고 형식≠내용, DOCX(파서 미준비), PNG/JPEG(OCR 없음), 구형 HWP(서비스 범위 밖) | UNSUPPORTED_FORMAT | NOT_PROCESSED |
| 열 수 없음·손상·암호화·0쪽 PDF·HWPX 구역 없음 | PARSE_FAILED | NOT_PROCESSED |

다운로드 단계 실패(SIGNED_URL_EXPIRED·DOWNLOAD_FAILED·FILE_TOO_LARGE·HASH_MISMATCH)는 결과 없는 작업 FAILED다.

## 시험

```powershell
.venv-notice-api\Scripts\python -m unittest discover -s notice_ai/parse_api/tests -t .
.venv-notice-api\Scripts\python -m notice_ai.parse_api.e2e_http --run-dir ..\output\ai-parse-api-20261102\runs\<새ID>
.venv-notice-api\Scripts\python -m notice_ai.parse_api.export_contract --out ..\output\ai-parse-api-20261102 --from-run <e2e run>
```

로컬 정책값(미합의)은 `policy.py`: 파일 20MB, PDF 500쪽, 문서당 시간 예산 120초(쪽 사이에서만 확인 — 한 쪽 추출·HWPX 한 번의 파싱 호출은 중간에 끊지 못함), 결과 보관 7일, 동시 처리 1.
