# BE3 LLM 원장 확장 마이그레이션

2026-11-05, ec 기준. 신규 테이블은 analysis_llm_ledger 1개다.

| 버전 | 내용 |
|---|---|
| V202611052300_03 | 137 문자열 대상·자동 수집 제외·안정 item_id 역추적, UUID 무효화 호출 호환 |
| V202611052301_03 | PLAN/CALL 원장, 101 manifest checksum/채택 참조, 점유·복구·정확 본문·검증·같은 TX 파기 |
| V202611052302_03 | 비활성 역할 설정기와 최종 유효 권한 검사 |

스키마는 Flyway `defaultSchema`(운영 public)이며 1차 파일과 같이 `${flyway:defaultSchema}` 자리표시자를 쓴다(2026-11-05 수정: 격리 스키마 테스트 호환). 각 파일은 Flyway 기본 트랜잭션으로 적용한다. 기존 Flyway 파일은 수정하지 않았다. 버전은 로컬 확인 기준 후속 번호이며 병합 직전 backend 및 열린 MR 최대 버전과 운영 적용 순서를 재확인한다.

## 배포 선행 조건

- 공통 grants/Migrate 검사에 새 원장 제외와 유효 권한 검사를 함께 반영해야 한다. 기존 공통 grants를 그대로 재실행하면 최소 권한이 깨질 수 있다.
- 역할 설정기는 정의만 설치하며 호출하지 않는다. Gateway 등록, 유료 호출, 운영 활성화는 포함하지 않는다.
- 워커·복구·비용 승인 LOGIN 역할과 단계별 바이트 상한을 별도 확정한다. UNKNOWN 자동 유료 재송신은 금지한다.
- 101 최종 게시 전체는 기존 2차 무결성·BE2 B안 객체와 Java 저장소 연결에 의존한다. 이 마이그레이션만으로 게시 기능 완료를 의미하지 않는다.
- 기업 문서 추출은 BE1 소유다. EXTRACTION은 공고/RFP 평가 입력이다.
- source_refs_json에는 053 고정본과 실제 056 근거, 사용 실적/범위 값/문서 식별을 빠짐없이 전달한다. 삭제는 기존 무효화 진입점 내부에서 CALL 차단·파기와 같은 TX로 수행한다.
- PLAN 정규 문자열은 planHash:null 키를 포함한다. Java 정규 문자열의 정확한 UTF-8 SHA를 사용하며 jsonb 재출력으로 대체하지 않는다. 삭제 후 PLAN 메타데이터 보존과 재사용 허용은 별개다.
- 기존 요약 v1·추천 정렬·점수 공개 계약은 변경하지 않는다.

## 검증

Backend_/sai42에서 실행:

    python src/test/db/be3/check_llm_ledger.py --container <전용 PG16 컨테이너> --shared-ref origin/backend --phase1-ref ec

실제 공유/BE3 1차 마이그레이션 뒤 신규 3개 파일을 직접 적용한다. 검증 결과는 src/test/db/be3/last-verification.json에 기록한다. 원문·유료 모델·운영 DB는 사용하지 않는다.
