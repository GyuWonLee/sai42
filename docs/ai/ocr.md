# OCR 선택 기능 (작업117, 기본 OFF)

로컬 연결 구현이다. 운영 도입·품질 채택·사람 검수가 아니다. 엔진 근거는 작업108(제한된 합성·변환 표본에서 조건부 사용 후보)이며 이 작업에서 정확도를 새로 측정하지 않았다.

## 1. 켜는 방법 (운영자만)

| 변수 | 값 | 없을 때 |
|---|---|---|
| `NOTICE_AI_OCR_MODE` | `LOCAL_OPT_IN` (그 밖의 값은 OFF로 취급, `OCR_MODE_INVALID`) | OFF |
| `NOTICE_AI_OCR_PYTHON` | OCR 환경 python (로컬: 108 venv `ai-lab/.venv-task108-ocr`를 수정 없이 재사용) | `OCR_PYTHON_NOT_SET` |
| `NOTICE_AI_OCR_MODEL_DIR` | 아래 두 ONNX 파일이 있는 폴더 (로컬: `output/paddle-ocr-retry-results-20261102/models/rapidocr`) | `OCR_MODEL_DIR_NOT_SET` |

- 요청 본문에는 OCR 필드가 없고 모든 요청 모델이 `extra=forbid`라 클라이언트가 켤 수 없다(시험).
- OFF이면 파싱 경로는 기존 파서 자식 그대로이며 OCR 모듈은 표준 라이브러리만 import한다. OCR 라이브러리가 없어도 앱이 시작한다(시험: 앱 import 후 rapidocr·onnxruntime·cv2 미적재).
- ON인데 사용할 수 없으면(모델 없음·SHA256 불일치·python 없음·엔진 버전 불일치·분류기 적재) `/health/ready`의 `parsing.ocrEngine.state=UNAVAILABLE`과 사유를 보이고, 문서는 아래 3절처럼 처리 불가로 기록한다. 모델은 내려받지 않는다.

## 2. 엔진·모델·환경

| 항목 | 값 |
|---|---|
| 엔진 | RapidOCR 3.10.0 + ONNX Runtime 1.31.1 (probe에서 버전 불일치면 사용 불가) |
| det | `ch_PP-OCRv5_det_mobile.onnx` SHA256 `4d97c44a20d30a81aad087d6a396b08f786c4635742afc391f6621f5c6ae78ae` |
| rec | `korean_PP-OCRv5_rec_mobile.onnx` SHA256 `cd6e2ea50f6943ca7271eb8c56a877a5a90720b7047fe9c41a2e541a25773c9b` (사전 내장) |
| 방향 분류기 | `Global.use_cls=false` + 호출마다 `use_cls=False`. probe·실행 후 `clsLoaded=false` 확인(true면 사용 불가) |
| 다운로드 차단 | 자식에서 socket connect·getaddrinfo 거부, RapidOCR `DownloadFile.run` 거부, 모델은 경로 지정 + 부모·자식 양쪽 SHA256 확인 |
| 의존성 | 배포 최소: `ai-lab/requirements/ocr.in`(직접 6개). 시험한 환경 그대로: `ocr.tested-lock.txt`(108 venv 28개, 해시 없음). 그중 pytest·iniconfig·pluggy·pygments·psutil·lxml은 108 실험용이며 줄인 집합은 설치·시험하지 않았다 |

API 환경(api.lock)·파서 환경(102)·CI 환경(ci.lock)에는 아무것도 추가하지 않았다.

## 3. 대상과 결과

