package a509.sai42.analysis.input;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import a509.sai42.common.domain.DataBasis;

/**
 * BE1 056 근거 고정 본문({@code CompanyProfileQueryService.findRevisionEvidence}, BE1 11-08 구현 {@code RevisionEvidence})의 BE3 소비 형태.
 * BE1 응답 한 항목을 그대로 옮긴다: {@code {revisionEvidenceId, status(FOUND|NOT_FOUND), content}}.
 * <ul>
 *   <li>범위 밖 ID는 빠지지 않고 {@code NOT_FOUND}·{@code content=null}로 온다. BE3는 사용하지 않는다.</li>
 *   <li>{@code canonicalText}는 BE1이 해시에 넣은 문자열 그대로({@code field \n scope JSON \n value JSON}, scope·value는 확정 때 DB jsonb 텍스트라
 *       키 순서·공백 포함). BE3는 다시 만들지 않고 {@code sha256(UTF-8(canonicalText)) = evidenceHash}만 확인한다.
 *       11-08 이전 옛 행 중 해시 입력을 되찾지 못한 것은 null이며 "검증 불가"로 분리한다.</li>
 *   <li>{@code scope}·{@code value}·{@code source.location}은 BE1에서 JSON 객체로 온다. 어댑터가 JSON 텍스트로 옮겨 해석·표시에만 쓴다.</li>
 *   <li>위치·원문 조각은 해시에 들어가지 않는다. 055·056은 수정·삭제가 거절되는 행이라 같은 ID의 본문·위치는 바뀌지 않는다.</li>
 *   <li>BLOCKED 근거도 내용은 FOUND로 온다. 사용 가능 여부는 {@code findEvidenceAvailability}·SQL 근거 판정으로 따로 본다.</li>
 * </ul>
 */
public record FixedRevisionEvidence(UUID revisionEvidenceId, Status status, Content content) {

	/** BE1 상한(6.12D와 같음). */
	public static final int MAX_IDS = 100;

	public enum Status { FOUND, NOT_FOUND }

	public enum Kind { PUBLIC_SOURCE, MEMBER_INPUT, DOCUMENT_REVIEW }

	/**
	 * @param scopeJson     BE1 scope 객체의 JSON 텍스트(해석용)
	 * @param valueJson     BE1 value의 JSON 텍스트(해석용)
	 * @param canonicalText 해시 입력 그대로. 옛 행은 null(검증 불가)
	 */
	public record Content(String evidenceType, String title, String field, String scopeJson, String valueJson, String canonicalText,
						  String evidenceHash, Source source) {
		public Content {
			Objects.requireNonNull(source, "source");
			if (blank(evidenceType) || blank(field) || scopeJson == null || valueJson == null || blank(evidenceHash)) {
				throw new IllegalArgumentException("Evidence type, field, scope, value and hash are required");
			}
		}
	}

	/**
	 * @param sourceCode   공개 원천만(6.9 sourceType)
	 * @param observedAt   공개 원천만
	 * @param itemId       회원 입력·문서 확인(050 item_id)
	 * @param documentId   문서 확인만
	 * @param extractionId 문서 확인만
	 * @param locationJson 문서 확인, AI 위치 JSON 텍스트. 없으면 null
	 * @param sourceText   문서 확인, 원문 조각. 없으면 null
	 */
	public record Source(Kind kind, String sourceCode, Instant observedAt, UUID itemId, UUID documentId, UUID extractionId,
						 String locationJson, String sourceText) {
		public Source {
			Objects.requireNonNull(kind, "source.kind");
		}
	}

	/**
	 * @param verified     해시까지 확인한 FOUND 근거(요청 순서)
	 * @param notFound     범위 밖 ID. 분석 입력에 쓰지 않는다
	 * @param unverifiable 옛 행이라 해시 입력이 없는 ID. 분석 입력에 쓰지 않는다
	 */
	public record Verified(List<FixedRevisionEvidence> verified, Set<UUID> notFound, Set<UUID> unverifiable) {
		public Verified {
			verified = List.copyOf(verified);
			notFound = Set.copyOf(notFound);
			unverifiable = Set.copyOf(unverifiable);
		}
	}

