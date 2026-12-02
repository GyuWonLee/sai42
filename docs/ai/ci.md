# AI 전용 CI

backend45359ed3과 게시 기준 `2304030`(2026-11-05 확인)의 공통 CI에는 AI job include가 없다. 이번 전달본은 로컬 필수 시험과 게시 준비까지이며, AI 변경만으로 GitLab job이 실행되지 않는다. 아래 원격 job/rules 설명은 과거 제안의 기록이다. 실제 연결은 별도 공통 CI 작업이 필요하다.

> 현재 상태(2026-11-05, 작업197): Windows3.12.12·새 WSL Linux3.12.14에서 **9 suite, 337=303통과/기존skip34, 실패0**. 소비 guard8개·현행 backend CI 보존1개 추가. 기존 rules22사례는 `ai-lab/ci/fixtures/historical-ai-pipeline`을 명시적으로 읽는 과거 제안 시험이며 현재 원격 pipeline 검증이 아니다. 최신 전달·적용 조건은 [독립 전달본](independent-followup.md)을 따른다. 아래 표의 11-03 수량은 당시 기록이다.

> 상태(2026-11-03): 로컬 Windows/Python 3.12.12 환경에서 재현했다(작업129: backend `fd2fefb` + AI 변경, 8 suite, 257 = 223 통과 / 34 허용 skip. 작업121 `8b67fa5` 기준은 250 = 216 / 34). **실제 GitLab pipeline·runner·Linux 컨테이너에서는 아직 실행하지 않았다.** 아래 「원격 검증 잔여」를 보면 된다.

## 무엇을 검사하나

`ai-lab/ci/run_required.py`가 `ai-lab/ci/required_suites.json`에 적힌 9개 suite를 각각 별도 자식 프로세스로 실행한다. 현재 필수 통과 수량은 parse27/evidence70/integration62/company38/evaluation5/contract10/CI33/OCR41/chat17이며, 아래는 과거257 실행 당시 표다.

| suite | 위치 | 필수(passed 필요) | 허용 skip | 내용 |
|---|---|---|---|---|
| parse_api | `notice_ai/parse_api/tests` | 27 | 2 | 합성 PDF/HWPX 파싱, 해시 불일치·만료 URL·크기 상한, 인증, 결과 불변, 취소/재시작 |
| evidence_api | `notice_ai/evidence_api/tests` | 62 | 2 | 후처리(원문 해시·범위·버전 거절, 트리 AND/OR), BM25, scope 혼합 거절, 모델 미준비 503, 최상위 `validity` 요약(정상·root 누락·NOT 자식 수·요약 INVALID·미실행/실패 구분) |
| integration_api | `notice_ai/integration_api/tests` | 12 | 30 | 패키지 OpenAPI = 생성값, 공통 앱의 기업 추출 경로(왕복·정상0건·부분 입력·인용 불일치·해시/버전/요청 SHA 거절·인증·상한·미들웨어 1개·기존 OpenAPI 구성요소 이름 보존), 공통 앱 경유 `validity`. 나머지 30은 원문·전체 파서 환경이 필요한 선택 회귀 |
| company_extraction | `notice_ai/company_extraction/tests` | 34 | 0 | 기업 문서 후보 추출 합성 시험(값·인용 복원·라벨 문맥·상태·버전/해시 거절, 단독 앱 인증·오류, BE1 ProfileFields v4·v3 수용과 미생성 키) |
| rerank_evaluation | `notice_ai/rerank_evaluation/tests` | 5 | 0 | 리랭커 오프라인 평가 계산기(손계산 지표, 누락 예측, 검수표 왕복, CLI). 모델 추론 없음 |
| ci_contract | `ci/tests/test_contract_integration.py` | 10 | 0 | 실제 `create_app`: 모든 내부 경로(기업 추출 POST 2개 포함) 인증, 오류 봉투, 본문 상한 413, 요청 ID, 파서/HWPX/모델 미준비 503(BM25로 대체하지 않음), **실제 파서 자식 프로세스로 PDF 파싱 → source-projection → 1단계 요청 준비**, 투영 거절 4종 |
| ci_selftest | `ci/tests/test_selftest_*.py` | 32 | 0 | runner 실패 처리, GitLab 규칙 대조, 의존성 잠금 일치, 매니페스트 최신성(OCR suite는 허용 skip 0, 실모델 시험 미등록) |
| integration_ocr_offline | `notice_ai/integration_api/tests/ocr_offline_check.py` | 41 | 0 | OCR 선택 기능(작업117, 기본 OFF)의 모델 없는 시험: OFF 기본·요청으로 못 켬·앱 import 시 OCR 라이브러리 미적재, 설정/모델 해시·엔진 버전·분류기 거부, 좌표 변환, 상한·시간초과·취소·동시 1건, 가짜 엔진을 **실제 자식 프로세스**로 실행, 투영·공고/기업 후처리 `ocrSources` 추적과 OCR 없는 결과 불변. 작업121 등록 |

