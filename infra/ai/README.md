# AI 배포

`backend`에 있는 Python 런타임을 별도 AI 서버의 단일 systemd 서비스로 배포한다.
공통 CI는 AI 소스·잠금·시험·배포 구성 변경에 필수 합성 시험을 실행한다.
성공한 job만 추적된 소스 tar를 만들고, 보호된 backend의 push/web 실행에서 배포한다.
AI만 변경하면 Java 패키징/배포를 만들지 않는다. 공통 CI 또는 BE와 함께 바뀌면 기존 BE 검사도 실행한다.
AI 검사가 생성된 파이프라인에서는 BE 배포도 이 검사의 성공을 기다린다.

배포 키는 기존 보호된 `SAI42_DEPLOY_KEY`를 사용한다. BE의 고정 수신기가 AI manifest만
AI 서버의 제한된 배포 수신기로 전달한다. CI에 AI 토큰·서버 개인키를 추가하지 않는다.
전용 SSH 터널은 AI loopback만 전달하며, AI 포트를 인터넷에 직접 열지 않는다.

수신기는 project/branch/component/protected/commit과 산출물 SHA256, 크기, 파일 경로를 검사한다.
릴리스별 소스를 보존하고, 같은 lock이면 기존 가상환경을 재사용한다. lock 변경은 새 환경에 설치한다.
필수 시험과 실제 합성 PDF/DOCX/HWPX 파서 시험을 서비스 계정으로 실행한 뒤 current를 교체한다.
상태 확인 실패 시 이전 current로 복구한다. 토큰·런타임 설정·모델·작업 자료는 배포하지 않는다.

서버 고정 파일: `/usr/local/libexec/sai42-ai-receive`, `/etc/systemd/system/sai42-ai.service`.
운영 설정: `/etc/sai42-ai/runtime.json`(root:서비스그룹 0640), `runtime.env`(root 0600).
설정 디렉터리는 root:서비스그룹 0750이다. EnvironmentFile은 systemd가 읽어 주입한다.
새 서버 초기 설치는 CI가 계정·권한을 자동 생성하지 않으며 운영자가 명시적으로 설치한다.

초기 범위는 파싱·인증·계약 응답이다. 실유료 호출·OCR·교차인코더 모델은 별도 준비와 검증이 필요하다.
HWP는 Linux 기본 프로필에서 미지원이다. 모델 미설치는 리랭커 준비 완료로 표시하지 않는다.
신규 보안 계약(작업312)과 BE 소비 변경은 이 CI/CD 변경에 섞지 않는다.

복구: 배포 result.json의 previous 릴리스를 current에 원자적으로 연결한 뒤 `systemctl restart sai42-ai`.
토큰이나 데이터 삭제 없이 `/health/ready` 200/UP와 내부 API의 미인증 401을 확인한다.
