# AI 구조화 v2 계약 표본 (AI 11-10, 묶음 329)

- 출처: AI 로컬 고정 후보(AB312 + 공백 보완 329). 합성 입력과 손으로 쓴 모델 응답을 AI 코드로 재생한 것이며 실제 GMS·운영 HTTP 호출 없음.
- 요청에 보이는 전화·주민번호·이메일 형태 값은 탐지 시험용 합성 값이다.
- `normal/`: 준비 → stage1 뒤 → stage2 뒤 FINAL, `stage2-skip/`: 준비 → stage1 선택 0 → FINAL, `whitespace/`: 009 미저장 블록이 섞인 FINAL,
  `rejected/`: stage1 SHA 불일치 422, `legacy-rejected/`: 옛 major 1 생성 422.
- `whitespace-vectors.json`: 근거 저장 기준(be2-009-btrim-1) 12종.