`ci_contract`는 통합 앱의 인증·503·오류 봉투 시험이 공개 원문 조건(`PUBLIC_OK`)에 묶여 깨끗한 체크아웃에서는 전부 skip되던 부분을 원문 없이 실제 앱으로 다시 검사한다. 파서 자식은 CI 인터프리터 자신이다. 이 인터프리터에는 PyMuPDF는 있지만 python-hwpx·Docling은 없으므로, PDF는 실제 subprocess 경로로 파싱하고 HWPX가 빠진 상태는 readiness 503 `HWPX_PARSER_UNAVAILABLE`로 드러나야 통과한다. 가짜 파서나 가짜 앱으로 바꿔 끼우지 않는다.

### 실패 판정

| 종료 코드 | 의미 |
|---|---|
| 0 | 모든 필수 시험 passed, skip은 모두 허용 목록에 있음 |
| 1 | 시험 실패/오류, 자식 프로세스 비정상 종료·시간 초과, 종료 코드와 결과 불일치 |
| 2 | 필수 시험 미실행/skip, 허용 목록에 없는 skip, suite가 0개 또는 전부 skip |
| 3 | 사전 점검 실패: 고정 패키지 미설치·버전 불일치, 필수 모듈 import 실패, (`--strict-env`) Python 3.12가 아니거나 torch 등 무거운 패키지가 설치됨 |
| 4 | 매니페스트 오류(suite 없음, 필수 목록 비어 있음, skip 사유 없음 등) |

- 패키지가 없어서 시험 모듈이 `SkipTest`를 던지는 경우도 허용 목록에 없으니 exit 2가 된다. 패키지 미설치를 skip으로 넘기지 않는다.
- 결과 파일에는 부모가 만든 nonce가 들어간다. 이전 실행 결과나 미리 만들어 둔 JSON은 인정하지 않는다. 출력 폴더에 있던 `summary.json`·`junit.xml`은 실행을 시작할 때 지운다.
- 새 시험을 추가하면 `ci_selftest`의 매니페스트 시험이 실패한다. `requiredTests` 또는 사유가 있는 `allowedSkips`에 등록해야 한다. runner 자체는 목록에 없는 통과 시험을 실패로 보지 않으며, 분류 누락은 이 매니페스트 시험이 공식 `required_suites.json`을 대조해 잡는다.
- OCR 시험은 실제 OCR 패키지·모델 없이 가짜 엔진으로 돈다. `rapidocr`·`onnxruntime`은 `absentInStrict`에 있어 CI 환경에 설치되면 사전 점검이 실패한다. 실제 엔진 연결 시험 `ocr_live_check.py`는 발견 패턴에 걸리지 않으며 등록하지 않는다(운영자 선택 실행, `docs/ai/ocr.md` 7절).

### skip 해석

