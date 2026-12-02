package a509.sai42.notice.classification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.version.ApplicationUnitWriter;
import a509.sai42.recommendation.api.NoticeCardSource;
import a509.sai42.recommendation.api.NoticeCardSource.Classification;
import a509.sai42.recommendation.api.NoticeCardSource.Key;
import a509.sai42.support.IntegrationTest;

/** 124 분류 기록·백필과 BE3 추천 카드 어댑터를 실제 DB로 확인한다. */
@IntegrationTest
class NoticeClassificationTest {

	private static final Instant T = Instant.parse("2026-11-06T01:00:00Z");

	@Autowired
	NoticeClassificationWriter writer;

	@Autowired
	NoticeClassificationBackfillRunner backfill;

	@Autowired
	NoticeCardSource cards;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	PlatformTransactionManager transactionManager;

	@Test
	void 버전마다_한_번_분류하고_원문이_없으면_공고명만_쓴_사실을_basis에_남긴다() {
		UUID notice = opportunity();
		UUID revision = revision(notice, "AI 민원 상담 챗봇 구축", "FINALIZED", null);

		assertThat(inTx(() -> writer.classify(revision))).isTrue();
		assertThat(inTx(() -> writer.classify(revision))).isFalse();

		Map<String, Object> row = jdbc.queryForMap("""
			SELECT scope_status, business_field_codes_json::text AS codes, basis_refs_json::text AS basis, rules_version,
			       model_version FROM opportunity_classifications WHERE opportunity_revision_id = ?
			""", revision);
		assertThat(row.get("scope_status")).isEqualTo("IN_SERVICE_SCOPE");
		assertThat((String) row.get("codes")).contains("\"code\": \"AI_CHATBOT\"").contains("\"parentCode\": \"AI\"");
		assertThat((String) row.get("basis")).contains("NOTICE_REVISION_FIELD").contains("SOURCE_LIST_ITEM_UNAVAILABLE");
		assertThat(row.get("rules_version")).isEqualTo(NoticeScopeClassifier.RULES_VERSION);
		assertThat(row.get("model_version")).isNull();
	}

	@Test
	void 트랜잭션_없이는_분류하지_않는다() {
		UUID revision = revision(opportunity(), "챗봇", "FINALIZED", null);

		assertThatThrownBy(() -> writer.classify(revision))
			.isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
	}

	@Test
	void 백필은_분류가_없는_FINALIZED만_채우고_DRAFT는_건드리지_않는다() {
		UUID finalized = revision(opportunity(), "클라우드 전환 사업", "FINALIZED", null);
		UUID draft = revision(opportunity(), "클라우드 전환 사업", "DRAFT", null);

		backfill.runOnce(10_000);

		assertThat(count(finalized)).isEqualTo(1);
		assertThat(count(draft)).isZero();
	}

	@Test
	void 카드는_제목_분류_근거_열람_가능을_주고_범위_밖이나_미분류는_분류가_비어_있다() {
		UUID notice = opportunity();
		UUID revision = revision(notice, "AI 민원 상담 챗봇 구축", "FINALIZED", null);
		inTx(() -> writer.classify(revision));
		UUID outNotice = opportunity();
		UUID outRevision = revision(outNotice, "청사 청소 용역", "FINALIZED", null);
		inTx(() -> writer.classify(outRevision));
		// 대표 마감(notice-deadline/v1 필수 입찰 마감): 카드 종류는 공고 목록과 같은 BID_CLOSE(저장값 APPLICATION을 그대로 내보내지 않음)
		jdbc.update("""
			INSERT INTO opportunity_deadlines (id, opportunity_revision_id, item_id, source_schedule_key, schedule_type,
			    ends_at, timezone_name, is_required, requirement_policy_version, source_field, canonical_path,
			    schedule_raw, interpretation_status)
			VALUES (?, ?, 'schedule/BID_CLOSE', 'bidClseDt', 'APPLICATION', now() + interval '5 days', 'Asia/Seoul', true,
			        'notice-deadline/v1', '/bidClseDt', '/schedule/BID_CLOSE', '2026-12-01 10:00:00', 'SUCCEEDED')
			""", a509.sai42.common.entity.IdGenerator.newId(), outRevision);
		UUID pendingNotice = opportunity();
		UUID pendingRevision = revision(pendingNotice, "AI 챗봇", "FINALIZED", null);
		jdbc.update("UPDATE opportunity_revision SET overall_status = 'BLOCKED' WHERE id = ?", pendingRevision);

		Key key = new Key(notice, revision);
		Key outKey = new Key(outNotice, outRevision);
		Key pendingKey = new Key(pendingNotice, pendingRevision);
		Map<Key, NoticeCardSource.Card> result = cards.cards(Set.of(key, outKey, pendingKey));

		assertThat(result.keySet()).containsExactlyInAnyOrder(key, outKey, pendingKey);
		assertThat(result.get(key).title()).isEqualTo("AI 민원 상담 챗봇 구축");
		assertThat(result.get(key).organization()).isEmpty();
		assertThat(result.get(key).deadline()).isNull();
		assertThat(result.get(outKey).deadline().type()).isEqualTo("BID_CLOSE");
		assertThat(result.get(key).classifications()).contains(new Classification("AI_CHATBOT", "AI"));
		assertThat(result.get(key).noticeEvidenceReadable()).isTrue();
		assertThat(result.get(outKey).classifications()).isEmpty();
		assertThat(result.get(pendingKey).classifications()).isEmpty();
		assertThat(result.get(pendingKey).noticeEvidenceReadable()).isFalse();
	}

