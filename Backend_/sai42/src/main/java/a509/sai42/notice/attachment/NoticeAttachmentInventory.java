package a509.sai42.notice.attachment;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.notice.version.NoticeInputComponents;
import tools.jackson.databind.json.JsonMapper;

/**
 * 공고 버전(003)의 첨부 목록 수집·해석이 끝났는지 판정한다(DB-02 판단표 F5a, BE3 회신 2026-11-04). 쓰지 않는다.
 *
 * <p><b>근거</b>: 새 저장소 없이 이미 봉인된 입력에서 다시 계산한다. 003 {@code input_source_refs_json}의 목록 항목 위치
 * (041 {@code api_call_id}·{@code item_index}) → 041 {@code response_text} 원문의 {@code response.body.items[i]} →
 * 003 input_components {@code list_item.content_sha256}과 같은 item인지 확인 → {@link NoticeAttachmentSlots}로 슬롯을 다시
 * 계산해 006 ACTIVE 행과 대조한다.</p>
 *
 * <ul>
 *   <li>완료: 해시가 맞고, 등록 대상 규격서가 모두 006에 있고, 006에 슬롯 밖 문서가 없고, 건너뛴 슬롯이 없음.
 *       표준 공고서는 URL이 있으면 006 등록 대상(2026-11-05부터, {@code stdNtceDocUrl} 키)이다.
 *       첨부 0건은 슬롯이 하나도 없을 때만 완료다.</li>
 *   <li>041 원문은 비밀 쿼리 값이 가려진 채 저장된다({@code SensitiveDataMasker}). item 안에 가려진 값이 있으면 해시가 달라져
 *       {@link IssueCode#LIST_ITEM_HASH_MISMATCH}로 미완료가 된다(완료로 잘못 보지 않는 쪽).</li>
 *   <li>다운로드 끝 상태(F5)·해시 일치(F6)는 이 클래스가 보지 않는다. 등록 여부만 본다.</li>
 *   <li>호출: 최종화 처리 단위가 002 → 003 잠금 아래에서 부른다(F0). 2026-11-04 현재 호출 경로 없음.</li>
 * </ul>
 */
@Component
public class NoticeAttachmentInventory {

	private static final String ITEM_LOCATOR = "/response/body/items/";

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;