허용 skip 34개는 **선택적 표본 회귀**다. 공개 공고 원문(`ai-lab/data/opportunity_v2/raw`), J 저장 LLM 응답, python-hwpx·Docling 전체 파서 환경이 필요하며, 저장소와 CI에는 없다. skip 수를 "원문 검증 성공"으로 세지 않는다. 이 회귀는 원문과 파서 환경이 있는 로컬에서 `ai-lab/README.md`의 명령으로 실행한다.

합성 시험이 통과했다고 해서 실제 문서 추출 정확도나 추천 품질이 검증된 것은 아니다.

## GitLab 규칙

`.gitlab-ci.yml`이 `.gitlab/ci/ai.yml`을 `include:local`로 불러온다. YAML 앵커는 include 파일 경계를 넘지 못하므로 AI 경로 목록을 두 파일에 같은 내용으로 두었다. 두 목록이 같은지는 `ci_selftest`가 검사한다.

AI 경로: `.gitlab-ci.yml`, `.gitlab/ci/ai.yml`, `ai-lab/notice_ai/**/*`, `ai-lab/requirements/**/*`, `ai-lab/ci/**/*`.

- 이벤트는 기존과 같다: backend 대상 MR, backend push, backend/infra 수동(web) 실행. 기능 브랜치 push로는 파이프라인을 만들지 않으므로 MR 파이프라인과 중복되지 않는다.
- Java job(`test_backend`, `package_backend`, `validate_deploy_config`)에 기존 workflow와 같은 `backend_changes` 경로 조건을 붙였다. 기존 workflow가 파이프라인을 만들던 경우에는 같은 job이 실행되고, AI만 바뀐 경우에는 Java job이 생기지 않는다.
- `deploy_backend`의 branch·protected·`SAI42_CD_ENABLED`·이벤트 조건은 그대로 두었다. push에는 `backend_changes` 조건을 추가해, AI만 병합된 backend push에서 배포가 실행되지 않게 했다. 수동 실행 조건은 기존과 같다. AI job은 배포의 needs에 넣지 않았으므로 배포를 막거나 넓히지 않는다.
- 공통 CI 파일 `.gitlab-ci.yml`을 바꾸면 Java 검사(기존과 동일)와 AI 검사가 모두 실행된다. `.gitlab/ci/ai.yml`만 바꾸면 AI 검사만 실행된다.
- AI 문서(`docs/ai/*.md`, `ai-lab/README.md`)만 바꾸면 파이프라인을 만들지 않는다. 이 문서들을 읽는 기계 검사가 없기 때문이다. `ai-lab/notice_ai/` 아래의 README는 경로 규칙상 AI 검사를 실행한다.

| 경우 (fixture) | 파이프라인 | AI | Java test/validate | package | deploy |
|---|---|---|---|---|---|
| AI-only MR (실제 AI 런타임 94파일) | 생성 | 실행 | – | – | – |
| BE-only MR (실제 89aaad3) | 생성 | – | 실행 | 실행 | – |
| AI+BE MR | 생성 | 실행 | 실행 | 실행 | – |
| AI 문서만 MR | 없음 | – | – | – | – |
| 프로젝트 문서만 MR (실제 b77f105) | 없음 | – | – | – | – |
| `.gitlab-ci.yml`만 MR | 생성 | 실행 | 실행 | 실행 | – |
| `.gitlab/ci/ai.yml`만 MR | 생성 | 실행 | – | – | – |
| infra/배포 MR (실제 810c567) | 생성 | 실행(.gitlab-ci.yml 포함) | 실행 | 실행 | – |
| backend push, BE만, protected·CD 켜짐 | 생성 | – | 실행 | 실행 | 실행 |
| backend push, AI만 (AI 런타임 병합) | 생성 | 실행 | – | – | **–** |
| backend push, AI+BE | 생성 | 실행 | 실행 | 실행 | 실행 |
| backend push, CD 꺼짐 / 비보호 ref | 생성 | (AI 변경 시) | 실행 | 실행 | – |
| 수동 web backend, CD 켜짐 | 생성 | 실행 | 실행 | 실행 | 실행 |
| 수동 web infra | 생성 | 실행 | 실행 | 실행 | – |
| 수동 web 기타 브랜치 | 없음 | – | – | – | – |
| 관련 없는 경로 MR (frontend, README) | 없음 | – | – | – | – |
| MR이 열린 기능 브랜치 push | 없음 (MR 파이프라인만) | – | – | – | – |
| dev 대상 MR / infra 브랜치 push | 없음 | – | – | – | – |
| backend 신규 생성 push | 생성 (GitLab 규칙상 changes가 항상 참) | 실행 | 실행 | 실행 | 실행 |