| 입력 | OCR 여부 | 결과 |
|---|---|---|
| 텍스트 PDF(`unitsThatMayNeedOcr` 없음) | 안 함 | 파서 결과 그대로, `ocr.reason=NO_UNITS_NEED_OCR` |
| 스캔 의심 쪽(`SCAN_OR_IMAGE_SUSPECTED`) | 쪽 전체 200dpi | `PDF_OCR_LINE` 블록 추가 |
| 텍스트 + 큰 그림 쪽(`LARGE_IMAGE_NOT_READ`) | 쪽 면적 5% 이상 그림 영역만 | 중심이 텍스트층 블록 안인 줄은 버림(`droppedOverlap`에 원문·bbox 기록) |
| `IMAGE_SIZE_UNKNOWN` 쪽 | 안 함 | `NOT_PROCESSED`/`OCR_REGION_UNKNOWN` |
| PNG/JPEG(내용 시그니처 = 신고 형식) | 헤더로 픽셀 수 확인 후 전체 | `IMAGE_OCR_LINE` 블록, `parserVersion=ocr-adapter-0.1.0`, `textSource=IMAGE_OCR` |
| PNG/JPEG, OCR OFF | — | 기존과 같음: `UNSUPPORTED_FORMAT`/`OCR_NOT_ENABLED` |
| PNG/JPEG, ON이나 사용 불가 | — | `UNSUPPORTED_FORMAT`/`OCR_NOT_READY` (+ `ocr.detail.probeReason`) |
| PNG/JPEG, 헤더 손상·픽셀 상한 초과 | 디코딩 전 거절 | `PARSE_FAILED`/`IMAGE_HEADER_UNREADABLE`·`IMAGE_PIXEL_LIMIT_EXCEEDED` |

텍스트층 블록의 blockId·location·text는 바뀌지 않는다(시험). OCR 블록은 해당 쪽 텍스트층 블록 뒤에 놓고 blocksSha256·spanKey·units를 같은 빌더로 다시 계산한다.

### 상태 구분 (`extensions.parseApi.ocr`)

- `status`: `SUCCEEDED`(대상 단위 모두 OCR 실행 완료; 빈 결과 포함) / `PARTIAL`(일부 단위 실패·상한·시간초과) / `FAILED`(실행 단위 없음, 사유 `OCR_TIMEOUT`·자식 오류 등) / `NOT_ATTEMPTED`(`OCR_NOT_ENABLED`·`NO_UNITS_NEED_OCR`·`OCR_NOT_READY`).
- 단위 `outcome`: `TEXT` / `SYMBOLS_ONLY`(글자·숫자 없이 기호만 — 사진 오인식 가능, 블록은 지우지 않고 남김) / `EMPTY` / `FAILED` / `NOT_PROCESSED`(`OCR_PAGE_LIMIT_EXCEEDED`·`OCR_TIME_BUDGET_EXCEEDED`·`OCR_REGION_UNKNOWN`).
- engineScore(엔진 confidence)는 블록 주석에만 두며 성공·완독·coverage·자격 판정에 쓰지 않는다.

### coverage

- `TEXT` 단위: 원래 사유(`SCAN_OR_IMAGE_SUSPECTED`/`LARGE_IMAGE_NOT_READ`)를 `OCR_TEXT_UNVERIFIED`(partial)로 바꾼다. **missingUnits에 남으므로 문서는 최대 PARTIAL**이다. 전부 스캔인 PDF는 NO_TEXT → PARTIAL.
- `SYMBOLS_ONLY`·`EMPTY`·실패·미처리 단위는 원래 사유를 유지한다(+`OCR_SYMBOLS_ONLY` partial).
- OCR 실행 성공만으로 PARTIAL을 COMPLETE로 올리지 않는다. 006/022 저장·채택 정책은 바꾸지 않았다.

## 4. 출처·좌표·검토 필요

