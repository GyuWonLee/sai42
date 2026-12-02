# 기업 문서 외부 송신 보안 계약 v1

## 범위

PROJECT_EVIDENCE·CERTIFICATE 기업 문서 추출의 AI prepare/postprocess와 BE 송신 경로만 변경한다. 체험 채팅 연동 선행 병합, FE·DB 마이그레이션, 운영 활성화·배포·실유료 호출은 포함하지 않는다.

HTTP는 extractionSchemaMajor=1, promptVersion=company-extract-ko-0.3-secure-structured1, extractionSchemaVersion=company-extraction/v1, transmissionPolicyVersion=company-structured-ko-1.0을 사용한다. 보안 계약은 BE1 항목 사전 v6·이전 v5/v4/v3을 받는다. 구 major0 순수 함수는 오프라인 보관 응답 점검용으로 남지만 HTTP에서는 SECURE_CONTRACT_REQUIRED로 거절한다. 구 요청 응답을 새 요청 해시로 재사용하거나 자동 유료 재처리하지 않는다.

## 마스킹과 미지원 입력

지원 입력은 명시된 라벨:값 줄, 2열 키/값 표, 고정 제목이다. 이름·기업명·주소·연락처는 문서 안에서 같은 값에 같은 [PII:KIND_N] 표식을 쓴다. 사업명·계약건명·자유서술 인증범위도 이름·주소가 섞일 수 있어 TEXT 표식으로 치환한다. 치환표·원문·회사/문서ID·파일명·원문 위치·원문 지문은 모델에 보내지 않는다. 표 위치는 0~10000 정수만 허용한다.

계약금액(숫자12자리 이하), 전체 날짜/기간, 비율, 제한된 수행상태/참여형태, ISMS/QMS/EMS/ISO/KC/GS 인증 식별자 형태만 전체 일치 검증 후 보존한다. 전화·주민번호 등 강한 검출이 우선한다. 한글 금액, 미지원 인증번호·미확인 라벨, 일반 계약 조문, 복잡한 실적 행 표, 모호한 업무값은 요청 전체를 거절한다. 원문으로 되돌려 보내지 않는다. 범용 NER·모든 실제 문서의 검출 완전성을 주장하지 않는다.

내부 후처리에서는 보낸 블록의 정확한 ORG/TEXT 표식과 원문 범위를 대조해 기업명·사업명 필드 및 원문 근거를 복원할 수 있다. PERSON/ADDRESS/CONTACT 표식, 일부 표식·위조·모호한 인용은 값으로 복원하지 않는다. 로컬 원문·결과는 익명화되지 않으며 기존 회사 접근권한·보관 정책이 계속 필요하다. 외부 무보관 보장은 없고 요청의 store:false만 검증한다.

## BE 계약

modelRequest에는 request/requestSha256 및 wireRequestBase64/wireRequestSha256을 제공한다. 이 major에서는 두 지문 모두 같은 canonical UTF-8 바이트의 SHA256이다. BE는 schema/policy, 해시, 디코딩 JSON=request, 허용 최상위 키, 모델/JSON 출력/토큰상한/store:false를 검증한다. 전송 직전에도 다시 검증하고 바로 그 바이트를 보낸다. 해시는 본문 동일성 검사이며 민감정보 검출기는 아니다. 인증된 내부 AI가 마스킹 신뢰 경계다.

DocumentExtractionStep은 callProtected만 사용한다. prepare 거절은 모델 횟수 예약·외부 송신 전에 끝나며 보안 오류는 비재시도로 처리된다. 기존 재시도/결과불명 회계, 저장 스키마는 변경하지 않았다. 일반 call(JsonNode)는 기존 시험·호출자 호환을 위해 남지만 기업 추출 경로에서는 사용하지 않는다.

## 검증과 적용 조건

