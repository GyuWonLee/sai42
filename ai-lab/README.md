# 문서 파싱·후처리·리랭킹 내부 API

BE 연동 준비용 로컬 서비스다. 공고/기업 문서를 파싱하고, BE가 보관한 LLM 응답을 후처리하며, 요청에 포함된 기업 근거 후보를 재정렬한다. **실제 BE·GMS 호출·운영 배포·기업 정보 의미 추출·추천 품질 검증은 포함하지 않는다.**

## 실행 환경

Python 3.12 기준 두 환경을 사용한다. API는 FastAPI/CPU 리랭커, 파서는 PyMuPDF/python-hwpx/Docling DOCX를 실행한다. Windows에서 검증했으며 Linux 설치·성능은 아직 검증하지 않았다. 가상환경·모델·원문·run은 Git에 포함하지 않는다.

```powershell
cd ai-lab
py -3.12 -m venv .venv-api
py -3.12 -m venv .venv-parser
# CPU torch는 공식 CPU wheel index에서 먼저 설치
.venv-api\Scripts\python -m pip install torch==2.7.1+cpu --index-url https://download.pytorch.org/whl/cpu
.venv-api\Scripts\python -m pip install -r requirements/api-tests.in
.venv-parser\Scripts\python -m pip install torch==2.15.0+cpu --index-url https://download.pytorch.org/whl/cpu
.venv-parser\Scripts\python -m pip install -r requirements/parser.in -c requirements/parser-tested-constraints.txt
$env:NOTICE_AI_PARSER_PYTHON = (Resolve-Path .venv-parser\Scripts\python.exe).Path
# 토큰은 환경변수 NOTICE_AI_INTERNAL_TOKEN으로 주입. 저장소/명령 기록에 실제 값을 넣지 않는다.
.venv-api\Scripts\python -m notice_ai.integration_api --parser-python $env:NOTICE_AI_PARSER_PYTHON
```

Linux에서는 `python3.12 -m venv`, `bin/python`, 환경변수 `export NOTICE_AI_PARSER_PYTHON=...`를 사용한다. 위 새 환경의 설치 명령은 재현 안내이며 이번 MR에서 새로 설치해 검증한 것은 아니다. 의존성은 기존 Windows 검증 환경의 고정 버전이다. `parser-tested-constraints.txt`에 실험의 선택 패키지도 있지만 `parser.in`을 통한 필요한 의존성만 설치한다. OCR·PDF용 Docling 모델 다운로드는 필요하지 않다.

서버는 `127.0.0.1:8768`에 바인딩한다. 토큰 미설정은 **로컬 시험 모드**다. 내부망 바인딩·컨테이너·BE 접속·운영 인증 설정은 후속이며 배포 완료로 보지 않는다. 상태·결과 파일은 `--data-dir`로 정한 영속 위치에 저장한다(기본은 로컬 output 경로).

## 경로와 기능

- `POST /internal/v1/document-processes`, `GET .../{aiJobId}`, `GET .../{aiJobId}/result`, `POST .../{aiJobId}/cancel`
- `POST /internal/v1/structuring/source-projection`, `POST /internal/v1/structuring/postprocess`
- `POST /internal/v1/rerank`, `/health/live`, `/health/ready`

PDF는 PyMuPDF, HWPX는 python-hwpx, DOCX는 Docling DOCX 경로를 사용한다. OCR·Docling PDF·구형 HWP는 서비스 지원에서 제외한다. 스캔/미처리 쪽·부분 추출·실패·정상 0건을 구분한다. 원문과 정규화문을 분리하고 문서/파서/결과 버전·해시·근거 위치를 보존한다.

공고의 문서별 units와 전체 LLM 입력 promptUnits는 다르다. BE는 source-projection과 후처리의 `nextModelRequest`·정확한 요청 SHA·raw 응답을 보관해야 한다. 자세한 내용은 [BE 계약 제안](../docs/ai/internal-api-contract.md), [OpenAPI](notice_ai/integration_api/openapi.json), [구현 상세](notice_ai/integration_api/README.md)를 따른다. 구현 상세의 작업번호·output 경로는 원래 로컬 검증 기록이며 해당 산출물은 저장소에 없다.

리랭커 기본 비교 경로 `BM25_ONLY`에는 모델이 필요 없다. `CROSS_ENCODER`를 사용할 때만 `BAAI/bge-reranker-v2-m3`, revision `953dc6f6f85a1b2dbfca4c34a2796e7dde08d41e`의 파일을 별도 준비해 `--model-dir`로 지정한다. API는 모델을 자동 다운로드하지 않는다. 점수는 질의 안 관련성 정렬 값이며 자격 충족·공식 점수·확률이 아니다.

## 테스트

```powershell
# 원문·모델 가중치 없이 실행. 파서 환경이 있으면 합성 문서의 subprocess API 경로도 실행한다.
.venv-api\Scripts\python -m unittest discover -s notice_ai/parse_api/tests -t .
.venv-api\Scripts\python -m unittest discover -s notice_ai/evidence_api/tests -t .
.venv-api\Scripts\python -m unittest discover -s notice_ai/integration_api/tests -t .
```

공개 공고·저장 LLM 응답을 사용하는 기존 회귀는 **별도 로컬 표본이 없으면 명시적 skip**이다. 합성 시험은 실제 추출 정확도 평가가 아니다. `test_portable.py`는 저장소 내 생성 코드로 만든 PDF/DOCX와 로컬 파일 서버·실제 파서 자식·manifest·후처리 준비를 검사한다. GPU·GMS·네트워크 모델 다운로드는 하지 않는다.

추가 원문 회귀에는 `ai-lab/data/opportunity_v2/raw/{J2.pdf,H1.pdf,E1.hwpx,L4.hwpx,J1.hwp}`와 기존 로컬 비교 표본이 필요하다. 파일은 업로드하지 않으며 임의 파일명만 맞춰 정답 회귀로 사용하지 않는다. 공개 표본이 없는 CI에서는 skip 수를 성공한 원문 검증 수로 표시하지 않는다.

현 저장소 GitLab CI는 Java backend 변경을 기준으로 동작하며 **이번 AI 경로는 자동 CI 대상이 아니다.** MR의 검증 기록은 로컬 시험이다. AI 전용 CI·실제 BE 연결·운영 배포는 별도 후속이다.
