package a509.sai42.integration.ai.parse;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import a509.sai42.integration.ai.parse.DocumentProcessContract.Accepted;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentDomain;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessContract.JobStatus;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Request;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Status;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI 응답이 보낸 요청과 같은 작업·시도·문서·파일의 것인지 확인하고, 결과 봉투의 내용 지문을 다시 계산해 검증한다(순수 함수).
 * API 명세 9.2 "저장된 매핑과 일치할 때만 결과를 수용"의 BE2 쪽 검사다. 불일치는 {@link Violation}으로 거절하고 결과를 쓰지 않는다.
 */
public final class DocumentProcessVerifier {

	public static final String RESULT_ENVELOPE_VERSION = "parse-api-result-0.1";
	public static final String PARSE_SCHEMA_VERSION = "parse-local-0.1";
	private static final Pattern PARSE_RESULT_ID = Pattern.compile("^prs-[0-9a-f]{32}$");

	private DocumentProcessVerifier() {
	}

	/** 접수 응답의 상관 필드가 요청과 같은지. EXISTING_JOB이면 기존 작업이며 새 실행이 아니다. */
	public static Accepted verifyAccepted(Request request, Accepted accepted) {
		Objects.requireNonNull(accepted, "accepted");
		same("serviceJobId", request.serviceJobId(), accepted.serviceJobId());
		same("attemptNo", request.attemptNo(), accepted.attemptNo());
		same("documentId", request.documentId(), accepted.documentId());
		same("contentVersion", request.contentVersion(), accepted.contentVersion());
		same("noticeVersionId", request.noticeVersionId(), accepted.noticeVersionId());
		same("fileHash", request.file().sha256(), accepted.fileHash());
		requireText("aiJobId", accepted.aiJobId());
		requireText("pipelineVersion", accepted.pipelineVersion());
		if (accepted.status() == null || accepted.requestDisposition() == null) {
			throw new Violation("접수 응답에 status·requestDisposition이 없습니다.");
		}
		return accepted;
	}

	/** 상태 응답의 상관 필드 검사와 SUCCEEDED 필수 값 검사. */
	public static Status verifyStatus(Request request, String aiJobId, Status status) {
		return verifyStatus(Correlation.of(request), aiJobId, status);
	}

	/** 접수 뒤 폴링처럼 원 요청(서명 URL)이 없을 때 015 기록의 상관 필드로 검사한다. */
	public static Status verifyStatus(Correlation expected, String aiJobId, Status status) {
		Objects.requireNonNull(expected, "expected");
		Objects.requireNonNull(status, "status");
		same("aiJobId", aiJobId, status.aiJobId());
		same("serviceJobId", expected.serviceJobId(), status.serviceJobId());
		same("attemptNo", expected.attemptNo(), status.attemptNo());
		same("documentDomain", expected.documentDomain(), status.documentDomain());
		same("documentId", expected.documentId(), status.documentId());
		same("contentVersion", expected.contentVersion(), status.contentVersion());
		same("noticeVersionId", expected.noticeVersionId(), status.noticeVersionId());
		if (status.status() == null) {
			throw new Violation("상태 응답에 status가 없습니다.");
		}
		if (status.status() == JobStatus.SUCCEEDED) {
			if (status.parseResultId() == null || !PARSE_RESULT_ID.matcher(status.parseResultId()).matches()) {
				throw new Violation("SUCCEEDED인데 parseResultId가 prs- 형식이 아닙니다.");
			}
			if (status.resultContentSha256() == null
				|| !DocumentProcessContract.SHA256.matcher(status.resultContentSha256()).matches()) {
				throw new Violation("SUCCEEDED인데 resultContentSha256이 없습니다.");
			}
			if (status.documentStatus() == null) {
				throw new Violation("SUCCEEDED인데 documentStatus가 없습니다.");
			}
		}
		if (status.status() == JobStatus.FAILED && status.error() == null) {
			throw new Violation("FAILED인데 error가 없습니다.");
		}
		return status;
	}

	/**
	 * 결과 봉투 검증. 원응답 바이트는 그대로 두고(보존 대상), 읽은 값으로 상관 필드·버전·상태와 내용 지문
	 * ({@code resultContentSha256} = 이 필드를 뺀 봉투의 JCS SHA-256)을 확인한다.
	 */
	@SuppressWarnings("unchecked")
	public static VerifiedResult verifyResult(Request request, Status status, byte[] rawBody, JsonMapper jsonMapper) {
		return verifyResult(Correlation.of(request), status, rawBody, jsonMapper);
	}

