package a509.sai42.analysis.eligibility;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.analysis.input.NoticeStructuredLimitSource.Status;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.ProfileItem;
import a509.sai42.notice.basic.NoticeRestrictionWriter;
import a509.sai42.support.IntegrationTest;

/**
 * BE2 실제 포트 구현({@code NoticeStructuredLimitPortAdapter})과 BE3 정형값 판정 조립 통합(PG16).
 * 공고 정형값은 BE2 쓰기 경로({@link NoticeRestrictionWriter#fillSealed})로 넣고, 기업 쪽은 BE1 확정 프로필 모양의 스냅숏을 쓴다.
 */
@IntegrationTest
class StructuredEligibilityIntegrationTest {

	private static final Instant T = Instant.parse("2026-11-09T01:00:00Z");
	private static final String LICENSE_SHA = "a".repeat(64);
	private static final String REGION_SHA = "b".repeat(64);
	private static final LocalDate TODAY = LocalDate.of(2026, 11, 9);

	@Autowired StructuredEligibilityService service;
	@Autowired NoticeRestrictionWriter writer;
	@Autowired TransactionTemplate tx;
	@Autowired JdbcTemplate jdbc;

	@Test
	void 실제_포트_값으로_업종_지역을_판정하고_신청_단위는_부모_003_해시를_남긴다() {
		UUID notice = revision(opportunity("ANNOUNCEMENT"), null, "FINALIZED", "COLLECTED", "COLLECTED");
		tx.executeWithoutResult(s -> writer.fillSealed(notice, List.of(
				Map.of("lmtGrpNo", "1", "lmtSno", "1", "lcnsLmtNm", "소프트웨어사업자/1468"),
				Map.of("lmtGrpNo", "1", "lmtSno", "2", "lcnsLmtNm", "엔지니어링사업자/6911", "indstrytyMfrcFldList", "정보통신")),
			List.of(Map.of("lmtSno", "1", "prtcptPsblRgnNm", "서울특별시"),
				Map.of("lmtSno", "2", "prtcptPsblRgnNm", "경기도 성남시"))));
		UUID unit = revision(opportunity("APPLICATION_UNIT"), notice, "FINALIZED", "NOT_COLLECTED", "NOT_COLLECTED");

		for (UUID asked : List.of(notice, unit)) {
			var seoul = service.assess(asked, company("1468", "서울특별시"), TODAY);
			assertThat(seoul.industry().status()).isEqualTo(JudgmentStatus.SATISFIED);
			assertThat(seoul.region().status()).isEqualTo(JudgmentStatus.SATISFIED);
			assertThat(seoul.sanction().status()).isEqualTo(JudgmentStatus.SATISFIED);
			assertThat(seoul.provenance().noticeVersionId()).isEqualTo(asked);
			assertThat(seoul.provenance().sourceVersionId()).isEqualTo(notice);
			assertThat(seoul.provenance().licenseContentSha256()).isEqualTo(LICENSE_SHA);
			assertThat(seoul.provenance().regionContentSha256()).isEqualTo(REGION_SHA);
		}
		// 주력 분야 제한 업종만 맞으면 원문 확인, 시·군·구 제한에 시·도만 맞으면 원문 확인
		var gyeonggi = service.assess(notice, company("6911", "경기도"), TODAY);
		assertThat(gyeonggi.industry().reasonCode()).isEqualTo("MAIN_FIELD_REVIEW_REQUIRED");
		assertThat(gyeonggi.region().reasonCode()).isEqualTo("REGION_SUBDIVISION_REVIEW");
		// 등록 업종이 그룹에 없고 시·도부터 다르면 명확한 불일치
		var busan = service.assess(notice, company("9999", "부산광역시"), TODAY);
		assertThat(busan.industry().status()).isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
		assertThat(busan.region().status()).isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
	}

	@Test
	void 제한_없음은_판정_대상이_아니고_조회_실패와_백필_전은_원문_확인이며_미확정은_예외다() {
		UUID empty = revision(opportunity("ANNOUNCEMENT"), null, "FINALIZED", "EMPTY", "FAILED");
		var e = service.assess(empty, company("1468", "서울특별시"), TODAY);
		assertThat(e.industry()).isNull();
		assertThat(e.region().reasonCode()).isEqualTo("REGION_LIMIT_NOT_COLLECTED");
		assertThat(e.provenance().licenseStatus()).isEqualTo(Status.EMPTY);

		UUID notBackfilled = revision(opportunity("ANNOUNCEMENT"), null, "FINALIZED", "COLLECTED", "COLLECTED");
		var b = service.assess(notBackfilled, company("1468", "서울특별시"), TODAY);
		assertThat(b.industry().reasonCode()).isEqualTo("LICENSE_LIMIT_NOT_BACKFILLED");
		assertThat(b.region().reasonCode()).isEqualTo("REGION_LIMIT_NOT_BACKFILLED");

		UUID draft = revision(opportunity("ANNOUNCEMENT"), null, "DRAFT", "COLLECTED", "EMPTY");
		assertThatThrownBy(() -> service.assess(draft, company("1468", "서울특별시"), TODAY))
			.isInstanceOf(BusinessException.class);
	}

	// ---- 도우미(BE2 NoticeStructuredLimitPortAdapterTest와 같은 최소 003) ----

	static CompanyProfileSnapshot company(String industryCode, String sido) {
		Map<String, Object> industry = new LinkedHashMap<>();
		industry.put("code", industryCode);
		industry.put("validUntil", "2027-12-31");
		Map<String, Object> region = new LinkedHashMap<>();
		region.put("sidoName", sido);
		return new CompanyProfileSnapshot(UUID.randomUUID(), DataBasis.COMPANY_SHARED, UUID.randomUUID(), 1, "a".repeat(64), T,
			List.of(new ProfileItem(UUID.randomUUID(), ProfileFields.INDUSTRY_CODES, List.of(industry), "G2B_VENDOR", null,
					"PUBLIC_SOURCE_CONFIRMED", List.of()),
				new ProfileItem(UUID.randomUUID(), ProfileFields.HEADQUARTERS_REGION, region, "FSC_CORP_OUTLINE", null,
					"PUBLIC_SOURCE_CONFIRMED", List.of()),
				new ProfileItem(UUID.randomUUID(), ProfileFields.SANCTION_STATUS, Map.of("sanctioned", false, "records", List.of()), "G2B_SANCTION", null,
					"PUBLIC_SOURCE_CONFIRMED", List.of())),
			List.of());
	}

	private UUID opportunity(String unitType) {
		UUID id = IdGenerator.newId();
		String key = "R26SE" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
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
