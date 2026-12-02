# 문서 색인 9.7 및 허용 목록 검색 9.5

BE/FE 코드는 바꾸지 않는다. 기존 내부 Bearer 인증·본문 상한·공통 오류 봉투를 사용한다.

- `PUT /internal/v1/index/documents/{documentId}`: BE의 기존 `aiJobId`, `documentDomain`, `contentVersion`, `accessScope` 그대로 받는다. 저장된 파싱 결과의 문서·버전·범위·봉투 SHA 및 저장 영수증을 확인한다. 응답 최상위 `indexVersion`, `indexedAt`, 추가 `expiresAt`. 같은 작업은 멱등하며 같은 파일의 새 파싱 작업은 아래 규칙으로 참조·기한을 갱신한다. 같은 버전의 다른 파일/이전 버전/기업·공고 범위 변경은409. 처리되지 않은 결과는 등록하지 않는다.
- `DELETE /internal/v1/index/documents/{documentId}`: 기존 클라이언트 그대로. 반복 삭제는 같은 `indexVersion`; 청크 포인터/벡터 제거 및 알려진 문서의 삭제 표시로 지연 재등록을 차단한다. 파싱 원문 자체의 보관은 기존 파기 정책을 따른다.
- `POST /internal/v1/retrieval/search`: 명세의 query/companyId/dataBasis/noticeVersionId/allowedResources/companyProfileSnapshot/topK. 문서 범위와 기업/공고 버전·허용 목록의 교집합만 조회한다. 빈 목록은 전체 검색이 아니다. 허용한 문서가 미색인/삭제이면 `AI_INDEX_NOT_READY`, 범위 불일치는404, 만료는410으로 구분한다. PUBLIC_ONLY는 기업 문서/프로필을 받지 않는다.
- 삭제된 예전 `PATCH .../scope`는 추가하지 않았다. 현재 명세대로 범위가 바뀌면 다른 등록으로 취급하며 임의 승격하지 않는다.

## 저장과 파기

### 같은 내용 버전의 색인 전용 재파싱

BE 문서 처리 시도·값 확인·추출/GMS를 다시 실행하지 않고, 파싱 API에서 받은 새 작업으로 기존 PUT을 호출할 수 있다. 같은 documentId/contentVersion/domain/accessScope와 같은 파일 SHA를 유지해야 한다. 새 serviceJobId와 문서·내용 버전별 최신 attemptNo를 사용하며 번호 할당은 BE 소유다.

다른 aiJobId의 최신 파싱 작업은 색인의 작업 참조·청크·벡터·indexedAt·expiresAt을 원자적으로 교체한다. 같은 파일의 파서 identity가 달라진 경우도 재구성한다. 같은 버전의 다른 파일은409 AI_INDEX_VERSION_CONFLICT, 이미 더 최신 파싱 시도를 받은 뒤 옛 작업을 재등록하면409 AI_INDEX_STALE_ATTEMPT다. 같은 aiJobId의 반복은 기존 응답을 유지하되 만료된 결과는410 RESULT_EXPIRED로 거절한다. 삭제된 문서는 새 작업으로 부활시키지 않는다.

expiresAt은 새 파싱 결과의 실제 보관 기한이다. 동일한 파싱 identity/청크/모델이면 indexVersion이 유지될 수 있으므로 indexVersion 변경 여부로 갱신 성공을 판단하지 않는다. BE는 성공 응답의 expiresAt을 저장해 만료 전 재파싱·재등록을 예약하고409/410은 보조 복구 신호로 사용한다. 별도 callback은 없다. 옛 파싱 결과의 파기는 새 작업으로 갱신한 색인을 제거하지 않으며 새 파싱 결과 파기는 해당 색인을 제거한다. 양쪽 검증 전 운영 색인 스위치는 OFF 유지한다.

기존 `jobs.sqlite`에 document_index 표와 파싱 결과 삭제/만료 연동 트리거만 추가한다. 새 외부 DB·벡터 서버·원문 사본은 없다. 원문 블록 안에서 600자, 80자 겹침으로 청킹하고 블록ID·원문 문자 오프셋·벡터만 저장한다. 결과 텍스트와 page/location은 기존 파싱 봉투에서 읽으므로 OCR 출처·bbox/표 주소를 보존한다. 문서를 넘나들어 청크를 합치지 않는다.

파싱 결과의 기존 보관 기한을 늘리지 않는다. 결과 만료/독립 파기 타이머의 parse_jobs 삭제 시 SQL 트리거로 연결 색인도 삭제된다. 만료된 결과가 READY로 가장하지 않으며410/미준비를 반환한다. BE는 만료 후 새 파싱 시도로 재등록해야 한다. 따라서 이 구현은 영구 원문 보관 서비스가 아니다. 스위치 활성화 전 기존 대기 문서의 aiJobId/만료를 확인한다.