이 표는 `ai-lab/ci/fixtures/events/*.json` 22개의 기대값이며, `ai-lab/ci/gitlab_rules.py check`로 정적 대조한다. 기대값은 사람이 의도에 따라 작성했다. 변경 파일 목록은 실제 backend 병합 커밋의 `git diff --name-only <merge>^1 <merge>` 결과다. 검사기는 기존 설정 스냅샷(`fixtures/baseline-gitlab-ci.yml`, backend `fd2fefb`의 AI 변경 전 설정, git blob `8694217`)도 함께 평가한다. 이전 스냅샷 `84228f0`(8b67fa5)과는 test_backend XML 검사의 `-print -quit`(작업124)만 다르며 rules는 같다. 기존 설정이 파이프라인을 만들던 모든 경우에 Java/패키지/배포 job과 needs가 같아야 통과한다. workflow만 넓힌 설정과 path 조건이 없는 deploy 설정은 실패로 검출되는지 시험한다.

**이 검사기는 GitLab이 아니다.** rules의 일부 문법만 구현했다. 문서화된 동작은 docs.gitlab.com/ci/yaml을 2026-11-02에 확인한 것이다: MR은 대상 브랜치와, branch push는 이전 커밋과 비교하고, push 이벤트가 없거나 새 브랜치이면 changes는 항상 참이다. Ruby `File.fnmatch`(PATHNAME|DOTMATCH|EXTGLOB)를 따르고, 한 rule 안의 키는 AND로 묶이며, 필수 needs가 빠지면 파이프라인 생성이 실패한다. GitLab CI Lint와 실제 MR 파이프라인으로 다시 확인해야 한다.

## 실행 환경

| 항목 | 값 | 근거·확인 상태 |
|---|---|---|
| 이미지 | `eclipse-temurin:21-jdk-jammy@sha256:742daacb…` (Java job과 동일) | runner `allowed_images`가 이 이미지 하나뿐이다(`infra/ci/config.toml.example`, `infra/ci/README.md`). 서버의 실제 config는 이번에 확인하지 않았다. `python:*` 이미지를 쓰려면 runner 허용 목록부터 바꿔야 한다. |
| Python | uv `0.12.5`(GitHub release tarball, sha256 `68a509da…` 검증) → CPython `3.12.12` | 로컬 검증과 같은 버전이다. 실행할 때 GitHub에서 내려받는다(runner 외부망 필요, 미확인). |
| 의존성 | `ai-lab/requirements/ci.lock.txt` (`ci.in`에서 `uv pip compile --universal --generate-hashes`로 생성), `--require-hashes --only-binary=:all:` | fastapi·pydantic·starlette·uvicorn·httpx(2)·psutil·PyMuPDF·lxml·PyYAML. `api.lock.txt`·`api-tests.in`과 버전이 같은지 시험한다. torch·transformers·Docling·python-hwpx·OCR·numpy는 없다. |
| runner | tag `sai42-build`, timeout 15m, `interruptible`, `needs: []` | runner는 동시 1개·2CPU·3GiB(예제 기준)라서 AI job과 Java job은 순서대로 실행된다. |
| cache | key `ai-ci-py3.12.12-uv0.12.5` + `ci.lock.txt` 해시, 경로 `.cache/ai-ci/` (uv tarball·wheel 캐시·CPython) | 모델·원문은 캐시하지 않는다. venv는 `/tmp`에 두어 캐시·artifact에 넣지 않는다. |
| artifact | `ai-ci-report/` (`summary.json`, `junit.xml`, 실패 suite 로그), `reports:junit`, 7일 | 합성 시험 출력만 들어간다. 토큰·원문은 없다. |
| 차단 | `HF_HUB_OFFLINE=1`, `TRANSFORMERS_OFFLINE=1`, `--strict-env`로 무거운 패키지가 있으면 실패 | |

