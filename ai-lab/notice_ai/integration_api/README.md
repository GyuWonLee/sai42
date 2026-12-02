# integration_api — 로컬 통합 AI API (작업105)

①파싱(작업100)·②후처리·리랭킹(작업101)을 한 앱에 묶고, ③비교(작업102)에서 고른 파서를 반영한 **로컬** 서비스다. BE·GMS·운영 배포와 연결하지 않았다. 기존 `api/`(094)·`parse_api`·`evidence_api` 단독 앱은 그대로 둔다.

## 실행

```powershell
cd ai-lab
# 서버 (127.0.0.1 고정, 기본 8768, 점유 시 빈 포트를 골라 "PORT n" 출력)
.venv-task101-evidence\Scripts\python.exe -m notice_ai.integration_api [--port 8768] [--data-dir DIR] `
    [--parser-python EXE] [--model-dir DIR] [--require-model] [--preload]
# 시험 (파서 환경이 없으면 skip)
.venv-task101-evidence\Scripts\python.exe -m unittest discover -s notice_ai/integration_api/tests -t .
# 실제 HTTP 한 경로 시연 → output/ai-integrated-20261102/runs/<새 run>
.venv-task101-evidence\Scripts\python.exe -m notice_ai.integration_api.harness --out ..\output\ai-integrated-20261102 [--cross-encoder]
# OpenAPI·Schema·예시 내보내기
.venv-task101-evidence\Scripts\python.exe -m notice_ai.integration_api.export --run <run 폴더> --out ..\output\ai-integrated-20261102
```

환경변수: `NOTICE_AI_INTERNAL_TOKEN`(설정 시 `/internal/*` Bearer 필수, 미설정은 로컬 시험 모드), `NOTICE_AI_PARSER_PYTHON`(파서 인터프리터), `NOTICE_AI_PARSER_TEMP_DIR`(선택: 파서에 넘기기 전 원본을 복사할 ASCII 경로. 기본 미사용).

## OCR (선택, 기본 OFF — 작업117)

`NOTICE_AI_OCR_MODE=LOCAL_OPT_IN` + `NOTICE_AI_OCR_PYTHON` + `NOTICE_AI_OCR_MODEL_DIR`를 운영자가 모두 설정할 때만 켜진다(요청으로 켤 수 없음). 켜지면 스캔 의심 PDF 쪽·큰 그림 영역과 PNG/JPEG만 별도 OCR 자식(`ocr/worker.py`, RapidOCR 3.10.0 + ONNX Runtime, 한국어 PP-OCRv5 mobile, `use_cls=false`, 모델 SHA256 확인·다운로드 차단)으로 읽는다. OCR 블록은 `location.source=OCR`·검토 필요 표시를 달고 문서는 최대 PARTIAL이다. 상세·상태·좌표·상한: `docs/ai/ocr.md`.

```powershell
# 모델 없는 시험(가짜 엔진, CI 발견 대상 아님)
python -B -m unittest notice_ai.integration_api.tests.ocr_offline_check
# 실제 OCR 연결(선택): 변수는 tests/ocr_live_check.py 머리말
python -B -m unittest notice_ai.integration_api.tests.ocr_live_check
```

## 환경 전략 (I5)

| 프로세스 | 인터프리터 | 이유 |
|---|---|---|
| API(FastAPI·후처리·BM25·CPU 리랭커) | `.venv-task101-evidence` (수정 없이 사용) | 리랭커가 torch 2.7.1+cpu·transformers 5.19.0으로 실측된 환경 |
| 파서 자식 프로세스(작업 1건당 1개) | `.venv-task102-parser` (수정 없이 사용) | PyMuPDF 1.28.2·lxml 6.1.3(100 환경과 같은 버전)·python-hwpx 6.8.0·Docling 2.140.0(torch 2.15.0) |

- 단일 환경 가능성: `uv pip compile`(설치 없음)로 docling 2.140.0 + torch 2.7.1 + transformers 5.19.0 + python-hwpx + pymupdf + fastapi 조합이 **해석은 된다**(Windows/py3.12, 2026-11-02). 그러나 그 조합으로 Docling·리랭커를 실행 검증한 적이 없어 기본으로 쓰지 않았다. 배포 이미지에서 단일 환경을 원하면 설치·두 경로 재검증이 선행 조건이다.
- 분리의 부수 효과: 취소·하드 타임아웃(180초)·라이브러리 충돌을 자식 프로세스 종료로 처리한다(100은 쪽 경계에서만 멈출 수 있었다).
- 새 환경·패키지 설치 없음. 기존 venv 불변. Docling DOCX는 모델 파일이 필요 없고 102 모델 캐시도 읽지 않는다.

### 파서 자식 프로토콜 (`parser_worker.py`, worker-protocol-1)

- `python -m notice_ai.integration_api.parser_worker probe|parse --job JOB.json --out RESULT.json --parent-pid PID`, cwd=`ai-lab`, `PYTHONPATH=ai-lab`, `HF_HUB_OFFLINE=1`, 토큰 환경변수 제거.
- stdout: JSON 줄만(`progress`·`done`·`error`·`probe`). 결과는 `.tmp`에 쓰고 rename. stderr는 작업 폴더 `parser-stderr.log`(작업 폴더와 함께 삭제, 응답에 넣지 않음).
- stdin은 DEVNULL. 부모 감시는 프로세스 핸들 대기(Windows)/부모 변경(POSIX). **stdin 감시를 쓰면 Windows에서 Docling DOCX 변환이 멈췄다**(180초 kill로 PARSE_FAILED 확인 후 교체).
- 결과: 정상 → ParsedDocument(두 모델로 검증 후 채택) / 하드 타임아웃 → `PARSE_FAILED` + `PARSER_TIMEOUT`(부분 결과 미채택) / 취소 → 자식 kill + CANCELLED / 자식 비정상 종료·검증 실패 → 작업 FAILED `AI_PARSE_FAILED`.
- 작업 파일: `<data>/work/<aiJobId>/{source.bin, parser-job.json, parser-result.json, parser-stderr.log}`. 성공·실패·취소 모두 삭제(100 ParseService 규칙).

## 경로

| 경로 | 방식 | 출처 |
|---|---|---|
| `POST /internal/v1/document-processes` · `GET …/{aiJobId}` · `GET …/{aiJobId}/result` · `POST …/{aiJobId}/cancel` | 비동기(polling) | 100 라우터 재사용(파서만 교체) |
| `POST /internal/v1/structuring/source-projection` | 동기·무상태 | 105 신규(BE가 그대로 재현 가능한 순수 변환) |
| `POST /internal/v1/structuring/postprocess` · `POST /internal/v1/rerank` | 동기 | 101 라우터 재사용. 후처리 결과에 최상위 `validity` 추가(114, evidence-api-0.1.1) |
| `GET /internal/v1/company-extractions/spec` · `POST …/prepare` · `POST …/postprocess` | 동기·무상태 | 111 라우터 재사용(114에서 등록, 모델 이름은 `Company*`로 구분해 기존 OpenAPI 구성요소 이름 보존) |
| `GET /health/live` · `GET /health/ready` | — | 105 통합 |

공통(미들웨어·handler): `/internal/*` Bearer 인증, 본문 상한 30MB(Content-Length·chunked 모두), `X-Request-Id` 수용(형식 검사)·생성·응답 헤더 반영, 두 ApiError 클래스(`notice_ai.api.errors`·`evidence_api.errors`)와 projection 오류를 같은 봉투 `{success:false, error:{code,message,stage,retryable,details}, meta:{requestId, apiVersion}}`로, 422는 필드 경로만(입력·URL 미반영), 500은 예외 이름만. 접근 로그는 method·path·status·ms·requestId만.

`/health/ready`: 파서 자식 probe(형식별 READY/UNAVAILABLE, DOCX는 Docling 변환기 import까지), 작업 스레드, 데이터 폴더, 인증 모드, OCR 모드(`ocr`)와 OCR 엔진 상태(`ocrEngine`, 기본 OFF), Docling PDF OFF, 리랭커 모드. PDF·HWPX 불가·자식 실패면 503 `AI_SERVICE_UNAVAILABLE`, `--require-model`인데 리랭커 불가면 503 `AI_MODEL_NOT_READY`. DOCX만 불가하면 200 + DOCX `UNAVAILABLE`(그 형식 요청은 `UNSUPPORTED_FORMAT/DOCX_PARSER_NOT_READY`). `CROSS_ENCODER` 요청은 모델이 없으면 503이며 BM25로 대체하지 않는다(101 동작 유지). CPU 리랭커는 101의 공통 lock을 쓴다.

수명주기: 시작 시 파서 probe(약 0.5~5초)·선택 모델 preload. 종료 시 새 작업 거절·실행 중 자식 kill·모델 참조 해제. 재시작 시 열린 작업은 FAILED `SERVICE_RESTARTED`(100 규칙), 남은 작업 폴더 삭제, 완료 결과 유지.

## 파서 채택

| 형식 | 경로 | 상태·주의 |
|---|---|---|
| PDF | PyMuPDF(100 `_pdf` 그대로: blockId·위치·text가 ingest와 같음, `pymupdf-blocks-1`) + 쪽 그림 면적·문자 점검 | 큰 그림(쪽 면적 ≥0.3) 쪽은 **부분 읽음**, 작은 그림은 경고. U+FFFD 쪽은 부분 읽음. 제어문자는 text 보존 + 경고 + normalizedText/projection에서 공백 |
| HWPX | python-hwpx 6.8.0 TextExtractor(`python-hwpx-6.8.0-textextractor-1`) | E1·L4의 기존 누락 213·220자 회귀 시험 통과. 셀 row/column/span. 큰 그림(hp:sz/pagePr ≥0.3) 구역은 부분 읽음 |
| DOCX | Docling 2.140.0 DOCX 백엔드만(`docling-2.140.0-docx-1`) | page:null, 문단·표 순번 재연결(불일치는 null+경고). text=`orig`. Word 자동 번호는 `listMarker`(inText:false)에만 |
| PNG/JPEG | 미지원(`OCR_NOT_ENABLED`) | OCR 기본 OFF. 운영자가 켜면 OCR(`IMAGE_OCR_LINE`, 작업117) |
| HWP | 미지원(`LEGACY_HWP_NOT_IN_SERVICE_SCOPE`) | 100과 같음 |
| Docling PDF | 기본 경로 아님 | 102 비교 결과만 보존 |

## 계약 변경표 (parse-local-0.1 기준)

ParsedDocument 공통 필드·이름은 그대로이며 모든 결과가 100의 `ParsedDocument` 모델을 통과한다(시험). 바뀐 점:

| 항목 | 100 | 105 | 호환 |
|---|---|---|---|
| `versions.pipelineVersion` | `parse-api-0.1.0` | `integrated-parse-0.1.0` | 값만 다름 |
| HWPX `parserVersion`·블록 | `hwpx-xml-1`, tail 누락 | `python-hwpx-6.8.0-textextractor-1`, 누락 복원 | blockId 규칙 같음, text·blocksSha·spanKey·parseResultId 새 값 |
| HWPX `location` | section·paragraph·page·table | + `row`·`column`(셀 아니면 null) | 추가 키 |
| `kind` | 전부 TEXT | HWPX 셀·DOCX 셀 `TABLE_CELL`, DOCX `HEADING`/`OTHER` | enum 범위 안 |
| `locationKind` | PDF_BLOCK, HWPX_PARAGRAPH | + `DOCX_PARAGRAPH`, `DOCX_TABLE_CELL` | 새 값 |
| coverage 의미 | 단위는 처리됨 또는 누락 | **읽었지만 불완전한 단위는 processedUnits와 missingUnits 둘 다**(사유 code로 구분) | 상태 계산식 같음(missing 있으면 PARTIAL) |
| 새 사유 code | — | `LARGE_IMAGE_NOT_READ`, `IMAGE_SIZE_UNKNOWN`, `UNRECOVERABLE_CHARACTERS`, `PARSER_TIMEOUT`, `OCR_NOT_ENABLED`(PNG/JPEG; 100은 `OCR_NOT_AVAILABLE`), `DOCX_PARSER_NOT_READY` 의미 변경(파서 없음일 때만) | 문자열 값 추가 |
| 새 경고 | — | `CONTROL_CHARACTERS_IN_TEXT`, `PRIVATE_USE_CHARACTERS`, `SMALL_IMAGES_NOT_READ`, `LIST_MARKER_NOT_IN_TEXT`, `PAGE_NOT_AVAILABLE`, `DOCX_PARAGRAPH_NOT_LINKED`, `CELL_ADDRESS_MISSING` | 추가 |
| `normalizedText` | NFC·폭0 제거·공백 축약 | + 제어문자→공백(`norm-nfc-ws-ctl-2`) | 값 변화(H1 등) |
| `extensions.integration` | 없음 | 형식 있는 namespace(`models.IntegrationExtension`): 표 셀 구조·목록 표식·Docling 참조·블록 문자 문제·coverageDetail(unread/partial)·기준 | 추가(`extensions`는 원래 자유 dict) |
| `extensions.parseApi.ocr` | NOT_ATTEMPTED/OCR_NOT_AVAILABLE | NOT_ATTEMPTED/OCR_NOT_ENABLED + `mode: OFF` + `unitsThatMayNeedOcr` | 키 추가 |
| OCR 선택(117, ON일 때만) | — | `locationKind` `PDF_OCR_LINE`·`IMAGE_OCR_LINE`, 블록 주석 `ocr`, `extensions.integration.ocr`, `parseApi.ocr.units`·`engineVersion`, `versions.ocrEngineVersion`, 사유 `OCR_TEXT_UNVERIFIED`·`OCR_SYMBOLS_ONLY`·`OCR_EMPTY_RESULT`·`OCR_NOT_READY`·`IMAGE_PIXEL_LIMIT_EXCEEDED`·`IMAGE_HEADER_UNREADABLE` | OFF 결과는 변화 없음 |

봉투(`parse-api-result-0.1`)·요청·상태 모델은 그대로다. `parseSchemaMajor`는 0.

## projection·promptUnits (I2·I3)

`projection.project_notice(title, 파싱결과들, noticeVersionId)` = `POST …/source-projection`. 규칙(`source-projection-1`):
1. 문서는 BE가 준 순서, 블록은 문서별 `order`. 봉투면 `resultContentSha256`·`noticeVersionId`, 문서면 100 모델·textSha256·blocksSha256·order 연속·상태/블록 정합을 검사하고 어긋나면 422.
2. manifest: `format`=`extensions.parseApi.format.detected`, `parserVersion`=`versions.parserVersion`, `blockCount`=투영 블록 수, `inputManifestSha256`=`ingest.input_manifest`.
3. 블록 text는 제어문자→공백·strip만(`control-to-space-1`). 바뀌면 textSha256·문서 blocksSha256·spanKey를 투영 블록으로 다시 계산하고 원래 값은 `documents[].rawBlocksSha256`·`textChangedBlockIds`로 남긴다. blockId·location은 바꾸지 않는다.
4. 문서별 `units`(`seg-v2:<문서 blocksSha12>:n`)와 공고 `promptUnits`(`seg-v2:<manifest sha12>:n`, 1단계 요청의 `[n]`)는 다른 것이며 서로 복사하지 않는다. promptUnits는 후처리가 FULL 원문으로 다시 만들고 `nextModelRequest.promptUnits`로 준다.
5. 되돌리기: `relink_evidence(후처리 결과, 파싱결과들)`·`relink_candidates(리랭킹 결과, 파싱결과들)` → 저장 원문 위치(raw text, location, 표 셀, 목록 표식).

BE 입력 조립·보관 계약과 006/022 대응 제안: `output/ai-integrated-20261102/BE_입력조립_006_022_매핑.md`.

## 남은 한계

- 실제 BE·GMS·서명 URL·Java JCS·FE·운영 배포 미연결. 시연의 1·2단계 응답은 기계적 합성이다.
- 그림 면적 기준(0.3)은 102 표본 기준이며 실제 스캔 공고로 검증하지 않았다. 작은 그림·벡터 도형 속 글자는 확인하지 않는다.
- Word 자동 번호 표식은 Docling이 그린 값이며 비10진 형식의 Word 표시와 일치하는지 미확인. 후처리 입력에는 넣지 않는다.
- DOCX 1건마다 자식 프로세스에서 Docling을 다시 import한다(약 4~5초). 상주 워커는 후속.
- Linux 경로·서버 CPU·메모리 미측정. Docling PDF 한글 경로 문제는 이번 기본 경로 밖(후속 환경 검증).
