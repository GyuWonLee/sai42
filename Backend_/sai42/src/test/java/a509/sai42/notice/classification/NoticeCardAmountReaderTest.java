package a509.sai42.notice.classification;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.basic.NoticeBasicDataWriter.AmountType;
import a509.sai42.notice.classification.NoticeCardAmountReader.Amount;
import a509.sai42.support.IntegrationTest;

/** 공고 카드 금액 읽기(7.1과 같은 규칙, BE3 카드 포트 준비). */
@IntegrationTest
class NoticeCardAmountReaderTest {

	private static final Instant T = Instant.parse("2026-11-01T00:00:00Z");

	@Autowired
	NoticeCardAmountReader reader;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 종류별_첫_행을_정수로_읽고_통화는_저장값_그대로다() {
		UUID revision = revision();
		amount(revision, "ESTIMATED_PRICE", new BigDecimal("150000000"), "KRW", "amount/ESTIMATED_PRICE");
		amount(revision, "ALLOCATED_BUDGET", new BigDecimal("165000000"), null, "amount/ALLOCATED_BUDGET");

		assertThat(reader.read(revision, AmountType.ESTIMATED_PRICE)).contains(new Amount(150_000_000L, "KRW"));
		// 저장 통화가 없어도 나라장터 출처는 응답에서 KRW(7.1과 같은 규칙, BE3 11-12 합의)
		assertThat(reader.read(revision, AmountType.ALLOCATED_BUDGET)).contains(new Amount(165_000_000L, "KRW"));
		// 저장값은 NULL 그대로(응답에서만 나라장터 출처를 KRW로, BE3 11-12)
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_amount WHERE opportunity_revision_id = ? AND amount_type = 'ALLOCATED_BUDGET' AND currency IS NULL", Integer.class, revision)).isPositive();
		assertThat(reader.read(revision, AmountType.VAT)).isEmpty();
	}

	@Test
	void 소수거나_숫자로_못_읽은_금액은_반올림하지_않고_비운다() {
		UUID revision = revision();
		amount(revision, "ESTIMATED_PRICE", new BigDecimal("1000.5"), "KRW", "amount/ESTIMATED_PRICE");
		UUID unparsed = revision();
		amount(unparsed, "ESTIMATED_PRICE", null, null, "amount/ESTIMATED_PRICE");

		assertThat(reader.read(revision, AmountType.ESTIMATED_PRICE)).isEmpty();
		assertThat(reader.read(unparsed, AmountType.ESTIMATED_PRICE)).isEmpty();
	}

	private void amount(UUID revision, String type, BigDecimal value, String currency, String itemId) {
		jdbc.update("""
			INSERT INTO notice_amount (id, opportunity_revision_id, amount_type, amount, amount_raw, currency, canonical_item_id)
			VALUES (?, ?, ?, ?, ?, ?, ?)
			""", IdGenerator.newId(), revision, type, value, value == null ? "미정" : value.toPlainString(), currency, itemId);
	}

	private UUID revision() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26CA" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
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
			    revision_status)
			VALUES (?, ?, 1, '000', '카드 금액 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
			""", id, opportunity, "in-" + id, "cn-" + id);
		return id;
	}
}
