# HWPX·DOCX 파일 → 검증된 PDF: CLI 계약 v1

이 부품은 파일 변환·검증과 변환 중 임시 파일 정리만 담당한다. DB·S3·권한·업로드 후 실행·큐·상태·재시도·원문/변환본 삭제 정책은 BE1(182)의 책임이다. BE2도 같은 파일 계약을 사용할 수 있다. Java 공용 래퍼 추가는 필요하지 않다.

기존 `LocalDocumentPreviewProvider`와 관련 Java 시험 2개는 이 변경에서 수정하지 않는다. BE1이 182에서 S3/DB 방식으로 교체하고 로컬 30분 캐시를 제거한다. 그전에는 운영 preview 기능을 켜지 않는다. HTTP 응답(view.status, view.warning, X-Document-Preview, 409 DOCUMENT_VIEW_NOT_AVAILABLE)은 BE1이 유지한다. 구형 HWP·AI 근거 강조·변환 품질 보증은 범위 밖이다.

## 호출: BE1이 먼저 개발할 수 있는 고정 계약

```text
<python 절대경로> <convert.py 절대경로> --input <원본 절대경로.docx 또는 .hwpx> --output <존재하지 않는 PDF 절대경로>
```

원본은 읽기만 한다. 파일 이름은 형식에 맞는 `.docx`/`.hwpx` 확장자를 사용한다(대소문자 무관). BE1은 S3에서 내려받은 원문과 출력 경로를 작업별 전용 임시 디렉터리에 두고, 실행이 끝난 뒤 성공 코드0인 PDF만 업로드한다. 출력은 같은 파일시스템의 검증 PDF를 원자적으로 hard-link 공개하며 기존 파일은 덮어쓰지 않는다. 따라서 출력 저장소는 로컬 POSIX/NTFS 등 hard-link를 지원해야 한다. S3 마운트에 직접 출력하지 않는다.

- 성공: `stdout`에 JSON 한 줄, exit0, 지정한 PDF가 존재. BE1이 S3 업로드 성공·실패와 무관하게 finally에서 PDF와 자신이 만든 원문 임시 사본을 지운다.
- 실패: `stderr`에 JSON 한 줄, exit2/3/4. 이번 호출이 생성한 출력은 지운다. 입력·이미 있던 출력·다른 호출의 출력은 지우지 않는다. 작업 프로필·로그·중간 파일도 정리한다.
- 외부 변환기의 stdout/stderr 및 예외 원문은 노출하지 않는다. 진단 JSON에는 파일 경로·문서 본문·키가 없다. JSON 키는 `schemaVersion`, `status`, `code`, `exitCode`, `retryable`; 성공은 `pages`도 반환한다.

```json
{"schemaVersion":"document-pdf-converter.v1","status":"SUCCEEDED","code":"OK","exitCode":0,"retryable":false,"pages":9}
```

```json
{"schemaVersion":"document-pdf-converter.v1","status":"FAILED","code":"TIMEOUT","exitCode":3,"retryable":true}
```

## 실패 구분

| 종료 | 안정 코드 | BE1 처리(2026-11-06 합의) |
|---|---|---|
| 0 | OK | PDF 저장 |
| 2 | UNSUPPORTED_FORMAT, INVALID_DOCUMENT, INPUT_SIZE_EXCEEDED, ARCHIVE_LIMIT_EXCEEDED, OUTPUT_SIZE_EXCEEDED, PAGE_LIMIT_EXCEEDED | 즉시 실패 |
| 3 | TIMEOUT, RESOURCE_EXHAUSTED, CONVERTER_FAILURE, INVALID_PDF_OUTPUT, IO_FAILURE, CLEANUP_FAILED, CANCELLED, INTERNAL_FAILURE | 총3회까지 시도. 삭제/취소된 작업은 BE1 상태에 따라 재실행하지 않음 |
| 4 | CONVERTER_NOT_CONFIGURED, ABSOLUTE_PATH_REQUIRED, EXECUTABLE_UNAVAILABLE, PROFILE_UNAVAILABLE, JAVA_UNAVAILABLE, DEPENDENCY_MISSING, OUTPUT_EXISTS, INVALID_ARGUMENT, UNSAFE_CLEANUP_PATH | 횟수 미차감·30분 후 재시도 및 운영 점검 |

`retryable`은 통상 재시도 예산을 쓰는 exit3만 true이다. **exit4도 false지만 영구 문서 실패가 아니다. 종료 코드로 먼저 분기**한다. OUTPUT_EXISTS는 경로 재사용/충돌이므로 새 작업별 경로를 지정해야 한다. 원본 부재 등 I/O 예외는 exit3이다. 알 수 없는 importer 오류와 잘못된 변환 결과를 문서 손상으로 단정하지 않는다. 기존 exit1을 처리하는 BE1 호환 분기는 유지할 수 있으나 이 CLI의 정상 예외 경로는 0/2/3/4이다.

INVALID_DOCUMENT는 빈 파일·깨진 ZIP/CRC·잘못된 필수 구조/XML·암호화 ZIP처럼 입력에서 확인된 오류만 뜻한다. 이는 지원 형식의 모든 유효성/내용을 검증한다는 뜻은 아니다. 알려지지 않은 LO/H2Orestart 오류는 exit3이며 무한 재시도는 BE1에서 막는다.

## 한도·취소·동시성