	@Test
	void 다른_공고의_버전이나_확정_전_버전은_카드를_만들지_않는다() {
		UUID notice = opportunity();
		UUID other = revision(opportunity(), "챗봇", "FINALIZED", null);
		UUID draft = revision(notice, "챗봇", "DRAFT", null);

		assertThatThrownBy(() -> cards.cards(Set.of(new Key(notice, other)))).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> cards.cards(Set.of(new Key(notice, draft)))).isInstanceOf(IllegalStateException.class);
	}

	// ---- 도우미 ----

	private <V> V inTx(java.util.function.Supplier<V> work) {
		return new TransactionTemplate(transactionManager).execute(status -> work.get());
	}

	private int count(UUID revisionId) {
		Integer n = jdbc.queryForObject("SELECT count(*) FROM opportunity_classifications WHERE opportunity_revision_id = ?",
			Integer.class, revisionId);
		return n == null ? 0 : n;
	}

	@Test
	void 카드는_신청_단위와_부모_공고의_현재_취소를_반영한다() {
		UUID notice = opportunity();
		UUID parent = revision(notice, "부모 공고", "FINALIZED", null);
		UUID unit = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			SELECT ?, source_system, notice_no, first_seen_at, last_seen_at, 'ACTIVE',
			       opportunity_kind, 'APPLICATION_UNIT', source_record_key, '1'
			FROM opportunity WHERE id = ?
			""", unit, notice);
		Key parentKey = new Key(notice, parent);
		Key unitKey = new Key(unit, revision(unit, "신청 단위", "FINALIZED", parent));
		assertThat(cards.cards(Set.of(unitKey)).get(unitKey).cancelled()).isFalse();
		// 금액(8.1 amount): 추정가격 행이 없으면 null, 있으면 기준 버전(신청 단위는 부모)의 추정가격. 배정예산은 쓰지 않는다
		assertThat(cards.cards(Set.of(unitKey)).get(unitKey).amount()).isNull();
		jdbc.update("""
			INSERT INTO notice_amount (id, opportunity_revision_id, amount_type, amount, amount_raw, canonical_item_id)
			VALUES (?, ?, 'ALLOCATED_BUDGET', 330000000, '330000000', 'amount/ALLOCATED_BUDGET'),
			       (?, ?, 'ESTIMATED_PRICE', 300000000, '300000000', 'amount/ESTIMATED_PRICE')
			""", IdGenerator.newId(), parent, IdGenerator.newId(), parent);
		assertThat(cards.cards(Set.of(unitKey)).get(unitKey).amount())
			.isEqualTo(new NoticeCardSource.Amount(300000000L, "KRW"));
		assertThat(cards.cards(Set.of(parentKey)).get(parentKey).amount().value()).isEqualTo(300000000L);

		// 분류 번호: 공고 단위와 CLS:{번호}가 아닌 단위 키는 null
		assertThat(cards.cards(Set.of(parentKey)).get(parentKey).bidClassificationNo()).isNull();
		assertThat(cards.cards(Set.of(unitKey)).get(unitKey).bidClassificationNo()).isNull();

		jdbc.update("UPDATE opportunity SET record_status = 'CANCELLED' WHERE id = ?", notice);
		var result = cards.cards(Set.of(parentKey, unitKey));
		assertThat(result.get(parentKey).cancelled()).isTrue();
		assertThat(result.get(unitKey).cancelled()).isTrue();
	}

	@Test
	void 신청_단위_카드는_단위_키의_분류_번호를_주고_DEFAULT_단위는_null이다() {
		UUID notice = opportunity();
		UUID parent = revision(notice, "같은 제목 공고", "FINALIZED", null);
		Key first = unitCard(notice, parent, "CLS:1");
		Key second = unitCard(notice, parent, "CLS:2");
		Key fallback = unitCard(notice, parent, ApplicationUnitWriter.DEFAULT_UNIT_KEY);

		var result = cards.cards(Set.of(first, second, fallback));

		assertThat(result.get(first).title()).isEqualTo(result.get(second).title());
		assertThat(result.get(first).bidClassificationNo()).isEqualTo("1");
		assertThat(result.get(second).bidClassificationNo()).isEqualTo("2");
		assertThat(result.get(fallback).bidClassificationNo()).isNull();
	}

	private Key unitCard(UUID notice, UUID parent, String unitKey) {
		UUID unit = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			SELECT ?, source_system, notice_no, first_seen_at, last_seen_at, 'ACTIVE',
			       opportunity_kind, 'APPLICATION_UNIT', source_record_key, ?
			FROM opportunity WHERE id = ?
			""", unit, unitKey, notice);
		return new Key(unit, revision(unit, "같은 제목 공고", "FINALIZED", parent));
	}

	private UUID opportunity() {
		UUID id = IdGenerator.newId();
		String key = "R26CL" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, key, Timestamp.from(T), Timestamp.from(T), key);
		return id;
	}

	private UUID revision(UUID opportunityId, String title, String status, UUID parent) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at, parent_opportunity_revision_id)
			VALUES (?, ?, 1, '000', ?, 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?, ?)
			""", id, opportunityId, title, "in-" + id, "cn-" + id, status,
			"FINALIZED".equals(status) ? Timestamp.from(T) : null, parent);
		return id;
	}
}
