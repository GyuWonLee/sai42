# BE3 task-match-1.2 인계

- `contract/CONTRACT.md`: 필드·출처/사유·SHA·오류·BE 검증 책임.
- `contract/*.schema.json`: 1.2 요청 스키마.
- `fixtures/`: 출처별 준비/후처리 요청·응답, 예정 GMS 본문 바이트, 거절 표본.
- `source/`: AB312 대비 변경 Python 4파일. `changes.patch`와 같은 내용이다.
- `baseline.json`: AB312 notice_ai 162파일 SHA256. 이 기준에서만 patch를 적용하며 최신 BE/AI 체크아웃에 자동 덮어쓰지 않는다.
- `changes.json`, `SHA256SUMS.json`: 변경 코드 및 인계 파일 지문.
- `validation.json`, `tests.log`: 자체 검증 결과. BE3 PG16·원장/101·실 GMS·운영/품질 검증과 구분한다.

생성/재검증: 프로젝트 루트에서 기존 `ai-lab/.venv-task101-evidence/Scripts/python.exe output/task-evidence-323/run-01/build_and_validate.py` 실행. 스키마 검증기는 기존 parser 가상환경에서 참조하며 설치하지 않는다. 자기 run에 결과를 기록하고 오프라인/TestClient 합성 시험만 수행한다. Windows sandbox의 socketpair 제약이 있으면 해당 로컬 시험에 한해 밖에서 실행한다.

BE3는 첨부 fixture의 synthetic-model을 실제 GMS에 송신하지 않는다. fake 9.6 응답으로 사용하는 표본이다. BE3가 호출하는 AI HTTP와 AI가 준비하는 GMS 요청은 서로 다른 봉투다. model-request.bin은 후자의 예정 바이트다.
