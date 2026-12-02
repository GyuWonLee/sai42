# 채팅 모듈 (작업186 구현, 프로필 v5)

게시 기준(2026-11-05): backend `2304030` 위 AI MR. 아래 구현 설명은 작업186(backend `8c37629` 기준) 기록이다.
Java 쪽 대화 저장·재인가·SSE(`a509.sai42.conversation`)는 별도 BE MR(챗봇 소비자)에 있으며, 이 AI MR이 먼저 병합돼야 한다.
BE 인증·영속 장부 → 인증된 내부 API → chat 단일 공급자 → BE 재인가/저장 → 버퍼형 SSE로 연결했다.
실제 Luna 합성 시험 2회 완료 및 저장 응답의 현재 엔진 재생을 확인했다. 일반 답변 품질 측정은 아니다.
실 공급자 토큰 스트리밍은 미검증이며 사용하지 않는다. 기본 실호출 비활성, 로컬 실행 스크립트는 DEV_FAKE를 강제한다.
운영 연결에는 환경 변수와 실 서비스 정책을 별도로 주입한다. 로컬 스크립트의 합성 인증/키를 운영에 쓰지 않는다.
아래 SQLite Journal은 개발 참조 시험용이다. 공개 대화의 영속성·예산·멱등은 Java/PostgreSQL이 담당한다.
계약 문서는 BE MR의 `docs/ai/chat-contract.md`·`docs/ai/chat-api-sse-contract.md`다. 당시 실행 기록은 저장소 밖 로컬 작업 기록이며 이 저장소에 포함하지 않는다.

Luna 전용 생성 경계와 격리 SQLite 실행 장부. 공개 사용자 인증 서버가 아니다.
BE가 현재 권한으로 조회한 Evidence만 generate에 전달해야 한다.
sourceContext 원문을 재작성하지 않는다. 이 모듈에서 sourceContext 전체를 전달하는 연결은 아직 없다.

공급자 Responses 응답을 모두 버퍼링하고 JSON/근거/링크/민감값 검사 후 events를 만든다.
이는 공급자 토큰 스트리밍이 아닌 제한 모드다. stream 호환 검증 없음.
GmsProvider는 명시 enabled=True 없이 작동하지 않는다. 승인된 합성 2회 시험은 종료했다. 추가 유료 실행은 별도 범위를 받아야 한다.
기존 저장된 GMS 실험에서 gpt-6-luna 식별자가 확인되었으며 sol fallback은 없다.

Journal은 로컬 SQLite 참조 구현이며 Java DB와 아직 연결되지 않았다.
예산 단위는 입력 UTF-8 바이트 상한 24000 + 출력 토큰 상한 1000의 보수적 예약이다.
실측 가격·운영 예산이 아니다. UNKNOWN은 예약을 유지한다. recover는 단독 시작 시에만 호출한다.
현재 민감값 검사는 명시 패턴에 대한 방어이며 기업 민감필드 정책 전체를 구현한 것으로 보지 않는다.

검증: 필수 CI의 `chat` suite(17개)로 실행한다. `cd ai-lab; python -B -X utf8 ci/run_required.py --strict-env --out <새 절대경로>`
(Python 3.12, `requirements/ci.lock.txt` 환경). 단독 실행은 `cd ai-lab; python -m unittest notice_ai.chat.test_chat notice_ai.chat.test_app -v`.
