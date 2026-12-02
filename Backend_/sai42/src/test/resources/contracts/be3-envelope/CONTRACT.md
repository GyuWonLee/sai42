# BE3 전체 고정 봉투 `be3-fixed-input/v1` 교환 벡터 (2026-11-09 생성, D1~D5 확정 2026-11-11)

- `be3-envelope-vectors.json`
  - `canonicalization`: 범용 JCS 사례 C1~C4(정수 끝값, 문자열 이스케이프, UTF-16 키 순서, 빈 중첩). `canonical`과 `sha256`이 기대값이다.
  - `canonicalizationRejected`: 실수, 지수 표기, 범위 밖 정수, 중복 키, 짝 없는 서로게이트, 뒤따르는 토큰. 모두 거절해야 한다.
  - `envelope`: 봉투 E1(BE2 v2 표본 기반), E2(소수 문자열과 최대 정수), E4(빈 집합과 null), E5(자격 규칙 근거, 2026-11-12 추가).
  - `envelopeRejected`: E1 변형 19건 + 규칙 근거 역순 1건(2026-11-12 추가). 형식 검사나 정규화에서 거절해야 한다. 기존 사례의 기대값은 바꾸지 않았다(D5).
- `generate-vectors.mjs`: Node 독립 참조 구현. 실행 방법은 `node generate-vectors.mjs ../be2-adoption-manifest/3_ready_with_evidence.json be3-envelope-vectors.json`이다.
- Java 검증: `a509.sai42.analysis.input.FixedInputEnvelopeVectorsTest`(정규화·형식). 구현은 `JcsCanonicalizer`와 `FixedInputEnvelope`이다.
- 조립 검증: `a509.sai42.analysis.input.FixedInputEnvelopeAssemblerTest`. 운영 조립기 `FixedInputEnvelopeAssembler`가 고정 입력에서 만든 봉투가 E1·E4·E5와 같은 정규형·해시를 낸다(운영 해시 `EnvelopeAnalysisInputHashing`이 같은 조립기를 쓴다).
- AI 교환 시험: AI canonicalizer로 `canonicalization`·`envelope`의 정규형과 해시가 같은지 확인하고, 거절 사례를 모두 거절하는지 확인한다.
- D1~D5 확정(11-11): D1 소수 문자열, D2 `structuredLimits[].source` = `BE2_010`(limitId = 010 ruleId)·`BE3_EXTRACTION`, D3 `catalog` 두 키, D4 과업 근거 = 대표 011 + 013 DIRECT·EQUIVALENT 009, 기업 근거 = 056 UUID, D5 이 폴더(BE3 생성·AI 검증, 바꿀 때 과거 기대값 보존).
- 운영 해시는 이 규칙으로 계산한다(101 입력 고정 연결은 체크리스트 §10 다음 단계).
