# 공고 후처리 파생 상태와 S2 소비 — 2026-11-11

이 문서는 AI 응답 계약이다. S2 생성·채택·품질 승인 결정은 BE가 한다. 검색 점수·공식 심사점수·사람 검수와 구분한다.

## 기준

- backend `488bda13`의 공고 경로는 major0만 포함한다. BE2가 소비할 major2/profile v4.2/postprocess/v2 및 `be2-009-btrim-1`은 기존 작업329의 미게시 준비본이다. 이 패치가 v2 전체를 backend에 통합하지 않는다.
- 소비 기준은 `537d0ab3`의 ReviewAggregationAutoRule이다. 미지원 파생 상태에 대한 BE 허용값 검사는 별도 보완을 권장한다. AI의 방어가 옛 AI 응답이나 외부에서 변형된 응답까지 보장하지 않는다.
- 상태 허용값의 코드 기준은 `notice_ai/evidence_api/derived_contract.py`다. v2 준비본의 `GET /internal/v1/structuring/spec`은 `derivedStatuses`에 같은 내용을 노출한다. spec의 `derived-statuses/v1`은 규칙 설명 이름이며 result versions 필드에 추가하지 않는다.

## 파생 결과의 status 허용값

| 결과 | 허용값 |
|---|---|
| ELIGIBILITY_TREE | REVIEW_REQUIRED, INVALID, NOT_REQUESTED, NOT_FOUND_IN_DOCUMENT, NOT_EXECUTED, FAILED |
| SUMMARY | AI_DRAFT, INVALID, NOT_GENERATED, NOT_EXECUTED, FAILED |
| EVALUATION_POINTS | PARSED, POINTS_NOT_PARSED, NOT_REQUESTED, NOT_FOUND_IN_DOCUMENT, NOT_EXECUTED, PARTIAL, FAILED |

`NOT_FOUND_IN_DOCUMENT`는 파생 결과의 기존 표기다. `areas`의 정상 0건은 `NOT_FOUND_IN_PROCESSED_INPUT`이다. 두 필드의 표기를 임의로 바꾸지 않는다.

미지원 status·필수 파생 결과 누락·잘못된 형식·모르는 결과 이름은 `validity.status=HAS_INVALID_PARTS`이고 `invalidParts`에 계약 오류를 남긴다. 원래 `derivedStatuses`는 보존한다. 이는 AI가 자격 트리 자체의 내용 오류를 새로 판정했다는 뜻이 아니라, 응답 상태 계약이 유효하지 않다는 뜻이다. 오류는 DERIVED_STATUS_UNSUPPORTED / DERIVED_PART_UNSUPPORTED / DERIVED_STATUSES_INVALID로 구분한다.

기존 INVALID는 기존 validationErrors/reason을 유지한다. NOT_EXECUTED·FAILED는 `notValidatedParts`에 남고 INVALID로 바꾸지 않는다. NOT_GENERATED·정상 0건·NOT_REQUESTED도 그대로 유지한다. 모든 허용값이 채택 가능하다는 뜻은 아니다.

## BE2 S2 소비 대조

| AI 신호 | BE 소비 |
|---|---|
| validity가 NO_INVALID_PARTS 아님 | 모든 영역 STRUCTURE_INVALID |
| unassignedValidationErrors 존재 | 모든 영역 보류 |
| 영역 inputReadiness READY 아님 | 해당 영역 INPUT_NOT_READY |
| possibleOmissions 존재 | 해당 영역 POSSIBLE_OMISSIONS |
| localSectionCheck / omissionHintCheck 미실행 | 해당 영역 CHECK_NOT_EXECUTED |
| 파생 INVALID / FAILED / NOT_EXECUTED | 대응 영역 차단 |
| 자격 파생 validationErrors 존재 | ELIGIBILITY 차단 |
| POINTS_NOT_PARSED / unparsedRanges 존재 | EVALUATION 차단 |
| 정상 0건 / 항목 수 없음 | 현재 자동 규칙은 채택 보류 |

BE는 이 신호 외에도 S1 키/파일 지문, 필수 입력 PROCESSED·complete, 현재 P, processedScope의 P/지문/requiredAreas를 다시 대조한다. inputReadiness READY가 그 검사를 대신하지 않는다. FINAL은 추가 모델 요청이 없다는 뜻이며 채택 허가가 아니다.

humanReview=PENDING·automaticEligibilityDecisionAllowed=false를 유지한다. reviewRequired, 정상 REVIEW_REQUIRED, 보정 이력, noOmissionConfirmed=false만으로 자동 차단하지 않는 현재 합의를 보존한다. SUMMARY.NOT_GENERATED 등 허용값 밖의 채택 정책은 BE가 명시해야 하며 AI가 승인으로 바꾸지 않는다.

## 호환성과 검증

이번 방어는 원래 정상으로 생성되지 않던 계약 위반 상태의 validity만 바꾼다. 정상·기존 INVALID·실패·정상0건 응답의 필드·내용 지문과 모델 요청을 변경하지 않는다. 기존 run을 재작성하지 않는다. 전체 출력 지문은 두 기준별 6종으로 비교했다.

합성 v2 응답은 정상, 일부 모델 행 오류/누락 힌트, stage2 실패, 트리 무효, 배점 미파싱, 정상0건, 미지원 파생 상태를 포함한다. 로컬 Java의 실제 areaBlocks와 대조해도 실제 DB의 S2 생성·운영 실행기 연결·사람 검수·추천 품질 평가를 완료한 것은 아니다.
