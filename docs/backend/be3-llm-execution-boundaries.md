# BE3 LLM 실행 경계 구현 (2026-11-05)

## 범위와 상태

실행 구성 검증 → 정확한 요청/응답 수집 → 검증/보류 → 기존 4단계 Pipeline 연결을 구현한다.
DB 마이그레이션, 새 점수 공개/정렬, 운영 활성화, 유료 실호출, 외부 DTO 계약 확정은 포함하지 않는다.
무효화 서비스/저장소의 `MANDATORY` 보완도 포함하며 공통 Gateway는 등록하지 않는다.

## 실행 구성

- `AssessmentExecutionManifest`는 rubricVersion과 실제 rubricChecksum, temperature=0,
  responseFormat=json_object, 단계별 모델/프롬프트 체크섬/응답 스키마, 예산, 분할 정책을 함께 해시한다.
- 구 생성자로 읽은 manifest는 보완 필드가 비어 있으며 실행할 수 없다. 현재 실행 시점의 설정을
  과거 계획에 덧씌우지 않는다. 새 고정 구성으로 새 계획을 만들어야 한다.
- `AssessmentExecutionManifestValidator`는 추출 호출 전과 후속 실행/계획 재사용 전에 검증한다.
  공급자 어댑터도 고정 provider/model/요청 크기/출력 토큰과 실제 호출 설정을 대조한다.
- 새 루브릭, 가중치, 평가 기준을 승인하지 않는다. `NONE_V1` 외 분할은 아직 실행하지 않는다.

## 요청/응답 수집

- `analysis.llm.client.wire`의 Request/Response/Recorder를 공통 사용한다.
- 실제 송신할 UTF-8 JSON과 SHA를 `beforeSend`에 기록한 다음 한 번만 송신한다.
  보관 실패 시 송신하지 않는다. HTTP 헤더/API 키는 수집하지 않는다.
- 성공/오류/빈 응답을 포함한 공급자 응답 본문과 HTTP 상태는 파싱 전에 `received`로 전달한다.
  본문 JSON 또는 모델 content 파싱 실패도 wire 기록을 없애지 않는다.
- 수신 뒤 기록 실패는 안전한 내부 오류로 중단하며 자동 재송신하지 않는다.
- 성공 시 정확 요청/공급자 봉투/모델 content를 서로 다른 필드로 전달한다.
  구 공급자·시험 대역이 wire 자료를 주지 않으면 해당 필드는 null이다.
  해시 문자열이나 모델 content를 정확 요청/공급자 봉투로 위장하지 않는다.
- DTO의 toString은 비공개 wire/보관 본문을 출력하지 않는다.
- 실제 저장소, 보존/파기 기한, 개인정보 마스킹 규칙은 미결 계약을 유지한다.
  호출자는 승인된 최소화/마스킹을 **송신 전** 적용해야 하며 이 구현은 임의 마스킹 정책을 만들지 않는다.
- `AssessmentWireStore`와 `AssessmentArtifactStore`는 여전히 포트다. 메모리 시험 구현은 영속화 완료가 아니다.

## 검증과 보류

- manifest·고정 버전·응답 ID·계획 해시·항목별 허용 근거·배점 범위 검증을 유지한다.
- 모델 식별 누락은 설정값으로 대체하지 않는다. 잘림/거절/미완료/잘못된 응답은 점수 0이 아니다.
- 명시적 UNPROCESSED 입력은 후속 유료 호출을 보류한다. 정상 INCLUDED 또는 선택 예산에 따른
  OMITTED 표기를 모두 입력 실패로 취급하지 않는다.
- 추출 승인 없음, gate 불일치, 채점 불가 계획은 저장/최종화로 진행하지 않는다.
- `AssessmentResultMapper`는 검증된 항목을 재집계해 후보와 대조하고 공식/가산/보류를 구분한다.
  후보는 항상 publishable=false이며 과업 relevance·추천 그룹·공개 랭킹으로 환산하지 않는다.

## Pipeline와 남은 연결

