# AI 독립 전달본 — 2026-11-05 / 작업197

> 게시 기준(2026-11-05, 작업206): 이 문서는 작업197(`45359ed`) 기록이다. 게시 MR은 backend `2304030` 위에서 AI 변경만 분리했고, 같은 소스로 strict 337=303통과/기존skip34를 재실행했다. 아래 「현재 backend Java에는 chat 진입점 없음」은 당시 기준이며, Java 챗봇·파싱 소비 계약은 별도 BE MR(이 AI MR 선행 병합 필요)로 올린다.

기준 backend `45359ed325591251011ccbfa987c062b6b453d50`. 공통 CI·BE·FE·공통 infra 변경 없음. 작업190의 검증된 AI 199경로를 선별 인수했다. 기존 모델과 chat `gpt-6-luna`, HWP SDK/OCR/sourceContext/sourceQuality는 유지한다. 유료 호출·학습·게시·배포 없음.

## BE3 연결

`POST /internal/v1/rerank`의 기존 요청/응답 계약을 유지한다. `evidence_api.consumer.accept_result`는 선택형 소비 guard다. 네트워크 클라이언트·BE 저장/권한 서비스가 아니다. 호출자는 응답을 소비하기 직전에 현재 기업 접근 권한을 다시 확인하고, 최신 companyId·입력 지문·requestId와 monotonic deadline/now를 넘긴다. 멤버십 검증 자체를 문자열 비교로 대신할 수 없다.

guard는 취소/늦은 응답, 이전 요청 세대, 다른 기업/입력, 다른 scorer, 지문 훼손, 질의·후보 ID 누락/혼합을 거절한다. 오류는 안정된 코드만 남긴다. JCS SHA256은 무결성 검사이며 발신자 인증은 Bearer와 신뢰된 내부 연결의 책임이다. 동기 rerank의 HTTP 연결 해제는 모델 연산 중단 보장이 아니다. 소비자가 결과를 버리고 기한 정책을 적용한다.

`NO_CANDIDATES`는 요청 후보0건이며 근거 없음/자격 미충족 판정이 아니다. 긴 모델 질의의 `FAILED` 및 HTTP 4xx/5xx/timeout은 별도 실패다. 정보 부족·미채택 실적·추천 등급은 BE3 정책으로 남는다. rawScore는 같은 질의·scorer 안의 관련성 정렬이며 확률/심사점수/자격 충족률이 아니다.

## 최신 BE에서 확인한 경계

- `integration/ai/parse/DocumentParseApiClient`는 실제 파싱 submit/status/result 클라이언트다. Spring 자동 bean이 아니며 주소·내부 인증을 호출자가 공급한다. `DocumentProcessVerifier`가 상관 필드/봉투/JCS를 검증한다.
- `notice/parse/NoticeDocumentParseRunner`의 submit/pollDue 및 `DocumentProcessingRunRecorder`는 공고 파싱 연결 코드다. 이번에는 읽기 대조만 했다. 실제 DB·네트워크 실행 성공으로 표시하지 않는다.
- 기업 `DocumentController`/`DocumentQueryService`는 업로드·목록·상세·원본 조회다. 현재 기업 연결 권한 확인은 BE가 소유한다. 업로드·조회만으로 추출/사람 검수 완료가 되지 않는다.
- 현재 backend Java에는 rerank/추천·chat 진입점이 검색되지 않았다. 작업186의 독립 Java 챗봇은 이번 AI ZIP에 포함되지 않는다. 미게시 소스가 있을 수 있으므로 BE3 연결 브랜치·진입점 확인이 필요하다.
- v5 미합의 인증코드·금액범위·완료상태·확인단위는 작업188 인계 그대로 유지한다. AI_DRAFT 자동 반영 금지.

## CI 구분

최신 backend `.gitlab-ci.yml`에는 AI job include가 없다. AI 변경만으로 원격 pipeline이 실행된다고 가정하지 않는다. 공통 pipeline 통합은 별도 범위다. `ai-lab/ci/fixtures/historical-ai-pipeline/`는 작업190의 과거 제안 설정을 보존한 시험 fixture이며 실행 설정이 아니다. 기존 22개 rules 시험은 그 fixture만 명시적으로 읽는다. 추가 시험은 현재 backend CI blob과 backend/dev 테스트 분리 정책을 직접 확인한다.

필수 로컬 시험: Python3.12 고정 pin 환경에서 `cd ai-lab; python -B -X utf8 ci/run_required.py --strict-env --out <새 절대경로>`.
기존 허용 skip34를 유지한다. Windows는 ASCII TEMP/TMP와 자식 프로세스 종료가 가능한 실행 환경이 필요하다. Linux SDK 없는 HWP 제한·OCR 기본 OFF·무거운 파서/모델 없는 strict 환경의 readiness503을 숨기지 않는다.

## 실행과 인계

기존 `integration_api/deployment.py` 및 README의 profile 검증/기동 절차를 사용한다. 인증값은 JSON·명령 인자·로그에 넣지 않고 환경으로 제공한다. dataDir/parserTempDir는 소스 밖의 새 경로, port는 새 사용 가능 포트를 고른다. health/live는 생존, health/ready는 실제 파서/모델 의존성 상태다.

이번 Windows HTTP 검증은 기존 full parser 환경을 읽기 재사용했다. Linux strict 환경에는 HWPX/DOCX 라이브러리와 CE가 없으며 실제 full parser Linux 기동 검증을 대신하지 않는다. 실제 BE·공유 DB·원격 CI·운영·사람 검수·추천 품질은 미완료다.