- 블록: `kind=TEXT`, `locationKind` `PDF_OCR_LINE`/`IMAGE_OCR_LINE`, `location = {page, line, bbox, bboxUnit, origin: TOP_LEFT, source: OCR}`. location은 blocksSha256에 들어가므로 투영·후처리 근거(`evidence[].location`)·기업 근거(`fields[].evidence.location`)까지 그대로 간다.
- 좌표: PDF는 회전 전 쪽의 pt(텍스트층 `PDF_BLOCK`과 같은 좌표계). 렌더 px ÷ zoom(=dpi/72, 상한 초과 시 축소) + 영역 원점 → 쪽 derotation 행렬. 이미지는 디코딩된 픽셀(EXIF 방향 미적용, 값이 1이 아니면 경고). 렌더 px bbox는 주석 `bboxPx`.
- 블록 주석 `extensions.integration.blocks[id].ocr = {unit, region, engineScore, bboxPx, reviewRequired: true, reviewReasons}`.
- 검토 사유(`ocr-review-rules-0.1`, 원문 패턴, 치환·삭제·확정 없음): `OCR_TEXT_UNVERIFIED`(항상), `AMOUNT`, `CURRENCY_W_UNCERTAIN`(숫자 옆 `W` — 108에서 `₩`가 `W`로 나옴, 자동 치환 안 함), `PERCENT`, `DATE_OR_PERIOD`, `CERTIFICATE_OR_ID_NUMBER`, `NEGATION`, `SYMBOLS_ONLY`.
- `versions.ocrEngineVersion` = `rapidocr-3.10.0/onnxruntime-1.31.1/det:<sha12>/rec:<sha12>/cls:off/cfg:<sha12>/ocr-adapter-0.1.0` → `parseIdentitySha256`에 들어간다. 엔진·모델·설정 상세는 `extensions.integration.ocr.engine`.

### 하류 추적 (입력에 OCR 블록이 있을 때만 추가되는 키)

| 위치 | 키 | 내용 |
|---|---|---|
| source-projection | `documents[].ocr` | OCR 블록 id → 검토 사유, 파싱 OCR 상태, 엔진 버전 |
| 공고 후처리(prepare 포함) | `ocrSources` | `inputBlocks`, OCR 블록에서 만든 `evidence` 키, 그 키를 쓰는 결과 위치 `referencedBy`(items·eligibilityTree·평가·제출서류 등 경로), 근거로 안 쓰인 OCR 블록 |
| 기업 prepare/후처리 | `ocrSources` | 모델 입력에 보낸/잘린 OCR 블록, 근거 블록이 OCR인 후보 필드 경로 |
| `relink_evidence` | 위치의 `ocr` | 블록 주석 |

이 키는 **가리키는 목록**이다. 값 거절·하향·자동 채택 차단을 구현하지 않았고, 후보 상태·item 상태·`resultContentSha256` 계산 규칙은 그대로다. OCR 블록이 없는 입력의 결과는 키·해시가 이전과 같다. 그래서 `evidence-api-0.1.1`·`company-extraction-api-0.1.0`·`source-projection-1`·`integration-ext-0.1`·`integrated-parse-0.1.0`을 올리지 않았다(계약 문서 8절의 "같은 입력의 결과가 바뀔 때만 버전을 올린다" 규칙). 작업121에서 114 코드와 최종 코드로 같은 합성 입력(공고 후처리 3단계·투영·기업 4문서 prepare/후처리)을 실행해 결과 해시가 모두 같음을 확인했다. OCR을 켠 결과는 `versions.ocrEngineVersion`이 `parseIdentitySha256`에 들어가 OFF 결과와 구별된다. 신규 `locationKind` 값·`textSource=IMAGE_OCR`·`ocrSources`를 BE가 모르는 값으로 거부하는지는 BE 구현이 없어 확인하지 못했다(아래 8절). 모델 프롬프트는 OCR 여부를 알리지 않는다(요청 해시 불변).

미연결: GMS 모델 출력이 OCR 원문을 근거 없이 바꿔 쓴 값, 자격 트리 조건 문장 자체의 OCR 의존, BE 저장·사용자 확인 화면 표시, 006/022 매핑.

## 5. 자원 상한 (로컬 잠정값, `integration_api/policy.py`)

