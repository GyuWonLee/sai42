package a509.sai42.common.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.support.IntegrationTest;

/**
 * 공통 DOMAIN의 허용값이 ERD v4·API 명세와 같고, 그 밖의 값은 거절하는지 확인한다.
 */
@IntegrationTest
class SharedDomainMigrationTest {

	private static final Map<String, List<String>> SHARED_DOMAINS = Map.ofEntries(
		Map.entry("d_revision_status", List.of("DRAFT", "FINALIZED")),
		Map.entry("d_data_basis", List.of("PUBLIC_ONLY", "COMPANY_SHARED")),
		Map.entry("d_outbox_producer", List.of("BE1", "BE2")),
		Map.entry("d_reanalysis_trigger", List.of("COMPANY_PROFILE_CHANGED", "COMPANY_EVIDENCE_CONFIRMED",
			"COMPANY_EVIDENCE_DELETED", "COMPANY_INFO_RESPONSE_RECORDED", "ADMIN_AUTHORITY_REVOKED",
			"INTEREST_INDUSTRIES_CHANGED", "NOTICE_VERSION_CREATED", "NOTICE_CORRECTED", "ON_DEMAND_REQUESTED",
			"SCHEDULED_DAILY_REFRESH")),
		Map.entry("d_reanalysis_change_type", List.of("ADDED", "MODIFIED", "REMOVED")),
		Map.entry("d_delivery_status", List.of("QUEUED", "DELIVERING", "DELIVERED", "FAILED")),
		Map.entry("d_dispatch_disposition", List.of("CREATED", "DUPLICATE", "MERGED", "STALE_IGNORED")),
		Map.entry("d_job_status", List.of("QUEUED", "PROCESSING", "SUCCEEDED", "FAILED", "CANCELLED")),
		Map.entry("d_verification_status", List.of("UNVERIFIED", "VERIFIED", "REJECTED", "UNKNOWN")),
		Map.entry("d_application_scope", List.of("SINGLE", "CONSORTIUM", "ALL", "UNKNOWN")),
		Map.entry("d_stage_status", List.of("NOT_STARTED", "RUNNING", "SUCCEEDED", "PARTIAL", "FAILED",
			"NOT_APPLICABLE")),
		Map.entry("d_review_status", List.of("UNREVIEWED", "IN_REVIEW", "APPROVED", "REJECTED", "REVOKED")),
		Map.entry("d_file_storage_status", List.of("UPLOAD_PENDING", "STORED", "DELETE_PENDING", "DELETED",
			"DELETE_FAILED")));

	@Autowired
	JdbcTemplate jdbcTemplate;

	@Test
	void 공통_DOMAIN은_정의된_값만_허용한다() {
		SHARED_DOMAINS.forEach((domain, values) -> {
			for (String value : values) {
				assertThat(cast(value, domain)).as("%s: %s", domain, value).isEqualTo(value);
			}
			assertThatThrownBy(() -> cast("NOT_A_VALUE", domain)).as(domain).isNotNull();
			assertThatThrownBy(() -> cast(values.getFirst().toLowerCase(), domain)).as(domain + " 대소문자").isNotNull();
		});
	}

	@Test
	void 앱의_DataBasis_enum과_DB_사전이_같다() {
		for (DataBasis dataBasis : DataBasis.values()) {
			assertThat(cast(dataBasis.name(), "d_data_basis")).isEqualTo(dataBasis.name());
		}
		assertThat(SHARED_DOMAINS.get("d_data_basis")).hasSize(DataBasis.values().length);
	}

	@Test
	void 공통_발송기가_쓰는_DELIVERING이_전달_상태에_있다() {
		assertThat(cast("DELIVERING", "d_delivery_status")).isEqualTo("DELIVERING");
	}

	@Test
	void 기업_파일_저장_상태는_공유_파일_저장_상태_DOMAIN을_쓴다() {
		assertThat(jdbcTemplate.queryForObject("""
				SELECT domain_name FROM information_schema.columns
				WHERE table_schema = current_schema() AND table_name = 'company_file_objects'
				  AND column_name = 'storage_status'
				""", String.class)).isEqualTo("d_file_storage_status");
		assertThat(jdbcTemplate.queryForObject(
			"SELECT count(*) FROM pg_type WHERE typname = 'd_company_file_objects_storage_status'", Integer.class))
			.isZero();
	}

	private String cast(String value, String domain) {
		return jdbcTemplate.queryForObject("SELECT CAST(? AS " + domain + ")", String.class, value);
	}
}
