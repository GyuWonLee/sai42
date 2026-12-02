package a509.sai42.notice.basic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.analysis.input.NoticeStructuredLimitSource;
import a509.sai42.analysis.input.NoticeStructuredLimitSource.Item;
import a509.sai42.analysis.input.NoticeStructuredLimitSource.Status;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.support.IntegrationTest;

/** BE3 포트 NoticeStructuredLimitSource BE2 구현(11-09): 면허·지역 정형값, 상태·해시, 신청 단위 부모 기준. */
@IntegrationTest
class NoticeStructuredLimitPortAdapterTest {

	private static final Instant T = Instant.parse("2026-11-09T01:00:00Z");
	private static final String LICENSE_SHA = "a".repeat(64);
	private static final String REGION_SHA = "b".repeat(64);

	@Autowired
	NoticeStructuredLimitSource port;

	@Autowired
	NoticeRestrictionWriter writer;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 수집된_면허_그룹과_허용_업종_주력_분야_지역_원문을_주고_신청_단위는_부모_기준이다() {
		UUID notice = revision(opportunity("ANNOUNCEMENT"), null, "FINALIZED", "COLLECTED", "COLLECTED");
		tx.executeWithoutResult(s -> writer.fillSealed(notice, List.of(
				Map.of("lmtGrpNo", "1", "lmtSno", "1", "lcnsLmtNm", "소프트웨어사업자/1468",
					"permsnIndstrytyList", "[정보통신공사업/0036]"),
				Map.of("lmtGrpNo", "1", "lmtSno", "2", "lcnsLmtNm", "엔지니어링사업자/6911", "indstrytyMfrcFldList", "정보통신"),
				Map.of("lmtSno", "3", "lcnsLmtNm", "형식이 다른 면허")),
			List.of(Map.of("lmtSno", "1", "prtcptPsblRgnNm", "서울특별시"),
				Map.of("lmtSno", "2", "prtcptPsblRgnNm", "경기도 성남시"))));
		UUID unit = revision(opportunity("APPLICATION_UNIT"), notice, "FINALIZED", "NOT_COLLECTED", "NOT_COLLECTED");

		for (UUID asked : List.of(notice, unit)) {
			var limits = port.findStructuredLimits(asked);
			assertThat(limits.noticeVersionId()).isEqualTo(asked);
			assertThat(limits.sourceVersionId()).isEqualTo(notice);

			assertThat(limits.license().status()).isEqualTo(Status.COLLECTED);
			assertThat(limits.license().contentSha256()).isEqualTo(LICENSE_SHA);
			assertThat(limits.license().groups()).hasSize(2);
			var group1 = limits.license().groups().getFirst();
			assertThat(group1.groupNo()).isEqualTo("1");
			assertThat(group1.reviewRequired()).isFalse();
			assertThat(group1.items()).containsExactly(
				new Item("1468", "SUCCEEDED", false, "소프트웨어사업자"), new Item("0036", "SUCCEEDED", false, "정보통신공사업"),
				new Item("6911", "SUCCEEDED", true, "엔지니어링사업자"));
			var unknown = limits.license().groups().get(1);
			assertThat(unknown.groupNo()).isNull();
			assertThat(unknown.reviewRequired()).isTrue();
			assertThat(unknown.items()).containsExactly(new Item(null, "FAILED", false));

			assertThat(limits.region().status()).isEqualTo(Status.COLLECTED);
			assertThat(limits.region().contentSha256()).isEqualTo(REGION_SHA);
			assertThat(limits.region().names()).containsExactly("서울특별시", "경기도 성남시");
		}
	}

	@Test
	void 정상_0건은_EMPTY_조회_실패는_NOT_COLLECTED_수집됐는데_행이_없으면_백필_전이라_빈_목록이다() {
		UUID empty = revision(opportunity("ANNOUNCEMENT"), null, "FINALIZED", "EMPTY", "FAILED");
		var e = port.findStructuredLimits(empty);
		assertThat(e.license().status()).isEqualTo(Status.EMPTY);
		assertThat(e.license().contentSha256()).isNull();
		assertThat(e.region().status()).isEqualTo(Status.NOT_COLLECTED);
		assertThat(e.region().names()).isEmpty();

		UUID notBackfilled = revision(opportunity("ANNOUNCEMENT"), null, "FINALIZED", "COLLECTED", "COLLECTED");
		var b = port.findStructuredLimits(notBackfilled);
		assertThat(b.license().status()).isEqualTo(Status.COLLECTED);
		assertThat(b.license().groups()).isEmpty();
		assertThat(b.region().status()).isEqualTo(Status.COLLECTED);
		assertThat(b.region().names()).isEmpty();
	}

	@Test
	void 확정_전_버전은_409_없는_버전은_404다() {
		UUID draft = revision(opportunity("ANNOUNCEMENT"), null, "DRAFT", "COLLECTED", "EMPTY");
		assertThatThrownBy(() -> port.findStructuredLimits(draft)).isInstanceOf(BusinessException.class)
			.extracting(ex -> ((BusinessException) ex).getErrorCode().code()).isEqualTo("STATE_CONFLICT");
		assertThatThrownBy(() -> port.findStructuredLimits(UUID.randomUUID())).isInstanceOf(BusinessException.class)
			.extracting(ex -> ((BusinessException) ex).getErrorCode().code()).isEqualTo("RESOURCE_NOT_FOUND");
	}

	// ---- 도우미 ----

	private UUID opportunity(String unitType) {
		UUID id = IdGenerator.newId();
		String key = "R26SL" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', ?, ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), unitType, key,
			"APPLICATION_UNIT".equals(unitType) ? "1" : "");
		return id;
	}

	private UUID revision(UUID opportunity, UUID parent, String status, String license, String region) {
		UUID id = IdGenerator.newId();
		String components = """
			{"schema":"test","components":{"list_item":{"status":"COLLECTED","content_sha256":"%s"},\
			"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},\
			"license_limit":{"status":"%s","content_sha256":%s},\
			"participation_region":{"status":"%s","content_sha256":%s}}}"""
			.formatted("c".repeat(64), license, "COLLECTED".equals(license) ? "\"" + LICENSE_SHA + "\"" : "null",
				region, "COLLECTED".equals(region) ? "\"" + REGION_SHA + "\"" : "null");
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, parent_opportunity_revision_id, revision_no,
			    source_notice_order, notice_title, schema_version, structure_version, input_hash, canonical_hash,
			    canonical_payload, input_source_refs_json, input_components_json, quality_state_json, overall_status,
			    current_transition_seq, history_completeness, revision_status, finalized_at)
			VALUES (?, ?, ?, 1, '000', '정형값', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb, ?::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?)
			""", id, opportunity, parent, "in-" + id, "cn-" + id, components, status,
			"FINALIZED".equals(status) ? Timestamp.from(T) : null);
		return id;
	}
}
