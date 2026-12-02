package a509.sai42.analysis.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import a509.sai42.analysis.eligibility.StructuredEligibilityService;
import a509.sai42.analysis.input.CompanyAnalysisInputAssembler;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.support.IntegrationTest;

/** 공고 금액 읽기(11-17): BE2 025 notice_amount 원천 값, 나라장터 통화 KRW 규칙, 신청 단위는 부모 공고 버전 금액. */
@IntegrationTest
class OperationalApprovedAssemblerNoticeAmountsIntegrationTest {

	private static final Instant T = Instant.parse("2026-11-01T00:00:00Z");

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	NamedParameterJdbcTemplate named;

	OperationalApprovedAssembler assembler() {
		return new OperationalApprovedAssembler(named, mock(CompanyAnalysisInputAssembler.class), mock(StructuredEligibilityService.class),
			(c, p, r) -> null, c -> List.of());
	}

	@Test
	void 금액_유형별로_읽고_통화가_비면_나라장터는_KRW다() {
		UUID revision = revision(null);
		amount(revision, "ESTIMATED_PRICE", new BigDecimal("726363636"), null);
		amount(revision, "ALLOCATED_BUDGET", new BigDecimal("799000000"), "KRW");

		assertThat(assembler().noticeAmounts(revision)).containsExactly(
			new OperationalApprovedAssembler.NoticeAmount("ALLOCATED_BUDGET", new BigDecimal("799000000.0000"), "KRW"),
			new OperationalApprovedAssembler.NoticeAmount("ESTIMATED_PRICE", new BigDecimal("726363636.0000"), "KRW"));
	}

	@Test
	void 신청_단위에_금액이_없으면_부모_공고_버전_금액을_쓰고_해석_못한_금액은_뺀다() {
		UUID parent = revision(null);
		amount(parent, "ESTIMATED_PRICE", new BigDecimal("100000000"), "KRW");
		amount(parent, "ALLOCATED_BUDGET", null, null);
		UUID unit = revision(parent);

		assertThat(assembler().noticeAmounts(unit)).extracting(OperationalApprovedAssembler.NoticeAmount::amountType).containsExactly("ESTIMATED_PRICE");
		assertThat(assembler().noticeAmounts(revision(null))).isEmpty();
	}

	/** 원문 추출 첨부 목록은 요청·부모 공고 버전의 품질 BLOCKED나 취소 공고면 쓸 수 없다. */
	@Test
	void 품질_차단이나_취소_공고는_원문_추출_대상이_아니다() {
		var documents = new a509.sai42.analysis.notice.RevisionNoticeDocuments(named, java.time.Clock.systemUTC(), 20, 20_000_000);
		UUID parent = revision(null);
		UUID unit = revision(parent);
		assertThat(documents.available(unit)).isTrue();
		jdbc.update("UPDATE opportunity_revision SET overall_status = 'BLOCKED' WHERE id = ?", parent);
		assertThat(documents.available(unit)).as("부모 공고 버전 품질 차단").isFalse();
		UUID other = revision(null);
		jdbc.update("UPDATE opportunity SET record_status = 'CANCELLED' WHERE id = (SELECT opportunity_id FROM opportunity_revision WHERE id = ?)", other);
		assertThat(documents.available(other)).as("취소 공고").isFalse();
		assertThat(documents.available(UUID.randomUUID())).as("없는 버전").isFalse();
	}

	private void amount(UUID revision, String type, BigDecimal value, String currency) {
		jdbc.update("""
			INSERT INTO notice_amount (id, opportunity_revision_id, amount_type, amount, amount_raw, currency, canonical_item_id)
			VALUES (?, ?, ?, ?, ?, ?, ?)
			""", IdGenerator.newId(), revision, type, value, value == null ? "미정" : value.toPlainString(), currency, "amount/" + type);
	}

	private UUID revision(UUID parent) {
		UUID opportunity = IdGenerator.newId();
		String key = "R26SC" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunity, key, Timestamp.from(T), Timestamp.from(T), key);
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, parent_opportunity_revision_id)
			VALUES (?, ?, 1, '000', '사업 규모 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'DRAFT', ?)
			""", id, opportunity, "in-" + id, "cn-" + id, parent);
		return id;
	}
}