Backend_/sai42/src/test/resources/ai/company-security는 실제 개인정보가 없는 합성 계약 자료다. ai-lab에서 python -m notice_ai.company_extraction.tests.export_security_fixture로 재생성한다. CompanySecurityWireTest는 실제 loopback HTTP 송신 바이트를 검사한다. COMPANY_SECURITY_AI_URL을 설정하면 실제 로컬 Python prepare/postprocess 서버와 왕복한다. 운영은 설정된 인증 내부 AI와 HTTPS GMS를 사용해야 한다.

새 기업 보안11시험과 마스킹 핵심19시험은 required_suites.json에 필수 등록했다. 기존 누락 fingerprint 회귀1개도 등록해 발견 목록과 맞췄다. AI CI 연결은 별도이며, 그 병합 전에는 Java-only MR pipeline을 이 Python 전체 suite 실행으로 표시하면 안 된다. CI·체험 채팅 연동 통합 시 manifest와 test_selftest_env의 suite 목록을 함께 보존해야 한다. 특히 체험 채팅 연동의 추가 security/test_security.py 시험이 합쳐지면 발견된 전체시험도 등록해야 한다.

BE1은 처리실패/직접입력 안내·구 응답 재생·후보 저장과 원문 권한을, BE2는 파싱 블록/원문 지문/인용 대응을 검토한다. BE3 공고 추출은 별도 클라이언트이며 이번 변경 대상이 아니다. AI+BE 호환 릴리스를 추출 OFF에서 적용하고 승인된 비유료 smoke·정책 버전을 확인한 뒤 활성화 여부를 따로 정한다. 실제 문서 마스킹 커버리지·모델 품질·운영 종단은 미검증이다.

## BE1 리뷰 반영: 사유·재처리·모델 계약

- `NOT_EXECUTED/NO_USABLE_TEXT`: 실제 읽을 글 없음. BE는 기존 `NO_READABLE_TEXT` 안내를 유지한다.
- `NOT_EXECUTED/MASKING_UNSUPPORTED`: 원문은 읽혔지만 지원 구조/업무값 분류로 안전한 마스킹을 할 수 없음. modelRequest는 null이며 예약·송신0이다. BE는 `MASKING_UNSUPPORTED`와 직접 입력을 안내한다.
- `TRANSMISSION_SECURITY_REJECTED`: 마스킹 실행 실패/계약·바이트 검증 실패. 자동·사용자 재처리를 차단하고 직접 입력을 안내한다. 같은 문서의 미리보기 변환 실패만 별도 재시도할 수 있다. 후처리 시점의 계약 실패도 이 사유일 수 있으므로 이 코드만으로 과거 외부 호출이0이라고 표시하지 않는다.
- 수동 재처리 API는 최신 시도의 사유와 현재 파일 해시/내용 버전을 함께 확인한다. 동일 내용의 두 보안 사유와 구 `SECURITY_*` 사유는 `409 DOCUMENT_SECURITY_REPROCESS_BLOCKED`. 새 내용은 이전 보안 실패로 막지 않는다. 실제 원문 교체 API는 없으므로 사용자는 보완한 파일을 새로 등록하거나 필요한 값을 직접 입력한다. 지원 확대 후 기존 자료 재개는 운영자의 별도 처리 판단 대상이다.
- AI `versions`와 `modelRequest` 및 `/spec`은 `modelContractVersion=company-model-request-v1`을 제공한다. 같은 계약의 model/output 한도는 불변이며 Python `MODEL_CONTRACTS`와 BE `CompanyModelContract`가 같은 쌍을 검사한다. 알 수 없는 버전이나 같은 버전의 값 변경은 송신 전에 거절한다. 모델/한도 변경은 새 계약 ID·양쪽 지원 검증·호환 릴리스로 진행하며 임의 설정 변경으로 검증을 우회하지 않는다.
- Java 신규 파일은 탭 들여쓰기를 사용한다. FE 문구는 별도 frontend MR로 제공한다. AI 응답에 모델 계약 메타데이터가 추가됐으므로 이번 BE와 호환되는 AI를 함께 적용해야 한다. 이번 리뷰 수정은 배포하지 않았다.
