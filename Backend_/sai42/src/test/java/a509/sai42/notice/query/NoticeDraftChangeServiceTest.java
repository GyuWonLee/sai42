package a509.sai42.notice.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.notice.query.NoticeDraftChangeService.DocumentChange;
import a509.sai42.notice.query.NoticeDraftChangeService.DraftChanges;
import a509.sai42.notice.query.NoticeHistoryService.FieldChange;
import a509.sai42.support.IntegrationTest;

/** 정정 DRAFT 변경 조회(BE3 내부 포트)를 실제 DB로 확인한다. */
@IntegrationTest
class NoticeDraftChangeServiceTest {

	private static final Instant T = Instant.parse("2026-11-07T01:00:00Z");

	@Autowired
	NoticeDraftChangeService service;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	a509.sai42.reanalysis.api.NoticeDraftChangeSource port;

	@Test
	void BE3_포트는_같은_비교를_포트_모양으로_준다() {
		UUID notice = opportunity("ANNOUNCEMENT", "");
		UUID v1 = revision(notice, 1, "용역", payload("1000"), "FINALIZED", null);
		UUID v2 = revision(notice, 2, "용역", payload("1200"), "DRAFT", null);
		document(v1, "ntceSpecDocUrl1", "SPECIFICATION_ATTACHMENT", "h-1");
		document(v2, "ntceSpecDocUrl1", "SPECIFICATION_ATTACHMENT", "h-2");

		var comparison = port.compare(notice);

		assertThat(comparison.publishedVersionId()).isEqualTo(v1);
		assertThat(comparison.draftVersionId()).isEqualTo(v2);
		assertThat(comparison.fields()).singleElement().satisfies(f -> {
			assertThat(f.itemId()).isEqualTo("amount/ESTIMATED_PRICE");
			assertThat(f.before().asString()).isEqualTo("1000");
			assertThat(f.after().asString()).isEqualTo("1200");
		});
		assertThat(comparison.documents()).singleElement().satisfies(d -> assertThat(d.change())
			.isEqualTo(a509.sai42.reanalysis.api.NoticeDraftChangeSource.Change.REPLACED));
		assertThat(comparison.documentsComparable()).isTrue();
	}

	@Test
	void BE3_포트는_기관_항목만_code_name_객체로_주고_화면_비교는_문자열_그대로다() {
		UUID notice = opportunity("ANNOUNCEMENT", "");
		UUID v1 = revision(notice, 1, "용역", orgPayload("1230000", "조달청", "B001", "수요기관"), "FINALIZED", null);
		// 공고 기관은 이름만 바뀜, 수요 기관은 코드가 바뀜
		UUID v2 = revision(notice, 2, "용역", orgPayload("1230000", "조달청(본청)", "B002", "수요기관"), "DRAFT", null);

		var comparison = port.compare(notice);

		assertThat(comparison.draftVersionId()).isEqualTo(v2);
		var byItem = new java.util.HashMap<String, a509.sai42.reanalysis.api.NoticeDraftChangeSource.FieldChange>();
		comparison.fields().forEach(f -> byItem.put(f.itemId(), f));
		var noticeAgency = byItem.get("organization/NOTICE_AGENCY");
		assertThat(noticeAgency.before().isObject()).isTrue();
		assertThat(noticeAgency.before().get("code").asString()).isEqualTo("1230000");
		assertThat(noticeAgency.before().get("name").asString()).isEqualTo("조달청");
		assertThat(noticeAgency.after().get("code").asString()).isEqualTo("1230000");
		assertThat(noticeAgency.after().get("name").asString()).isEqualTo("조달청(본청)");
		var demandAgency = byItem.get("organization/DEMAND_AGENCY");
		assertThat(demandAgency.before().get("code").asString()).isEqualTo("B001");
		assertThat(demandAgency.after().get("code").asString()).isEqualTo("B002");
		assertThat(v1).isNotNull();

		// 화면 정정 비교(서비스)는 그대로 "이름 (코드)" 문자열
		DraftChanges changes = service.draftChanges(notice);
		assertThat(changes.fields()).filteredOn(f -> f.itemId().equals("organization/NOTICE_AGENCY")).singleElement()
			.satisfies(f -> assertThat(f.after()).isEqualTo("조달청(본청) (1230000)"));
	}

	private static String orgPayload(String noticeCode, String noticeName, String demandCode, String demandName) {
		return """
			{"organization/NOTICE_AGENCY":{"value":{"code":"%s","name":"%s"},"parse_status":"SUCCEEDED"},
			 "organization/DEMAND_AGENCY":{"value":{"code":"%s","name":"%s"},"parse_status":"SUCCEEDED"}}
			""".formatted(noticeCode, noticeName, demandCode, demandName);
	}

