# BE3 자격 비교 합성 표본 — v5.1 / major3

15개 조건 사례, 26개 합성 기업/기준일별 예상 판정입니다. 유료 모델·운영·DB 호출 없이 실제 AI 후처리로 FINAL을 생성했습니다.

- 한 파일로 읽기: `be3-comparison-fixtures-v51.json`의 `cases[]`.
- 사례별 `predicate_json`, `required_value_json`: BE2 PostprocessResultMapper.walk와 같은 필드 선택을 적용한 합성 저장 매핑입니다. 실제 DB에서 읽은 010 원문은 아닙니다. typed JSON 필드를 그대로 사용하세요.
- `predicate_json_text`, `required_value_json_text`: JSON 직렬화 표현입니다. null 필드는 저장 매핑의 null이며 문자열 "null"이 아닙니다.
- `cases/<id>/final-response.json`: 후처리가 만든 전체 FINAL. 응답을 손으로 수정하거나 지문을 다시 붙이지 않았습니다.
- `postprocess-request.json`: sourceManifest/원문 blocks/합성 stage1·stage2 보관 응답을 포함한 재현 입력입니다.
- `sample-010.json`: 두 저장 필드·원래 FINAL 노드·원문 span·조건 설명·해석 기대값·판정 시나리오.
- `scenarios[].company`는 합성 판정 입력입니다. performanceRecords는 PerformanceRecord 형태, certifications는 CompanyCertification 형태입니다. 전체 운영 company profile의 봉인 자료가 아닙니다.
- `noticeDates`의 시각은 UTC이고 판정 기준 날짜는 Asia/Seoul입니다. 공고일은 originalNoticePublishedAt을 씁니다.
- `expectedInterpretation`은 ComparisonCondition.parse 기준입니다. 인증 OTHER는 해석은 가능하지만 CertificationJudge에서 판정 미지원입니다.
- `scenarios[].expected`는 동봉된 고정 BE3 코드에서 도출한 예상값입니다. Java 판정기를 이 작업에서 실행하지 않았으며 사람 검수 정답도 아닙니다. BE3 실제 대조 결과와 분리해 기록하세요.
- `PERFORMANCE_NOT_MET`은 COMPANY_INFO_REQUIRED입니다. 고정 프로필 실적 부족을 참가 제한으로 바꾸지 않습니다.
- 조건부 공동실적의 JOINT_MEMBER는 현 판정기에서 인정 불명입니다. 조건 문장을 기계적으로 해석해 승인한 것으로 간주하지 않습니다.
- `reviewReasons`는 finalNode에 보존했습니다. 현재 BE2 매핑이 predicate_json에 이 필드를 넣지 않으므로 저장 JSON에 임의 추가하지 않았습니다.
- `lookback.unit=YEAR`는 지원됩니다. 미지원 YEAR 사례는 `comparison.unit=YEAR`입니다.
- 최종 응답은 AI_DRAFT/사람검수 PENDING이며 자동 자격 판정 허용·실제 채택·추천 품질 검증의 증거가 아닙니다.

검증: FINAL 스키마/해시/재생 ID·SHA/저장 필드/원문 span 15개 통과. 관련 기존 회귀 6개 통과. 소스 및 과거 표본 지문 보존. DB 저장·Java 실행·외부 송신·유료 호출 0.

코드 기준과 파일 SHA는 source-manifest.json / manifest.json에 있습니다. 재현 도구는 원본 작업 폴더 기준 경로를 사용하므로 경로와 출력 run을 새 경로로 지정한 뒤 실행해야 합니다. 기존 run을 덮어쓰지 마세요.