## 검색·임베딩

별도 모델 설정이 없으면 기존 문자 bigram BM25를 사용하며 `searchVersion=bm25-char-bigram-index-1`. 모델을 사용했다고 표시하지 않는다. 운영자가 `NOTICE_AI_INDEX_EMBEDDING_DIR`에 기존 로컬 E5 모델 디렉터리를 명시하면 local_files_only·CPU·eval·평균 pooling/L2정규화·query/passsage 접두사로 임베딩을 만들고 BM25/코사인 순위의 RRF를 사용한다. 모델 파일 지문이 색인 identity에 들어가며 미설치/변경은503/409로 드러난다. 외부 다운로드·GPU는 없다. 최대512토큰으로 임베딩하며 원문 청크는 잘리지 않은 위치/텍스트로 반환한다.

검색은 최대문서목록64개씩·반환topK20·문서/검색청크512개로 제한한다. 한도를 넘기면413이며 일부만 성공으로 숨기지 않는다. 문서 벡터는 저장하지만 프로필 스냅샷은 요청에만 존재한다. 처리 중 삭제/교체/만료를 마지막에 재확인한다.

검색 1단계에서 BM25 또는 E5+BM25 RRF로 상위20개를 정한 뒤 공용 `/rerank`와 같은 RerankEngine으로 채점해 topK를 반환한다. 요청/응답 필드와 BE·FE 계약은 그대로다. 반환 `retrievalScore`는 1단계 점수, `rerankScore`는 최종 채점 원점수, `rerankerVersion`은 실제 채점 방식의 버전이다. 세 값은 자격 충족·확률·공식 심사점수나 질의 간 비교 가능한 품질 지표가 아니다.

기본 `NOTICE_AI_RETRIEVAL_RERANK_SCORER=BM25_ONLY`는 명시적 기준선이며 모델을 사용했다고 표시하지 않는다. `CROSS_ENCODER`를 지정하면 공용 앱의 기존 로컬 BGE CPU 엔진·모델 경로·공유 자원 잠금을 사용한다. 모델 다운로드/GPU/유료 호출은 없다. require_model 서비스는 별도 지정이 없으면 CROSS_ENCODER를 쓴다. 빈 허용목록/검색후보 없음은 모델을 호출하지 않고 빈 결과를 반환하며 rerankerVersion은null이다. 첫 단계에 없는 문서나 프로필은 리랭커가 추가하지 않는다.

CROSS_ENCODER의 모델 미준비는503 AI_MODEL_NOT_READY, 공유자원 사용중은503 AI_RESOURCE_BUSY, 질의256토큰 초과는422 QUERY_TOO_LONG_FOR_MODEL, 기존30초 채점 제한 초과는504 AI_RERANK_TIMEOUT으로 반환하며 BM25나 빈 성공으로 대체하지 않는다. 기존 정책대로 모델 로딩 시간과 채점 시간 제한은 구분된다. 모델의 후보 텍스트는 기존512토큰 only_second 정책을 따르고 원문 인용은 원래 블록·위치·오프셋으로 반환한다. 점수 수/유한값 오류는502 AI_RERANK_INVALID_RESPONSE다. 로딩/채점 완료 뒤에도 삭제·만료·작업참조 교체를 재확인한다.

운영 모델 설치/설정과 사람 정답셋 기반 추천 품질 검증은 연결 코드 자체 검증과 별개다. 이 구현은 운영 모델/서비스 설정을 바꾸지 않는다.

## OCR 검증·운영

OCR는 기존 운영자 LOCAL_OPT_IN 기능이다. 이번 변경은 기본 OFF·권한/파기/원문 보존·최대PARTIAL 정책을 바꾸지 않는다. 기존 실제 CPU 엔진으로 합성PDF/PNG/JPEG 회귀와 공개 공고 RS-01 스캔의 처리·좌표·원문 출처를 검증했다. 기업 추출 HTTP 검증은 현행major1 보안 계약으로 맞췄으며 `MASKING_UNSUPPORTED`의 무송신 차단을 보존한다. 사람 정답 확인·정확도 측정이나 운영OCR ON 결과는 아니다.

운영 반영은 기존 서비스의 격리 OCR 환경/모델 해시·BE의 열린 locationKind/location 소비·보관/임시파일 정책을 확인한 뒤 기존 승인된 배포 경로로 진행한다. 이번 패치가 운영 스위치를 자동으로 켜지 않는다.