실행 순서: apt로 curl 설치 → uv tarball 체크섬 확인 → CPython 3.12.12 → venv → 해시 고정 설치 → `run_required.py --strict-env` (사전 점검 → suite 8개 → 매니페스트 대조 → 보고서).

## 로컬 재현

```bash
# 새 환경(기존 API/파서 환경은 건드리지 않는다). Windows는 Scripts/python.exe
python3.12 -m venv .venv-ai-ci
.venv-ai-ci/bin/python -m pip install --require-hashes --only-binary=:all: -r ai-lab/requirements/ci.lock.txt
cd ai-lab
../.venv-ai-ci/bin/python -B ci/run_required.py --strict-env --out ../ai-ci-report   # 0이면 통과
../.venv-ai-ci/bin/python -B ci/gitlab_rules.py check                                # 규칙 표 대조
../.venv-ai-ci/bin/python -B ci/gitlab_rules.py eval --event ci/fixtures/events/11_push_backend_ai_only.json
```

`--only <suite>`는 로컬 디버깅용이다. CI는 항상 전체를 실행한다. 잠금을 바꿀 때는 `ci.in`을 고치고 `uv pip compile ai-lab/requirements/ci.in --universal --python-version 3.12 --generate-hashes --no-header -o ai-lab/requirements/ci.lock.txt`를 실행한다.

## 확장

- 새 AI 기능을 공통 앱에 붙이면(작업114의 기업 문서 추출처럼) 그 시험을 `required_suites.json`에 suite로 추가하거나 기존 suite의 `requiredTests`에 등록한다. 모델·원문이 필요한 시험은 `allowedSkips`에 사유를 적는다.
- 새 디렉터리가 `ai-lab/notice_ai/` 밖에 생기면 두 파일의 AI 경로 목록에 함께 추가하고, 이벤트 fixture도 추가한다.
- `ai-lab/.gitignore`는 허용 목록 방식이다. 새 하위 패키지(`notice_ai/<새 패키지>/`, `ci/`)는 `!` 줄이 없으면 Git에 포함되지 않는다.

## 원격 검증 잔여

1. GitLab CI Lint(프로젝트의 Pipeline editor/`ci/lint`)로 `include`·앵커·rules 문법을 확인한다.
2. backend 대상 Draft MR에서 확인할 것: AI-only 변경일 때 `ai_required_checks`만 생기는지, JUnit 탭의 시험 수와 artifact. 기대값(로컬 Windows): OCR suite·기업 v4 시험 포함 257 = 223 passed / 34 skipped(작업129). 기업 v4 시험 7개 등록 전은 250 = 216 / 34(작업121). OCR suite 등록 전 A/B만 게시하면 209 = 175 / 34(작업114).
3. runner: temurin 이미지에서 apt·GitHub(uv·CPython 다운로드) 접속, 15분 이내 완료, 캐시 재사용.
4. BE-only·`.gitlab-ci.yml` 변경 MR에서 Java job 구성이 기존과 같은지, 병합 후 backend push에서 deploy 조건이 그대로인지 확인한다(배포가 꺼져 있으면 `SAI42_CD_ENABLED` 미설정으로 확인).
5. 공통 runner 설정을 바꿀 수 있게 되면 `python:3.12.12-slim` digest를 `allowed_images`에 추가하고 이미지를 바꿀지 결정한다(다운로드 단계가 줄어든다).