	@Test
	void 공개_버전과_최신_DRAFT의_항목_차이와_첨부_추가_삭제_교체를_준다() {
		UUID notice = opportunity("ANNOUNCEMENT", "");
		UUID v1 = revision(notice, 1, "용역", payload("1000"), "FINALIZED", null);
		UUID v2 = revision(notice, 2, "용역(정정)", payload("1200"), "DRAFT", null);
		document(v1, "stdNtceDocUrl", "STANDARD_NOTICE", "h-std");
		document(v1, "ntceSpecDocUrl1", "SPECIFICATION_ATTACHMENT", "h-spec1");
		document(v1, "ntceSpecDocUrl2", "SPECIFICATION_ATTACHMENT", "h-spec2");
		document(v2, "stdNtceDocUrl", "STANDARD_NOTICE", "h-std");
		document(v2, "ntceSpecDocUrl1", "SPECIFICATION_ATTACHMENT", "h-spec1-new");
		document(v2, "ntceSpecDocUrl3", "SPECIFICATION_ATTACHMENT", "h-spec3");

		DraftChanges changes = service.draftChanges(notice);

		assertThat(changes.publishedVersionId()).isEqualTo(v1);
		assertThat(changes.comparedBaseVersionId()).isEqualTo(v1);
		assertThat(changes.draftVersionId()).isEqualTo(v2);
		assertThat(changes.fields()).extracting(FieldChange::itemId).containsExactly("title", "amount/ESTIMATED_PRICE");
		assertThat(changes.documents()).extracting(DocumentChange::change, DocumentChange::sourceDocumentKey)
			.containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple("REPLACED", "ntceSpecDocUrl1"),
				org.assertj.core.groups.Tuple.tuple("REMOVED", "ntceSpecDocUrl2"),
				org.assertj.core.groups.Tuple.tuple("ADDED", "ntceSpecDocUrl3"));
		assertThat(changes.documentsComparable()).isTrue();
	}

	/**
	 * BE3 공유 표본(11-06): 정정 DRAFT가 FINALIZED 된 직후에는 새 공개 버전이 기준이 되고 비교할 DRAFT가 없다.
	 * 신청 단위도 최종화 TX에서 새 단위 버전(부모 = 새 공고 버전)이 생기므로 같은 모양이다.
	 */
	@Test
	void 정정_DRAFT가_FINALIZED_된_직후에는_새_공개_버전_기준으로_DRAFT_없음과_빈_변경을_준다() {
		UUID notice = opportunity("ANNOUNCEMENT", "");
		UUID v1 = revision(notice, 1, "용역", payload("1000"), "FINALIZED", null);
		UUID unit = opportunity("APPLICATION_UNIT", "DEFAULT");
		revision(unit, 1, "용역", payload("1000"), "FINALIZED", v1);
		UUID v2 = revision(notice, 2, "용역", payload("1200"), "DRAFT", null);
		document(v1, "ntceSpecDocUrl1", "SPECIFICATION_ATTACHMENT", "h-1");
		document(v2, "ntceSpecDocUrl1", "SPECIFICATION_ATTACHMENT", "h-2");
		assertThat(port.compare(notice).draftVersionId()).isEqualTo(v2);
		assertThat(port.compare(unit).draftVersionId()).isEqualTo(v2);

		// 최종화: 공고 v2 FINALIZED + 같은 TX에서 단위 버전 2(부모 v2)
		jdbc.update("UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = ? WHERE id = ?",
			Timestamp.from(T.plusSeconds(10)), v2);
		UUID unitV2 = revision(unit, 2, "용역", payload("1200"), "FINALIZED", v2);

		var afterNotice = port.compare(notice);
		assertThat(afterNotice.publishedVersionId()).isEqualTo(v2);
		assertThat(afterNotice.draftVersionId()).isNull();
		assertThat(afterNotice.fields()).isEmpty();
		assertThat(afterNotice.documents()).isEmpty();
		assertThat(afterNotice.documentsComparable()).isTrue();
		var afterUnit = port.compare(unit);
		assertThat(afterUnit.publishedVersionId()).isEqualTo(unitV2);
		assertThat(afterUnit.draftVersionId()).isNull();
		assertThat(afterUnit.fields()).isEmpty();

		// 다음 정정 DRAFT가 오면 새 공개 버전(v2)과 비교한다
		UUID v3 = revision(notice, 3, "용역", payload("1300"), "DRAFT", null);
		var next = port.compare(unit);
		assertThat(next.draftVersionId()).isEqualTo(v3);
		assertThat(next.fields()).singleElement().satisfies(f -> {
			assertThat(f.before().asString()).isEqualTo("1200");
			assertThat(f.after().asString()).isEqualTo("1300");
		});
	}

	@Test
	void 해시가_없는_첨부가_있으면_비교_불가로_구분하고_DRAFT가_없으면_빈_변경이다() {
		UUID notice = opportunity("ANNOUNCEMENT", "");
		UUID v1 = revision(notice, 1, "용역", payload("1000"), "FINALIZED", null);
		document(v1, "stdNtceDocUrl", "STANDARD_NOTICE", "h-std");
		assertThat(service.draftChanges(notice).draftVersionId()).isNull();
		assertThat(service.draftChanges(notice).fields()).isEmpty();

		UUID v2 = revision(notice, 2, "용역", payload("1000"), "DRAFT", null);
		document(v2, "stdNtceDocUrl", "STANDARD_NOTICE", null);
		DraftChanges changes = service.draftChanges(notice);
		assertThat(changes.draftVersionId()).isEqualTo(v2);
		assertThat(changes.fields()).isEmpty();
		assertThat(changes.documents()).isEmpty();
		assertThat(changes.documentsComparable()).isFalse();
	}

	@Test
	void 신청_단위는_그_단위_공개_버전과_부모_공고의_최신_DRAFT를_비교한다() {
		UUID notice = opportunity("ANNOUNCEMENT", "");
		UUID v1 = revision(notice, 1, "용역", payload("1000"), "FINALIZED", null);
		UUID draft = revision(notice, 2, "용역", payload("900"), "DRAFT", null);
		UUID unit = opportunity("APPLICATION_UNIT", "DEFAULT");
		UUID unitVersion = revision(unit, 1, "용역", payload("1000"), "FINALIZED", v1);

		DraftChanges changes = service.draftChanges(unit);

		assertThat(changes.publishedVersionId()).isEqualTo(unitVersion);
		assertThat(changes.comparedBaseVersionId()).isEqualTo(v1);
		assertThat(changes.draftVersionId()).isEqualTo(draft);
		assertThat(changes.fields()).extracting(FieldChange::after).containsExactly("900");
	}

	@Test
	void 없는_공고는_404_공개_버전이_없으면_409다() {
		assertThatThrownBy(() -> service.draftChanges(IdGenerator.newId())).isInstanceOf(BusinessException.class)
			.extracting(e -> ((BusinessException) e).getErrorCode().status().value()).isEqualTo(404);
		UUID notice = opportunity("ANNOUNCEMENT", "");
		revision(notice, 1, "용역", payload("1"), "DRAFT", null);
		assertThatThrownBy(() -> service.draftChanges(notice)).isInstanceOf(BusinessException.class)
			.extracting(e -> ((BusinessException) e).getErrorCode().status().value()).isEqualTo(409);
	}

	@Test
	void 기관_값_객체가_없는_옛_결과도_빈_값으로_받는다() {
		DraftChanges legacy = new DraftChanges(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null,
			java.util.List.of(), java.util.List.of(), true, null);
		assertThat(legacy.organizations()).isEmpty();
	}

	// ---- 도우미 ----

	private static String payload(String price) {
		return "{\"amount/ESTIMATED_PRICE\":{\"value\":\"" + price + "\",\"parse_status\":\"SUCCEEDED\"}}";
	}

	private UUID opportunity(String unitType, String unitKey) {
		UUID id = IdGenerator.newId();
		String key = "R26DF" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', ?, ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), unitType, key, unitKey);
		return id;
	}

	private UUID revision(UUID opportunityId, int no, String title, String payload, String status, UUID parent) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at, parent_opportunity_revision_id)
			VALUES (?, ?, ?, '000', ?, 'test', 'test', ?, ?, CAST(? AS jsonb), '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?, ?)
			""", id, opportunityId, no, title, "in-" + id, "cn-" + id, payload, status,
			"FINALIZED".equals(status) ? Timestamp.from(T.plusSeconds(no)) : null, parent);
		return id;
	}

	private void document(UUID revisionId, String key, String role, String hash) {
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status, content_hash)
			VALUES (?, ?, ?, ?, 'f', 'https://www.g2b.go.kr/f', '[]'::jsonb, 'PENDING', 'NOT_STARTED', 'ACTIVE', ?)
			""", IdGenerator.newId(), revisionId, key, role, hash);
	}
}
