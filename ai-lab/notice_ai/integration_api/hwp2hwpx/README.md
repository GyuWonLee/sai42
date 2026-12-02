# HWP5 → HWPX 변환기 (리눅스 AI 서버용)

- 용도: 운영 AI 서버(Linux)에서 HWP5를 HWPX로 바꿔 기존 HWPX 파서로 읽는다. 코드는 `notice_ai/integration_api/hwp_oss.py`.
- 처리 순서: Windows SDK 워커가 준비돼 있으면 SDK를 먼저 쓴다(BE가 보여 주는 HWP 원본 미리보기 PDF는 SDK만 만든다).
  워커가 없거나 큐·변환 시간이 초과되면 이 변환기를 쓴다. 변환기도 실패하면 SDK 결과(실패 사유)를 그대로 둔다.
- 라이선스: hwplib·hwpxlib·hwp2hwpx 모두 Apache-2.0(저작권 neolord0). `LICENSE-Apache-2.0.txt`, jar 안 `META-INF/licenses/`.
- 고정 버전: hwplib 1.1.11, hwpxlib 1.0.9(Maven Central SHA-1 확인), hwp2hwpx `62d95b98`(2026-10-26).
- 설치(운영자): `openjdk-17-jre-headless` 설치, `build.sh`(이 폴더)로 만든 jar를 `/opt/sai42-ai/shared/hwp2hwpx/sai42-hwp2hwpx.jar`에 둔다.
  jar SHA-256이 `hwp_oss.JAR_SHA256`과 같을 때만 켜진다. 다른 경로는 `NOTICE_AI_HWP_OSS_JAR`·`NOTICE_AI_HWP_OSS_JAVA`.
- 품질 비교(2026-11-15, 공개 표본 6건, SDK 변환 HWPX와 같은 파서로 비교): 5건은 블록 수·표 셀 수·본문 글자 100% 동일,
  1건(A1)은 hwp2hwpx 변환 오류(`EmptyStackException`, 표 셀 안 필드 끝)로 실패 → SDK로 넘김.