- 원문/결과 각 50MiB, PDF 최대500쪽. ZIP 입력은 압축 해제 크기 합256MiB·엔트리10,000개 제한.
- LibreOffice 자식 실행120초, 프로세스 트리 RSS 합2GiB. `--timeout-seconds`는 시험 목적으로 120 이하의 양수만 허용한다. 입력 검사·프로필 복사·PDF 검사·정리 시간은 별도이므로 BE1의 외곽150초 제한을 유지한다.
- SIGTERM/SIGINT에는 자식 정리 후 exit3 CANCELLED. 가능하면 정상 종료 신호와 5~10초 정리 시간을 먼저 준다. 150초 최종 강제 종료 때는 **Python 부모만이 아니라 자식 트리 전체를 종료**하고, BE1도 finally에서 작업 임시 디렉터리를 정리한다. SIGKILL/전원 장애 시 변환기가 정리를 보장할 수는 없다.
- CLI 내부에는 큐·상태·전역 직렬화가 없다. 호출마다 다른 프로필/중간 경로를 사용한다. 운영 실행 수는 BE1 worker에서 서버당1건으로 제한하고, 다중 인스턴스 선점·재시도는 DB lease로 제어한다. 같은 출력 경로로 경합하면 한 호출만 성공하고 나머지는 exit4이다.

## 설정과 Docker 이미지

`Dockerfile.document-preview`는 기존 기본 Dockerfile과 분리된 opt-in 이미지이며 Linux amd64 대상으로 검증한다. 베이스 JRE21은 digest 고정, LibreOffice26.8.1.1·H2Orestart0.8.0 배포 파일은 SHA256 확인, PyMuPDF/psutil은 requirements의 버전을 사용한다. 시스템 패키지의 정확한 버전과 최종 이미지 ID도 운영 반영 시 함께 보존한다.

```sh
# 파일 부품만 있는 이미지
docker build --platform linux/amd64 -f Dockerfile.document-preview --target converter -t sai42-pdf-converter:<version> .
# 같은 런타임 안에 현재 backend JAR도 포함한 운영 후보
docker build --platform linux/amd64 -f Dockerfile.document-preview --target backend -t sai42-backend-pdf:<version> .
```

운영 후보 이미지 안의 실제 경로:

```properties
# 182의 S3/DB 처리 경로가 반영된 뒤에만 true로 활성화
sai42.document.preview.enabled=true
sai42.document.preview.python=/opt/preview-venv/bin/python
sai42.document.preview.script=/opt/sai42/document-preview/convert.py
sai42.document.preview.work-dir=/work
```

```text
DOCUMENT_PREVIEW_SOFFICE=/opt/libreoffice26.8/program/soffice
DOCUMENT_PREVIEW_PROFILE_TEMPLATE=/opt/sai42/preview-profile
DOCUMENT_PREVIEW_JAVA_HOME=/opt/java/openjdk
```

이미지는 UID/GID10001, Noto CJK 글꼴, 전용 H2Orestart 등록 프로필을 포함한다. 기본 preview enabled는 false이다. 설치를 포함한 이미지 준비는 AI/인프라 담당(같은 담당)이 수행한다. 이 MR은 운영에 설치·배포하거나 설정을 켜지 않는다. `--check`는 의존성과 실행 파일/프로필 경로의 정적 확인이며 실제 변환 시험을 대체하지 않는다.

backend 단계는 `SAI42_DOCUMENT_PREVIEW_WORK_DIR=/work`를 기본으로 설정한다. `/work`는 UID/GID10001 소유이며 BE1의 원문 사본·변환 결과·중간 파일을 작업별 하위 폴더에 둔다. 읽기 전용 루트로 실행할 때는 `/work`에 쓰기 가능한 볼륨 또는 tmpfs를 반드시 마운트한다. 예: `--read-only --tmpfs /work:rw,nosuid,nodev,size=1g,uid=10001,gid=10001,mode=0700`. 볼륨도 같은 UID/GID 쓰기 권한을 준비한다. tmpfs 사용량은 컨테이너 메모리 예산에 포함되므로 JVM·LibreOffice(변환 자식 RSS 최대2GiB)·임시 파일을 함께 고려해 상한을 정한다. JVM 등이 필요로 하는 `/tmp` 쓰기 공간은 배포 설정에서 별도로 준비한다.

## CI와 실제 시험

```sh
# LO 없는 일반 개발/CI: subprocess를 모의하는 계약 시험, skip 없음
python tools/document-preview/test_convert.py
# 이미지와 같은 의존성에서 계약 시험
docker build -f Dockerfile.document-preview --target contract-tests -t sai42-pdf-contract-tests:<version> .
# Docker 이미지 실제 변환 검증: 필수 조건이 없으면 실패하며 skip하지 않음
python tools/document-preview/smoke_docker.py --image sai42-pdf-converter:<version> --docx <sample.docx> --hwpx <sample.hwpx> --large-hwpx <large.hwpx> --known-failure-hwpx <failure.hwpx> --run-dir <NEW_DIRECTORY>
```

계약 시험에는 Python과 requirements 패키지가 필요하고 LO는 필요 없다. BE1 Java 일반 CI는 가짜 실행기로 0/2/3/4를 시험한다. 실제 변환 시험은 명시적 opt-in일 때만 켜되, **켰다면 Python/패키지/LO/프로필 누락은 skip 대신 실패**시킨다. 운영 이미지 검증에서는 항상 필수로 실행한다. 원문/결과·설치 파일은 Git에 넣지 않는다.

실제 smoke는 네트워크 없음·읽기 전용 root·1 CPU/2GiB에서 성공/실패/시간초과/기존 출력 보존/병렬 프로필 격리/SIGTERM 정리를 확인하고, cgroup peak 메모리와 wall time을 기록한다. 컨테이너를 띄우고 지우는 시간도 포함하므로 운영 p95가 아니다. 변환본의 쪽 나눔·기호·표 차이는 여전히 가능하며 원문 동등성·추천 품질 검증과 구분한다.

공식 설치/CLI 근거: https://help.libreoffice.org/latest/en-GB/text/shared/guide/start_parameters.html · https://github.com/ebandal/H2Orestart