동시 OCR 자식 1개(세마포어, 대기 최대 600초 후 `OCR_BUSY`) · ONNX intra 2 / inter 1 스레드, OpenMP·BLAS·OpenCV 1 · 문서당 OCR 쪽 20 · 렌더 2,000만 px(초과 시 축소) · 이미지 4,000만 px(헤더 확인 후 거절, Pillow 자체 한도도 같은 값) · 자식 안 시간 예산 240초(쪽 사이 확인) · 강제 종료 300초(끝난 쪽 파일은 유지 → 부분 결과) · probe 120초. 서버 용량 측정값이 아니다.

## 6. 자식 프로세스 (`ocr/worker.py`, ocr-worker-protocol-1)

stdout 원래 fd를 복제해 프로토콜 전용으로 쓰고 fd 1(및 Windows 표준 출력 핸들)은 stderr로 돌린 뒤 라이브러리를 import한다(시험: 라이브러리가 fd 1에 위조 `done`을 써도 무시). 쪽마다 `page-NNNN.json`을 tmp→rename으로 쓴다. 취소·시간초과·종료 시 부모가 kill하고 작업 폴더(작업 JSON·쪽 파일·stderr 로그)를 지운다. `--parent-pid`로 부모가 사라지면 종료(exit 3). 자식 환경: 부모 환경에서 내부 인증 토큰(`NOTICE_AI_INTERNAL_TOKEN`)과 프록시 변수를 지우고 `NO_PROXY=*`, `PYTHONPATH=<ai-lab>`, `PYTHONDONTWRITEBYTECODE=1`, OpenMP·BLAS 스레드 1, `CV_IO_MAX_IMAGE_PIXELS`=이미지 상한을 넣는다(`ocr/runner.py _env`). 진행은 작업 상태 `stage=PARSING`, `progress={step: OCR, pagesDone, pagesTotal}`(Stage enum은 바꾸지 않음).

## 7. 시험

- 모델 없는 시험: `python -B -m unittest notice_ai.integration_api.tests.ocr_offline_check` (41개, 가짜 엔진을 실제 자식 프로세스에서 실행). 필수 CI suite `integration_ocr_offline`(pattern `ocr_offline_check.py`, 필수 41·허용 skip 0)로 등록됐다(작업121, `docs/ai/ci.md`). CI 환경에는 OCR 패키지·모델이 없고 있으면 사전 점검이 실패한다.
- 실제 OCR 연결(선택): `ocr_live_check.py` 머리말의 변수 설정 후 실행. 합성 표본 S08·S09·S10(102 manifest 지문 확인)으로 기계적 경로만 확인하며 품질을 판단하지 않는다. CI 발견 대상이 아니며 필수 CI에 넣지 않는다.

## 8. 소비자 호환 (BE 확인 필요)

- OpenAPI에서 `Block.locationKind`·`CompanyEvidence.locationKind`는 열거형이 없는 문자열, `location`은 열린 객체다. 따라서 OpenAPI 계약상 `PDF_OCR_LINE`·`IMAGE_OCR_LINE`은 새 값 추가이며 기존 component 이름·경로는 바뀌지 않았다(작업121 재생성 비교). 파싱 결과 JSON Schema(`IntegrationExtension.textSource`)에는 열거값 `IMAGE_OCR`가 추가됐다.
- `ocrSources`는 공고 후처리(타입 없는 응답)와 기업 결과 `CompanyPostprocessResult`(nullable 선택 필드)에 OCR 블록이 있을 때만 나온다.
- OCR이 OFF면 이 값들은 나오지 않는다. 다만 `/health/ready`에는 OFF에서도 `parsing.ocrEngine`(state `OFF`) 키가 추가됐다.
- backend `8b67fa5`에는 이 필드를 읽는 코드가 없다. BE가 알 수 없는 열거값·키를 거부하는 방식으로 구현하면 OCR ON 결과에서 실패할 수 있으므로, OCR을 켜기 전에 BE에서 알 수 없는 `locationKind`·`textSource` 값과 추가 키 처리를 확인한다. `ocrSources`는 추적 정보이며 AI가 저장·채택을 막는 기능이 아니다.