`AnalysisExecutionService`는 입력 고정 TX → TX 밖 추론 → 결과 저장 TX → 최종화 TX를 유지한다.
`LlmAnalysisExecutionPipeline`은 다음 Bindings를 요구한다.

| 포트 메서드 | 실제 구현자의 책임 |
|---|---|
| assertReady | BE1/BE2 고정 입력·승인·영속 저장·SQL/권한·접수 정책 준비 확인 |
| prepare | 점유 확인, 고정 입력과 RUNNING 초안 저장 |
| loadFixed | 소유권/점유 세대 확인, 저장한 요청/구성 로드; 최신 설정으로 보충 금지 |
| persist | 소유권/고정 입력 재검사, 후보 별도 저장 및 독립 판정한 기존 업무 결과 저장 |
| assertFinalizable | 최종화 TX 안에서 근거 가용성·품질·채택·소유권 재검사; 후보 점수만으로 통과 금지 |
| deferred | 승인된 기존 상태 흐름으로 점유 해제·검토 입력 보존; 암묵적 유료 재시도 금지 |
| failed | 실행 단계별 실패 처리; 이미 커밋된 결과를 덮거나 모델을 자동 재호출하지 않음 |

추출/분류 보류는 deferred로 위임하고 persist·최종화를 호출하지 않는다.
최종화 직전 보류라면 이미 저장된 후보는 유지하고 게시만 중단한다.
실제 검토자·재개 API·새 상태값은 정의하지 않는다.

Pipeline 빈은 `sai42.analysis.llm.three-stage.enabled=true`와
`sai42.analysis.llm.pipeline.enabled=true`인 경우에만 생성되며 실제 Bindings가 필요하다.
워커에는 별도 `sai42.analysis-worker.enabled`가 필요하다. 이 변경은 어떤 설정도 켜지 않는다.
실제 Bindings·NoticeExtractionApproval·문서 References·영속 저장 구현이 제공되지 않은 상태에서
항상 승인/성공을 반환하는 빈을 넣어 활성화하지 않는다.

## 검증 경계

합성 fixture와 mock HTTP로 구성 불일치·정확 송수신·잘못된 응답·보관 실패·보류·후속 게시 차단을 검증한다.
무효화 TX는 PostgreSQL 16에서 별도 검증한다. 실제 GMS/BE1/BE2 운영 연결, 외부 자료 해석 정확도,
운영 권한/배포 검증 완료를 의미하지 않는다.

## 단계별 입출력 경계 (2026-11-07)

- 1단계 추출(`extraction-v4`, `extraction-response-v2`)에는 공고·RFP 파일만 첨부한다. `DocumentExtractionInput`에 기업 JSON이 없고
  요청 본문에도 companyJson이 들어가지 않는다. 응답은 계약 4.2 형태(documentReadStatus / eligibilityCandidates /
  officialCriteria(evaluationType) / officialBonusCriteria / taskCandidates, originalPoints·noticeCitations, extractionCoverage,
  unresolvedItems)이며 서버는 그룹을 내부 Kind로 읽는다.
- 2단계 입력은 `ExtractedCriteriaAssembler`가 승인된 1단계 결과에서 조립한다. 공식 항목·과업은 추출 후보를 BE2 승인
  candidateId→고정 ID 대응으로 옮기고(배점은 원문 originalPoints, 방법 코드는 kind 기본값 또는 승인 override),
  인용문은 NOTICE 허용 근거가 된다. 자격 규칙은 서버 판정용 구조를 유지하되 추출된 참가 조건과 1:1로 대응해야 한다.
  기업 정보는 고정 revision 투영(`assessmentCompany` fact)과 가용 기업 근거만 들어간다.
- 3단계는 기존대로 봉인된 계획 항목(원문 제목·단위·인용 근거·루브릭)과 항목별 허용 근거 본문만 받는다(계약 6.1).
  2·3단계 응답 형식(`classification-response-v1`, `scoring-response-v1`)은 계약 5.4·6.2와 같은 내용이라 바꾸지 않았다.
