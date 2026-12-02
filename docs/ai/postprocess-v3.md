# postprocess/v3 공존 계약

v3는 `/internal/v1/structuring/postprocess`의 opt-in major3/profile=v5다. 기본 spec은 JSON-mode 입력을 보정한 v4.3/major2/recommendedMajor2다. 기존 v4.2는 명시 조회·진행 시도 재생을 바이트 그대로 지원한다. v4.3은 비교 구조/응답 major를 바꾸지 않고 새 input에 JSON 지시를 추가하는 minor 프로필이다. `GET /internal/v1/structuring/spec?profile=v5`로 별도 확인한다. v2 지원은 BE2 기존 시도 완료·복구/롤백 종료 확인 전 제거하지 않는다.

v3 요청 봉투의 추가·삭제 필드는 없다. major=3, profile=v5, schemaVersion=notice-structure-0.2와 실제 프롬프트 SHA 버전만 달라진다. segmentation=seg-v2, transmission-ko-1.0, be2-009-btrim-1, evaluation-evidence-labels-1과 요청/결과 SHA 산식은 유지한다. PREPARING/FINAL 모두 postprocess/v3를 사용한다.

CONDITION 비교 확장은 `condition_v3.schema.json`과 `certification_v6.json`을 따른다. 7키는 필수이며 null/NOT_SPECIFIED/OTHER를 구분한다. COMPANY_SIZE는 EXISTS 및 규모 3코드, CERTIFICATION은 사전16코드/사전버전을 보존한다. 범위 밖 규모는 subject=OTHER/targetCode=null이며 판정 보류다. 원문에 명시된 금액만 원 정수로 정규화하며 VAT·합산·기간·완료/계약·공동실적을 추정하지 않는다.

모델 입력은 블록ID를 사용한다. 모델 `jointPerformanceCondition.evidenceKeys`의 블록ID는 후처리에서 검증된 노드 근거 키로 변환한다. FINAL은 `{text,evidenceKeys}`를 보존한다. CONDITIONAL의 문장 누락/노드 밖 근거/원문 불일치는 각각 JOINT_PERFORMANCE_CONDITION_MISSING / JOINT_PERFORMANCE_EVIDENCE_INVALID / JOINT_PERFORMANCE_SOURCE_UNVERIFIED다. OTHER로 바꾸거나 오류 노드를 제거하지 않는다. eligibilityTree.status=INVALID/tree=null/rejectedTree 보존, derivedStatuses.ELIGIBILITY_TREE의 동일 validationErrors와 validity·입력 완전성·영역 readiness에 반영한다. E 채택은 보류한다. 비교를 만들지 못한 comparison=null은 기존의 비구조화·검토 필요 경로다.

요약은 앞뒤 공백 제거 후 100자 이내이며 개행 자체는 INVALID 사유가 아니다. 빈 값·100자 초과는 INVALID/text=null. 원문·내용지문은 표시용 공백 정리와 구분한다. humanReview=PENDING, 자동 자격판정 금지는 유지한다.

`python -m notice_ai.evidence_api.export_v3 --out <새 폴더>`는 합성 전체 요청/PREPARING/FINAL·spec/OpenAPI·응답 추가부 스키마·실제 내용SHA를 생성한다. 파일SHA, AI 결과SHA, BE2 봉인SHA는 다르며 BE 저장·봉인 수용시험은 BE2가 수행해야 한다.

전환: AI 공존 배포(기본2/v4.3) → BE2 저장·봉인/BE3 소비 수용 → 신규 시도·자동 승인 중지/기존 major 보존 → BE2 v3 대응 배포 → AI 기본major3 전환 → 인증spec·왕복·BE2 첫 채택 확인 후 재개. 지금 배포는 기본major3 전환을 포함하지 않는다.

OCR 배포 선택은 runtime.json의 `ocr={python:<절대경로>,modelDir:<절대경로>}`로 명시한다. 생략하면 OFF이며 stale 환경을 상속하지 않는다. 기존 고정 모델·라이브러리 SHA/버전·cls=false·자원 제한을 재사용한다. 요청으로 OCR 모드를 바꿀 수 없다.
