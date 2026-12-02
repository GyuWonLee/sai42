# HWP SDK SSH worker

운영 Linux의 기존 HWP 접수 API가 원문을 private 파일큐에 넣고, Windows SDK worker가 기존 SSH 연결로 가져가 HWPX를 회수한다. 새 HTTP listener/공개포트/키/SDK 라이선스 전달이 없다. SDK는 Windows에서 실행되며 클라이언트 운영체제와 무관하다. 해당 Windows 실행 호스트와 기존 SSH 접속이 켜져 있어야 한다. 현재 데스크톱 워커는 전용 Windows 서버와 같은 가용성을 보장하지 않는다.

운영자 JSON 설정 `sdkQueue`에 코드 밖 절대 경로를 지정한다(linux-base 전용, sdk와 동시 설정 불가). 큐는 서비스 사용자 전용0700. `python -m notice_ai.integration_api.sdk_ssh_worker --help`의 기존 SSH key/known_hosts·SDK bin/license/python·ASCII work-root를 Windows에서 지정한다. 원문이나 License를 Git에 넣지 않는다. worker는 공개 요청에서 경로/명령을 받지 않으며 SDK 고정 지문·HWP5 헤더·암호/배포제한 검사를 재사용한다. stop-file 생성으로 순차 종료한다.

worker heartbeat30초 이내에 HWP READY. 없으면 SDK_REMOTE_WORKER_UNAVAILABLE/FAILED로 기술 실패를 구분한다. 큐 선점 토큰·원문/파생물 SHA·SDK 초기화/열기/저장/해제 관측을 검증하며 늦은 완료/취소/시간초과 결과는 게시하지 않는다. original HWP identity와 DERIVED_HWPX 위치·누름틀 경고를 보존한다. 큐는 파싱 프로세스 내부 SDK잠금으로 직렬화되고 다른 형식 파싱은 유지한다.

SDK native 페이지→이미지 PDF 열람 검증은 작업402의 별도 산출물이다. 이 worker의 HWP→HWPX 파싱 지원을 BE 미리보기 자동지원 완료로 해석하지 않는다. BE 업로드 형식 제한도 별도로 해제/시험해야 실제 이용자가 올릴 수 있다.
