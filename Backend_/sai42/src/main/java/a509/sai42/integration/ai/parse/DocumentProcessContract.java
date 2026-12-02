package a509.sai42.integration.ai.parse;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * AI 문서 파싱 내부 API(POST·GET {@code /internal/v1/document-processes}) 요청·응답 본문.
 *
 * <p>근거: AI 전달 자료 {@code BE2_parse_contract_20261104}(요청·접수·상태·봉투 계약 유지, 로컬 참고 자료이며 배포 검증 아님)의
 * {@code DocumentProcessRequest}·{@code Accepted}·{@code JobStatus}·{@code ErrorResponse} 스키마, API 명세 11-04 AI 문서 처리 절.
 * {@code aiJobId}({@code apj-})·{@code parseResultId}({@code prs-})는 외부 문자열 식별자라 UUID로 바꾸지 않는다.</p>
 */
public final class DocumentProcessContract {

	static final Pattern UUID_TEXT = Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
	static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");

	private DocumentProcessContract() {
	}

	public enum DocumentDomain {
		NOTICE, COMPANY
	}

	/** 작업 상태(015 run_status와 같은 5값). */
	public enum JobStatus {
		QUEUED, PROCESSING, SUCCEEDED, FAILED, CANCELLED
	}

	/** 문서 결과 상태. 작업 SUCCEEDED와 별개이며 SUCCEEDED만으로 본문 사용 성공을 판정하지 않는다. */
	public enum DocumentStatus {
		PARSED, PARTIAL, NO_TEXT, UNSUPPORTED_FORMAT, PARSE_FAILED
	}

	public enum RequestDisposition {
		/** 새 작업 */
		CREATED,
		/** 같은 (serviceJobId, attemptNo)·URL 제외 요청 해시의 기존 작업. 새 다운로드·재실행이 아니다 */
		EXISTING_JOB
	}

	/** 신고 파일 형식. JPG는 AI가 JPEG로 정규화한다. */
	public enum FileFormat {
		PDF, HWP, HWPX, DOCX, PNG, JPG, JPEG, OTHER
	}

	/** 쓰지 않는 쪽(NOTICE의 companyId 등)은 보내지 않는다(요청 예시와 같은 모양). */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	public record AccessScope(String companyId, String noticeVersionId) {
	}

	/**
	 * @param downloadUrl 짧은 만료 읽기 전용 URL. 저장·로그·응답에 남기지 않는다({@link #toString()}에서 제외)
	 */
	public record FileRef(String downloadUrl, Instant expiresAt, FileFormat fileFormat, String fileName, long sizeBytes,
						  String sha256) {

		public FileRef {
			if (downloadUrl == null || !(downloadUrl.startsWith("https://") || downloadUrl.startsWith("http://"))) {
				throw new IllegalArgumentException("downloadUrl은 http(s) URL이어야 합니다.");
			}
			Objects.requireNonNull(expiresAt, "expiresAt");
			Objects.requireNonNull(fileFormat, "fileFormat");
			if (fileName == null || fileName.isEmpty() || fileName.length() > 255) {
				throw new IllegalArgumentException("fileName은 1~255자여야 합니다.");
			}
			if (sizeBytes < 1) {
				throw new IllegalArgumentException("sizeBytes는 1 이상이어야 합니다.");
			}
			if (sha256 == null || !SHA256.matcher(sha256).matches()) {
				throw new IllegalArgumentException("sha256은 64자 소문자 16진이어야 합니다.");
			}
		}

		@Override
		public String toString() {
			return "FileRef[expiresAt=" + expiresAt + ", fileFormat=" + fileFormat + ", sizeBytes=" + sizeBytes
				+ ", sha256=" + sha256 + "]";
		}
	}

