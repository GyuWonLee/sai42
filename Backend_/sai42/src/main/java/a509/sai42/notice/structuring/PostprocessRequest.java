package a509.sai42.notice.structuring;

import java.util.List;

/**
 * AI 구조화 후처리 요청 wire 형식. 11-10부터 {@code postprocessSchemaMajor = 2}(AI v2 계약, profile v4.2, 응답 {@code postprocess/v2}).
 * 칸 구성은 v1(11-09 계약.md)과 같고 major·버전 값만 다르다. 옛 major 1은 새 AI가 422 SECURE_CONTRACT_REQUIRED로 막는다.
 * 칸 이름이 JSON 이름이다. {@link PostprocessRequestBuilder}가 S1·RI·P에서 만든다.
 */
public record PostprocessRequest(String requestId, int postprocessSchemaMajor, String noticeVersionId,
								 String structuringAttemptId, Extraction extraction, List<String> requestedAreas,
								 String sourceScope, SourceManifest sourceManifest, List<SourceBlock> blocks,
								 Stages stages, List<RequestedInput> requestedInputs) {

	public static final int SCHEMA_MAJOR = 2;
	/** BE2가 보내고 받을 수 있는 요청 major(AI 11-12 v3 계약: v2·v3 공존, 시도별 major 보존). */
	public static final java.util.Set<Integer> SUPPORTED_MAJORS = java.util.Set.of(2, 3);
	public static final String SOURCE_SCOPE_FULL = "FULL";
	public static final String SCOPE_VERSION = "ALL_PARSED_BLOCKS/v1";
	/** 영역 코드(계약 v4): 사업개요·참가자격·과업·평가·제출(계약 전)·산출물(계약 후). */
	public static final List<String> AREAS = List.of("O", "E", "T", "V", "S", "D");

	public PostprocessRequest {
		requestedAreas = List.copyOf(requestedAreas);
		blocks = List.copyOf(blocks);
		requestedInputs = List.copyOf(requestedInputs);
	}

	/** AI {@code GET /internal/v1/structuring/spec?profile=v4.2}로 받은 프롬프트 버전 묶음. */
	/**
	 * @param schemaMajor 이 버전 묶음으로 보낼 요청 major(AI 스펙 {@code requiredSchemaMajor}). 요청 JSON의 {@code extraction}에는 싣지
	 *                    않는다(요청 최상위 {@code postprocessSchemaMajor}로 나간다). 없으면 {@value #SCHEMA_MAJOR}
	 */
	public record Extraction(String profile, String schemaVersion, String segmentationVersion, String stage1PromptVersion,
							 String stage2PromptVersion, @com.fasterxml.jackson.annotation.JsonIgnore Integer schemaMajor) {

		public Extraction {
			schemaMajor = schemaMajor == null ? SCHEMA_MAJOR : schemaMajor;
		}

		public Extraction(String profile, String schemaVersion, String segmentationVersion, String stage1PromptVersion,
			String stage2PromptVersion) {
			this(profile, schemaVersion, segmentationVersion, stage1PromptVersion, stage2PromptVersion, null);
		}
	}

	public record SourceManifest(String title, List<SourceDocument> documents) {

		public SourceManifest {
			documents = List.copyOf(documents);
		}
	}

	/**
	 * @param documentId     006 id 문자열
	 * @param contentVersion 006은 공고 버전(003)마다 따로 있어 그 003의 revision_no를 쓴다(BE2 규칙, AI는 요청 안 일치만 본다)
	 * @param parseResultId  P {@code parse_result_id}({@code prs-…}). P.id UUID가 아님
	 * @param fileSha256     P {@code input_file_sha256}
	 * @param blocksSha256   P {@code blocks_sha256}(AI 원래 블록 해시 — 빈 블록 포함 원 블록 목록을 그대로 보냄)
	 * @param blockCount     P {@code block_count}(빈 블록 포함)
	 */
	public record SourceDocument(String documentId, long contentVersion, String parseResultId, String format,
								 String fileSha256, String parserVersion, String documentStatus, String blocksSha256,
								 int blockCount) {
	}

	/**
	 * P 본문(AI 파싱 응답 원문)의 블록 그대로. {@code textSha256}만 BE2가 계산(UTF-8 SHA-256, trim·개행 정규화 없음).
	 *
	 * @param location 원본 JSON 노드 그대로(키·값·숫자 형식 보존 — blocksSha256 계산에 포함, AI 11-09)
	 * @param spanKey  보내지 않음(null). AI가 {@code blockId@blocksSha256 앞 12자}로 복원한다. BE2 009 {@code prs-…:blockId}를 넣지 않는다
	 */
	public record SourceBlock(String blockId, String documentId, Integer order, String kind,
							  tools.jackson.databind.JsonNode location, String text, String textSha256, String spanKey,
							  Long contentVersion, String parseResultId) {
	}

	public record Stages(StageInput stage1, StageInput stage2) {

		/** 준비 요청: 두 단계 모두 아직 호출 안 함. */
		public static Stages notCalledYet() {
			StageInput none = new StageInput("NOT_EXECUTED", "NOT_CALLED_YET", null, null);
			return new Stages(none, none);
		}
	}

	/**
	 * @param response 그 단계 GMS 응답. 실행기는 받은 바이트를 다시 직렬화하지 않고 원문 그대로 싣는다(숫자 표기·키 순서 보존,
	 *                 {@link PostprocessModelStage#rawJson})
	 */
	public record StageInput(String status, String reason, String requestSha256, tools.jackson.databind.JsonNode response) {
	}

	/**
	 * @param inputKey           RI 키 그대로. DOCUMENT는 {@code PARSE:<prs-…>}
	 * @param contentFingerprint DOCUMENT는 fileSha256(없으면 blocksSha256), 그 밖은 S1 지문(64자)
	 * @param requiredAreas      S1 필수 입력의 기대 영역 → 영역 코드. 선택 입력은 빈 배열
	 */
	public record RequestedInput(String inputKey, String inputKind, String documentId, Long contentVersion,
								 String parseResultId, String contentFingerprint, List<String> requiredAreas,
								 String scopeVersion) {

		public RequestedInput {
			requiredAreas = List.copyOf(requiredAreas);
		}
	}
}