	public NoticeAttachmentInventory(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	public Result check(UUID revisionId) {
		Objects.requireNonNull(revisionId, "revisionId");
		MapSqlParameterSource params = new MapSqlParameterSource("rev", revisionId);
		List<Map<String, Object>> revisions = jdbc.queryForList("""
			SELECT input_source_refs_json::text AS refs,
			       input_components_json -> 'components' -> 'list_item' ->> 'status' AS list_status,
			       input_components_json -> 'components' -> 'list_item' ->> 'content_sha256' AS list_sha
			FROM opportunity_revision WHERE id = :rev
			""", params);
		if (revisions.isEmpty()) {
			throw new IllegalArgumentException("공고 버전이 없습니다: " + revisionId);
		}
		Map<String, Object> revision = revisions.getFirst();
		if (!"COLLECTED".equals(revision.get("list_status"))) {
			return Result.incomplete(revisionId, new Issue(IssueCode.LIST_ITEM_NOT_COLLECTED, null));
		}
		List<ItemRef> refs = listItemRefs((String) revision.get("refs"));
		if (refs.size() != 1) {
			return Result.incomplete(revisionId, new Issue(IssueCode.SOURCE_REF_MISSING, "목록 항목 위치 " + refs.size() + "개"));
		}
		Map<String, Object> rawItem = rawItem(refs.getFirst());
		if (rawItem == null) {
			return Result.incomplete(revisionId, new Issue(IssueCode.RAW_ITEM_MISSING, refs.getFirst().toString()));
		}
		if (!NoticeInputComponents.listItemSha256(rawItem).equals(revision.get("list_sha"))) {
			return Result.incomplete(revisionId, new Issue(IssueCode.LIST_ITEM_HASH_MISMATCH, null));
		}

		NoticeAttachmentSlots slots = NoticeAttachmentSlots.of(rawItem);
		List<Issue> issues = new ArrayList<>();
		for (int slot : slots.partialSpecs()) {
			issues.add(new Issue(IssueCode.PARTIAL_SPEC_SLOT, "ntceSpecDocUrl" + slot));
		}
		Set<String> registered = new TreeSet<>(jdbc.queryForList("""
			SELECT source_document_key FROM document WHERE opportunity_revision_id = :rev AND document_status = 'ACTIVE'
			""", params, String.class));
		Set<String> expected = new TreeSet<>();
		if (slots.standardNotice()) {
			expected.add(NoticeAttachmentSlots.STANDARD_NOTICE_FIELD);
			if (!registered.contains(NoticeAttachmentSlots.STANDARD_NOTICE_FIELD)) {
				issues.add(new Issue(IssueCode.STANDARD_NOTICE_NOT_REGISTERED, NoticeAttachmentSlots.STANDARD_NOTICE_FIELD));
			}
		}
		for (NoticeAttachmentSlots.Spec spec : slots.specifications()) {
			expected.add(spec.documentKey());
			if (!registered.contains(spec.documentKey())) {
				issues.add(new Issue(IssueCode.SPEC_NOT_REGISTERED, spec.documentKey()));
			}
		}
		for (String key : registered) {
			if (!expected.contains(key)) {
				issues.add(new Issue(IssueCode.UNEXPECTED_DOCUMENT, key));
			}
		}
		return new Result(revisionId, issues.isEmpty(), expected.size(), issues);
	}

	/**
	 * 이 버전이 봉인한 목록 항목 원문(041 {@code response.body.items[i]}). 위치가 하나가 아니거나, 원문이 없거나(보관 기한 지남 등),
	 * 봉인 해시와 다르면 빈 값. 공고 범위 분류(NTC-002) 입력용.
	 */
	public Optional<SourceItem> listItem(UUID revisionId) {
		List<Map<String, Object>> revisions = jdbc.queryForList("""
			SELECT input_source_refs_json::text AS refs,
			       input_components_json -> 'components' -> 'list_item' ->> 'status' AS list_status,
			       input_components_json -> 'components' -> 'list_item' ->> 'content_sha256' AS list_sha
			FROM opportunity_revision WHERE id = :rev
			""", new MapSqlParameterSource("rev", revisionId));
		if (revisions.isEmpty() || !"COLLECTED".equals(revisions.getFirst().get("list_status"))) {
			return Optional.empty();
		}
		List<ItemRef> refs = listItemRefs((String) revisions.getFirst().get("refs"));
		if (refs.size() != 1) {
			return Optional.empty();
		}
		Map<String, Object> rawItem = rawItem(refs.getFirst());
		if (rawItem == null || !NoticeInputComponents.listItemSha256(rawItem).equals(revisions.getFirst().get("list_sha"))) {
			return Optional.empty();
		}
		return Optional.of(new SourceItem(refs.getFirst().apiCallId(), refs.getFirst().itemIndex(), rawItem));
	}

	/** 봉인된 목록 항목 원문과 그 위치(041 호출·항목 순번). */
	public record SourceItem(UUID apiCallId, int itemIndex, Map<String, Object> item) {
	}

	private List<ItemRef> listItemRefs(String refsJson) {
		List<ItemRef> refs = new ArrayList<>();
		Object parsed = refsJson == null ? null : jsonMapper.readValue(refsJson, Object.class);
		if (!(parsed instanceof List<?> list)) {
			return refs;
		}
		for (Object element : list) {
			if (element instanceof Map<?, ?> ref
				&& NoticeDocumentRegistrar.LIST_OPERATION.equals(ref.get("operation_name"))
				&& ref.get("record_locator") instanceof String locator && locator.startsWith(ITEM_LOCATOR)
				&& ref.get("api_call_id") instanceof String apiCallId && ref.get("item_index") instanceof Number index) {
				ItemRef item = new ItemRef(UUID.fromString(apiCallId), index.intValue());
				if (!refs.contains(item)) {
					refs.add(item);
				}
			}
		}
		return refs;
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> rawItem(ItemRef ref) {
		List<String> texts = jdbc.queryForList("SELECT response_text FROM api_call WHERE id = :id",
			new MapSqlParameterSource("id", ref.apiCallId()), String.class);
		if (texts.isEmpty() || texts.getFirst() == null) {
			return null;
		}
		Object root;
		try {
			root = jsonMapper.readValue(texts.getFirst(), Map.class);
		} catch (RuntimeException e) {
			return null;
		}
		Object items = root instanceof Map<?, ?> r && r.get("response") instanceof Map<?, ?> response
			&& response.get("body") instanceof Map<?, ?> body ? body.get("items") : null;
		if (!(items instanceof List<?> list) || ref.itemIndex() < 0 || ref.itemIndex() >= list.size()) {
			return null;
		}
		return list.get(ref.itemIndex()) instanceof Map<?, ?> item ? (Map<String, Object>) item : null;
	}

	private record ItemRef(UUID apiCallId, int itemIndex) {
	}

	public enum IssueCode {
		/** 003 list_item이 COLLECTED가 아님 */
		LIST_ITEM_NOT_COLLECTED,
		/** 003 입력 출처에 목록 항목 위치가 없거나 여러 개 */
		SOURCE_REF_MISSING,
		/** 041 원문이 없거나 그 위치에 item이 없음 */
		RAW_ITEM_MISSING,
		/** 041 원문 item이 003 list_item 해시와 다름(마스킹 포함) */
		LIST_ITEM_HASH_MISMATCH,
		/** 규격서 파일명·URL 중 하나만 있음(등록 계약 미정) */
		PARTIAL_SPEC_SLOT,
		/** 표준 공고서 URL이 있는데 006에 등록되지 않음 */
		STANDARD_NOTICE_NOT_REGISTERED,
		/** 등록 대상 규격서가 006에 없음 */
		SPEC_NOT_REGISTERED,
		/** 006에 원천 슬롯으로 설명되지 않는 문서가 있음 */
		UNEXPECTED_DOCUMENT
	}

	public record Issue(IssueCode code, String detail) {
	}

	/**
	 * @param complete           첨부 목록 해석 완료(F5a 충족)
	 * @param expectedDocuments 원천 슬롯으로 계산한 등록 대상 규격서 수(완료이고 0이면 정상 첨부 0건)
	 */
	public record Result(UUID revisionId, boolean complete, int expectedDocuments, List<Issue> issues) {

		public Result {
			issues = List.copyOf(issues);
		}

		static Result incomplete(UUID revisionId, Issue issue) {
			return new Result(revisionId, false, 0, List.of(issue));
		}
	}
}