	/**
	 * 접수 요청. NOTICE는 {@code noticeVersionId} = {@code accessScope.noticeVersionId}이고 companyId 없음, COMPANY는
	 * noticeVersionId null·companyId 필수(API 명세 11-04). {@code requestedOutputs}에 BLOCKS 필수.
	 */
	public record Request(String serviceJobId, int attemptNo, DocumentDomain documentDomain, String documentId,
						  long contentVersion, String noticeVersionId, AccessScope accessScope, FileRef file,
						  List<String> requestedOutputs, int parseSchemaMajor, String resultDelivery) {

		public static final List<String> BLOCKS_AND_UNITS = List.of("BLOCKS", "UNITS");
		public static final int PARSE_SCHEMA_MAJOR = 0;
		public static final String POLLING = "POLLING";

		public Request {
			requireUuid(serviceJobId, "serviceJobId");
			requireUuid(documentId, "documentId");
			if (attemptNo < 1 || contentVersion < 1) {
				throw new IllegalArgumentException("attemptNo·contentVersion은 1 이상이어야 합니다.");
			}
			Objects.requireNonNull(documentDomain, "documentDomain");
			Objects.requireNonNull(accessScope, "accessScope");
			Objects.requireNonNull(file, "file");
			requestedOutputs = List.copyOf(requestedOutputs);
			if (!requestedOutputs.contains("BLOCKS")) {
				throw new IllegalArgumentException("requestedOutputs에 BLOCKS가 필요합니다.");
			}
			if (documentDomain == DocumentDomain.NOTICE) {
				requireUuid(noticeVersionId, "noticeVersionId");
				if (!noticeVersionId.equals(accessScope.noticeVersionId()) || accessScope.companyId() != null) {
					throw new IllegalArgumentException("NOTICE 요청은 accessScope.noticeVersionId가 같고 companyId가 없어야 합니다.");
				}
			} else if (noticeVersionId != null || accessScope.companyId() == null) {
				throw new IllegalArgumentException("COMPANY 요청은 noticeVersionId가 null이고 accessScope.companyId가 필요합니다.");
			}
			if (!POLLING.equals(resultDelivery)) {
				throw new IllegalArgumentException("resultDelivery는 POLLING만 지원합니다.");
			}
		}

		/** 공고 문서 파싱 요청(BLOCKS·UNITS, parseSchemaMajor 0, POLLING). */
		public static Request notice(String serviceJobId, int attemptNo, String documentId, long contentVersion,
			String noticeVersionId, FileRef file) {
			return new Request(serviceJobId, attemptNo, DocumentDomain.NOTICE, documentId, contentVersion, noticeVersionId,
				new AccessScope(null, noticeVersionId), file, BLOCKS_AND_UNITS, PARSE_SCHEMA_MAJOR, POLLING);
		}

		/** 기업 문서 파싱 요청(BLOCKS·UNITS, parseSchemaMajor 0, POLLING). noticeVersionId 없음, accessScope.companyId 필수. */
		public static Request company(String serviceJobId, int attemptNo, String documentId, long contentVersion,
			String companyId, FileRef file) {
			return new Request(serviceJobId, attemptNo, DocumentDomain.COMPANY, documentId, contentVersion, null,
				new AccessScope(companyId, null), file, BLOCKS_AND_UNITS, PARSE_SCHEMA_MAJOR, POLLING);
		}
	}

	@JsonIgnoreProperties(ignoreUnknown = true)
	public record Accepted(String serviceJobId, String aiJobId, Integer attemptNo, String documentId,
						   Long contentVersion, String noticeVersionId, String fileHash, JobStatus status,
						   RequestDisposition requestDisposition, String requestHash, String pipelineVersion) {
	}

	@JsonIgnoreProperties(ignoreUnknown = true)
	public record JobError(String code, String message, String stage, Boolean retryable, Map<String, Object> details) {
	}

	@JsonIgnoreProperties(ignoreUnknown = true)
	public record Status(String serviceJobId, String aiJobId, Integer attemptNo, DocumentDomain documentDomain,
						 String documentId, Long contentVersion, String noticeVersionId, JobStatus status, String stage,
						 Map<String, Object> progress, Boolean resultAvailable, String parseResultId,
						 String resultContentSha256, DocumentStatus documentStatus, String resultExpiresAt,
						 Boolean resultExpired, Integer latestAttemptNo, Boolean cancelRequested, JobError error,
						 String pipelineVersion, String updatedAt) {
	}

	@JsonIgnoreProperties(ignoreUnknown = true)
	public record ErrorResponse(Boolean success, JobError error, Map<String, Object> meta) {
	}

	static void requireUuid(String value, String name) {
		if (value == null || !UUID_TEXT.matcher(value).matches()) {
			throw new IllegalArgumentException(name + "은(는) 소문자 UUID 문자열이어야 합니다.");
		}
	}
}