	/** {@link #verifyResult(Request, Status, byte[], JsonMapper)}와 같고 015 기록의 상관 필드로 검사한다. */
	@SuppressWarnings("unchecked")
	public static VerifiedResult verifyResult(Correlation request, Status status, byte[] rawBody, JsonMapper jsonMapper) {
		Objects.requireNonNull(request, "request");
		Objects.requireNonNull(rawBody, "rawBody");
		if (status.status() != JobStatus.SUCCEEDED) {
			throw new Violation("SUCCEEDED가 아닌 작업의 결과는 받지 않습니다.");
		}
		Map<String, Object> envelope;
		try {
			envelope = jsonMapper.readValue(rawBody, Map.class);
		} catch (RuntimeException e) {
			throw new Violation("결과 봉투를 JSON 객체로 읽지 못했습니다.");
		}
		same("resultEnvelopeVersion", RESULT_ENVELOPE_VERSION, envelope.get("resultEnvelopeVersion"));
		same("serviceJobId", request.serviceJobId(), envelope.get("serviceJobId"));
		same("attemptNo", (long) request.attemptNo(), number(envelope.get("attemptNo")));
		same("aiJobId", status.aiJobId(), envelope.get("aiJobId"));
		same("documentDomain", request.documentDomain().name(), envelope.get("documentDomain"));
		same("documentId", request.documentId(), envelope.get("documentId"));
		same("contentVersion", request.contentVersion(), number(envelope.get("contentVersion")));
		same("noticeVersionId", request.noticeVersionId(), envelope.get("noticeVersionId"));
		Map<String, Object> file = map(envelope.get("file"), "file");
		same("file.sha256", request.fileSha256(), file.get("sha256"));
		Map<String, Object> parsed = map(envelope.get("parsedDocument"), "parsedDocument");
		same("parsedDocument.parseSchemaVersion", PARSE_SCHEMA_VERSION, parsed.get("parseSchemaVersion"));
		same("parsedDocument.parseResultId", status.parseResultId(), parsed.get("parseResultId"));
		same("parsedDocument.documentId", request.documentId(), parsed.get("documentId"));
		same("parsedDocument.fileSha256", request.fileSha256(), parsed.get("fileSha256"));
		same("parsedDocument.documentStatus", status.documentStatus().name(), parsed.get("documentStatus"));
		Object declared = envelope.get("resultContentSha256");
		same("resultContentSha256", status.resultContentSha256(), declared);
		Map<String, Object> withoutHash = new LinkedHashMap<>(envelope);
		withoutHash.remove("resultContentSha256");
		String computed = JsonCanonicalization.sha256Hex(withoutHash);
		if (!computed.equals(declared)) {
			throw new Violation("resultContentSha256이 봉투 내용과 맞지 않습니다.");
		}
		Map<String, Object> coverage = map(parsed.get("coverage"), "parsedDocument.coverage");
		Map<String, Object> versions = map(parsed.get("versions"), "parsedDocument.versions");
		return new VerifiedResult(rawBody.clone(), (String) parsed.get("parseResultId"), computed,
			DocumentStatus.valueOf((String) parsed.get("documentStatus")), (String) coverage.get("state"),
			(String) envelope.get("parseIdentitySha256"), (String) versions.get("pipelineVersion"),
			(String) parsed.get("blocksSha256"));
	}

	private static Long number(Object value) {
		return value instanceof Number n ? n.longValue() : null;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> map(Object value, String name) {
		if (!(value instanceof Map<?, ?> map)) {
			throw new Violation(name + "가 객체가 아닙니다.");
		}
		return (Map<String, Object>) map;
	}

	private static void same(String field, Object expected, Object actual) {
		Object left = expected instanceof Integer i ? Long.valueOf(i) : expected;
		Object right = actual instanceof Integer i ? Long.valueOf(i) : actual;
		if (!Objects.equals(left, right)) {
			throw new Violation(field + "가 요청·상태와 다릅니다.");
		}
	}

	private static void requireText(String field, String value) {
		if (value == null || value.isBlank()) {
			throw new Violation(field + "가 없습니다.");
		}
	}

	/**
	 * 응답 대조에 쓰는 상관 필드. 접수 때는 요청에서, 폴링 때는 015 행(id = serviceJobId, attempt_no, document_id,
	 * content_version, file_hash)과 003 id(noticeVersionId)에서 만든다. 서명 URL은 포함하지 않는다.
	 */
	public record Correlation(String serviceJobId, int attemptNo, DocumentDomain documentDomain, String documentId,
							  long contentVersion, String noticeVersionId, String fileSha256) {

		public Correlation {
			Objects.requireNonNull(serviceJobId, "serviceJobId");
			Objects.requireNonNull(documentDomain, "documentDomain");
			Objects.requireNonNull(documentId, "documentId");
			Objects.requireNonNull(fileSha256, "fileSha256");
		}

		public static Correlation of(Request request) {
			Objects.requireNonNull(request, "request");
			return new Correlation(request.serviceJobId(), request.attemptNo(), request.documentDomain(),
				request.documentId(), request.contentVersion(), request.noticeVersionId(), request.file().sha256());
		}
	}

	/**
	 * 검증된 결과. {@code rawBody}는 받은 바이트 그대로(보존 대상), 나머지는 추적용 요약이다.
	 *
	 * @param coverageState COMPLETE·PARTIAL·NOT_PROCESSED(요청 형식 범위 처리 여부, 의미 누락 없음의 증거 아님)
	 */
	public record VerifiedResult(byte[] rawBody, String parseResultId, String resultContentSha256,
								 DocumentStatus documentStatus, String coverageState, String parseIdentitySha256,
								 String pipelineVersion, String blocksSha256) {
	}

	/** 응답이 요청·상태와 맞지 않음. 결과를 쓰지 않는다. */
	public static class Violation extends RuntimeException {

		public Violation(String message) {
			super(message);
		}
	}
}