	public FixedRevisionEvidence {
		Objects.requireNonNull(revisionEvidenceId, "revisionEvidenceId");
		Objects.requireNonNull(status, "status");
		if ((status == Status.FOUND) != (content != null)) {
			throw new IllegalArgumentException("FOUND requires content and NOT_FOUND has none");
		}
	}

	/**
	 * 요청 순서·중복 제거·상한, 응답 순서·짝, 해시, 종류별 필수 칸과 근거 범위를 검사한다.
	 * 범위 밖·검증 불가 근거는 따로 모으고, 계약 위반(순서·짝·해시 불일치·칸 누락·범위 위반)은 응답 전체를 거절한다.
	 *
	 * @param requested 요청한 {@code revisionEvidenceIds}(중복 허용, 첫 등장 순서가 기준)
	 * @throws IllegalArgumentException 요청이 비었거나 상한을 넘음
	 * @throws IllegalStateException    응답이 계약과 다름
	 */
	public static Verified verify(DataBasis basis, List<UUID> requested, List<FixedRevisionEvidence> response) {
		Objects.requireNonNull(basis);
		List<UUID> ids = new ArrayList<>(new LinkedHashSet<>(Objects.requireNonNull(requested)));
		if (ids.isEmpty() || ids.size() > MAX_IDS || ids.contains(null)) {
			throw new IllegalArgumentException("1.." + MAX_IDS + " distinct revision evidence ids are required");
		}
		if (response == null || response.size() != ids.size()) {
			throw new IllegalStateException("Incomplete evidence text response");
		}
		List<FixedRevisionEvidence> verified = new ArrayList<>();
		Set<UUID> notFound = new LinkedHashSet<>(), unverifiable = new LinkedHashSet<>();
		for (int i = 0; i < ids.size(); i++) {
			FixedRevisionEvidence value = response.get(i);
			if (value == null || !ids.get(i).equals(value.revisionEvidenceId())) {
				throw new IllegalStateException("Evidence text response order or identity mismatch");
			}
			if (value.status() == Status.NOT_FOUND) {
				notFound.add(value.revisionEvidenceId());
				continue;
			}
			value.verifyScope(basis);
			if (value.content().canonicalText() == null) {
				unverifiable.add(value.revisionEvidenceId());
				continue;
			}
			value.verifyHash();
			verified.add(value);
		}
		return new Verified(verified, notFound, unverifiable);
	}

	private void verifyHash() {
		String text = content.canonicalText(), hash = content.evidenceHash();
		if (!hash.matches("[0-9a-f]{64}") || !hash.equals(sha256(text))) {
			throw new IllegalStateException("Evidence hash does not cover the canonical text: " + revisionEvidenceId);
		}
		// BE1: field는 이 버전에서 쓴 항목 이름 = canonicalText 첫 줄
		if (!text.startsWith(content.field() + "\n")) {
			throw new IllegalStateException("Canonical text belongs to another field: " + revisionEvidenceId);
		}
	}

	private void verifyScope(DataBasis basis) {
		Source source = content.source();
		boolean document = source.documentId() != null || source.extractionId() != null || source.locationJson() != null
			|| source.sourceText() != null;
		switch (source.kind()) {
			case PUBLIC_SOURCE -> {
				if (blank(source.sourceCode()) || source.observedAt() == null || source.itemId() != null || document) {
					throw new IllegalStateException("Public source evidence requires sourceCode/observedAt only: " + revisionEvidenceId);
				}
			}
			case MEMBER_INPUT -> {
				if (source.itemId() == null || document || source.sourceCode() != null) {
					throw new IllegalStateException("Member input evidence requires itemId only: " + revisionEvidenceId);
				}
			}
			case DOCUMENT_REVIEW -> {
				if (source.itemId() == null || source.documentId() == null || source.extractionId() == null || source.sourceCode() != null) {
					throw new IllegalStateException("Document evidence requires itemId/documentId/extractionId: " + revisionEvidenceId);
				}
			}
		}
		// 회원 입력·문서 근거는 공개 범위에서 FOUND로 오면 안 된다(BE1은 NOT_FOUND로 준다)
		if (basis == DataBasis.PUBLIC_ONLY && source.kind() != Kind.PUBLIC_SOURCE) {
			throw new IllegalStateException("Member evidence returned for PUBLIC_ONLY: " + revisionEvidenceId);
		}
	}

	static String sha256(String text) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static boolean blank(String value) {
		return value == null || value.isBlank();
	}
}
