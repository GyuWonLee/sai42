package a509.sai42.notice.attachment;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.procurement.attachment.AttachmentFileNames;
import a509.sai42.integration.procurement.attachment.NoticeAttachmentRole;
import a509.sai42.integration.procurement.attachment.NoticeAttachmentSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * 공고 첨부의 문서 등록: 003 DRAFT 아래 006 {@code document} PENDING 행과 032 {@code notice_attachment} 연결 행을 만든다.
 * 다운로드·저장(007·{@link NoticeAttachmentStorer})은 하지 않는다.
 *
 * <ul>
 *   <li><b>대상</b>: 원천 파일명과 URL이 모두 있는 규격서({@code ntceSpecDocUrl1~10}·{@code ntceSpecFileNm1~10})와
 *       URL이 있는 표준 공고서({@code stdNtceDocUrl}). 파일명 없는 규격서·URL 없는 규격서는 006 이름·상태 계약이 정해지지 않아
 *       만들지 않고 결과에 건너뛴 슬롯으로 남긴다(조용히 성공 처리하지 않음).</li>
 *   <li><b>표준 공고서</b>(2026-11-05): 원천에 파일명 필드가 없으므로 006 {@code original_name}(NOT NULL)에는 BE2 대체 이름
 *       {@link AttachmentFileNames#fallbackName}({@code 표준공고서})을 넣고, 032 {@code original_name}은 원천 값이 없으므로 NULL이다.
 *       006 {@code source_refs_json}에는 {@code /stdNtceDocUrl} 위치만 있어(파일명 위치 없음) 이름이 만든 값임을 알 수 있다.
 *       키: 006 {@code source_document_key} = {@code stdNtceDocUrl}, 032 {@code source_attachment_no} = {@code 0},
 *       {@code canonical_item_id} = {@code attachment/STANDARD_NOTICE/0}(slot 0 = {@code NoticeAttachmentSource} 표준 공고서 규칙).
 *       실제 파일명은 다운로드 응답 헤더에서 확인하며(저장 확장자), 006 이름은 바꾸지 않는다.</li>
 *   <li>값은 응답 원문 그대로(앞뒤 공백 제거·이름 정제 없음): 006 {@code original_name}·{@code source_url}, 032
 *       {@code original_name}·{@code source_url}. 역할은 원천 필드 위치로만 정한다(SPECIFICATION_ATTACHMENT).</li>
 *   <li>키: 006 {@code source_document_key} = 원천 필드 이름 {@code ntceSpecDocUrl{n}}({@code NoticeAttachmentSource} 기준),
 *       032 {@code source_attachment_no} = {@code n}, {@code canonical_item_id} = {@code attachment/SPECIFICATION_ATTACHMENT/{n}}
 *       (BE2 잠정 키, 024·025의 {@code organization/역할}·{@code amount/종류}와 같은 형식).</li>
 *   <li>006 {@code source_refs_json}: 목록 041 응답 항목 위치의 {@code /ntceSpecDocUrl{n}}·{@code /ntceSpecFileNm{n}}.
 *       download PENDING, extraction NOT_STARTED, ACTIVE.</li>
 *   <li>같은 버전 재기록: UNIQUE(버전, 키)로 기존 행을 두고 값이 같은지 확인한다. 다르면 덮어쓰지 않고 거절한다.</li>
 *   <li>003이 DRAFT일 때만 쓴다(FOR SHARE 후 확인, FINALIZED 하위 쓰기 금지). 호출자 트랜잭션(페이지 트랜잭션) 필수.</li>
 * </ul>
 */
@Component
public class NoticeDocumentRegistrar {

	static final String LIST_OPERATION = "getBidPblancListInfoServc";

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;

	public NoticeDocumentRegistrar(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * @param rawItem   목록 응답 item 원문(Jackson 일반 값)
	 * @param apiCallId 목록 041 호출
	 * @param itemIndex 응답 안 위치
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Result register(UUID revisionId, Map<String, Object> rawItem, UUID apiCallId, int itemIndex) {
		Objects.requireNonNull(revisionId, "revisionId");
		Objects.requireNonNull(rawItem, "rawItem");
		Objects.requireNonNull(apiCallId, "apiCallId");
		lockDraft(revisionId);
		NoticeAttachmentSlots slots = NoticeAttachmentSlots.of(rawItem);
		List<Registered> registered = new ArrayList<>();
		if (slots.standardNotice()) {
			String name = AttachmentFileNames.fallbackName(new NoticeAttachmentSource(NoticeAttachmentRole.STANDARD_NOTICE, 0,
				NoticeAttachmentSlots.STANDARD_NOTICE_FIELD, slots.standardNoticeUrl(), null)).name();
			registered.add(registerDocument(revisionId, 0, NoticeAttachmentRole.STANDARD_NOTICE,
				NoticeAttachmentSlots.STANDARD_NOTICE_FIELD, name, null, slots.standardNoticeUrl(),
				List.of(ref(apiCallId, itemIndex, NoticeAttachmentSlots.STANDARD_NOTICE_FIELD))));
		}
		for (NoticeAttachmentSlots.Spec spec : slots.specifications()) {
			registered.add(registerDocument(revisionId, spec.slot(), NoticeAttachmentRole.SPECIFICATION_ATTACHMENT,
				spec.documentKey(), spec.name(), spec.name(), spec.url(),
				List.of(ref(apiCallId, itemIndex, "ntceSpecDocUrl" + spec.slot()),
					ref(apiCallId, itemIndex, "ntceSpecFileNm" + spec.slot()))));
		}
		return new Result(List.copyOf(registered), slots.partialSpecs());
	}

	/**
	 * @param documentName   006 {@code original_name}(NOT NULL): 규격서는 원천 파일명, 표준 공고서는 BE2 대체 이름
	 * @param attachmentName 032 {@code original_name}: 원천 파일명. 원천에 없으면 null
	 */
	private Registered registerDocument(UUID revisionId, int slot, NoticeAttachmentRole role, String documentKey,
		String documentName, String attachmentName, String url, List<Map<String, Object>> refs) {
		String itemId = "attachment/" + role.name() + "/" + slot;
		MapSqlParameterSource params = new MapSqlParameterSource().addValue("rev", revisionId)
			.addValue("key", documentKey).addValue("role", role.name())
			.addValue("name", documentName).addValue("attachmentName", attachmentName).addValue("url", url)
			.addValue("refs", jsonMapper.writeValueAsString(refs))
			.addValue("itemId", itemId).addValue("no", String.valueOf(slot));
		List<UUID> inserted = jdbc.queryForList("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status)
			VALUES (:id, :rev, :key, :role, :name, :url, CAST(:refs AS jsonb), 'PENDING', 'NOT_STARTED', 'ACTIVE')
			ON CONFLICT (opportunity_revision_id, source_document_key) DO NOTHING
			RETURNING id
			""", params.addValue("id", IdGenerator.newId()), UUID.class);
		boolean created = !inserted.isEmpty();
		UUID documentId = created ? inserted.getFirst() : existingDocument(params);
		jdbc.update("""
			INSERT INTO notice_attachment (id, opportunity_revision_id, document_id, source_attachment_no, attachment_role,
			                               original_name, source_url, canonical_item_id)
			VALUES (:attachmentId, :rev, :documentId, :no, :role, CAST(:attachmentName AS text), :url, :itemId)
			ON CONFLICT (opportunity_revision_id, canonical_item_id) DO NOTHING
			""", params.addValue("attachmentId", IdGenerator.newId()).addValue("documentId", documentId));
		Integer same = jdbc.queryForObject("""
			SELECT count(*) FROM notice_attachment
			WHERE opportunity_revision_id = :rev AND canonical_item_id = :itemId AND document_id = :documentId
			  AND source_attachment_no = :no AND attachment_role = :role
			  AND original_name IS NOT DISTINCT FROM CAST(:attachmentName AS text) AND source_url = :url
			""", params, Integer.class);
		if (same == null || same != 1) {
			throw new IllegalStateException("같은 공고 버전의 첨부 연결 행이 다른 값으로 이미 있습니다: " + itemId);
		}
		return new Registered(slot, documentId, created);
	}

	// 기존 006 행이 같은 값인지 확인한다. 다르면 덮어쓰지 않고 거절한다
	private UUID existingDocument(MapSqlParameterSource params) {
		List<UUID> same = jdbc.queryForList("""
			SELECT id FROM document
			WHERE opportunity_revision_id = :rev AND source_document_key = :key AND document_role = :role
			  AND original_name = :name AND source_url IS NOT DISTINCT FROM :url
			""", params, UUID.class);
		if (same.size() != 1) {
			throw new IllegalStateException("같은 공고 버전의 문서 행이 다른 값으로 이미 있습니다: " + params.getValue("key"));
		}
		return same.getFirst();
	}

	private void lockDraft(UUID revisionId) {
		List<String> status = jdbc.queryForList(
			"SELECT revision_status FROM opportunity_revision WHERE id = :id FOR SHARE",
			new MapSqlParameterSource("id", revisionId), String.class);
		if (status.isEmpty()) {
			throw new IllegalArgumentException("공고 버전이 없습니다: " + revisionId);
		}
		if (!"DRAFT".equals(status.getFirst())) {
			throw new IllegalStateException("확정된 공고 버전에는 문서를 등록할 수 없습니다: " + revisionId);
		}
	}

	private static Map<String, Object> ref(UUID apiCallId, int itemIndex, String field) {
		Map<String, Object> ref = new LinkedHashMap<>();
		ref.put("schema_version", 1);
		ref.put("api_call_id", apiCallId.toString());
		ref.put("record_locator", "/response/body/items/" + itemIndex);
		ref.put("source_field_path", "/" + field);
		ref.put("source_system", "G2B");
		ref.put("operation_name", LIST_OPERATION);
		ref.put("item_index", itemIndex);
		return ref;
	}

	/** @param created 이번에 006 행을 새로 만들었으면 true */
	public record Registered(int slot, UUID documentId, boolean created) {
	}

	/**
	 * @param skippedSlots 파일명·URL 중 하나만 있어 이번 범위에서 등록하지 않은 규격서 번호(계약 미정)
	 */
	public record Result(List<Registered> registered, List<Integer> skippedSlots) {
	}
}
