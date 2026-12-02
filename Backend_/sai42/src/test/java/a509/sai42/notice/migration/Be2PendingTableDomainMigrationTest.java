package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 보류 테이블(009·010·015)용 확정 DOMAIN(V202610281911_02)이 ERD 2.4.1 허용값과 같은지 검증한다.
 * 테이블이 없으므로 DOMAIN으로 캐스팅해 허용값과 거절값을 확인한다.
 */
@IntegrationTest
class Be2PendingTableDomainMigrationTest {

	@Autowired
	JdbcTemplate jdbcTemplate;

	@ParameterizedTest
	@CsvSource({
		"d_evidence_span_availability_status, AVAILABLE",
		"d_evidence_span_availability_status, SOURCE_DELETED",
		"d_run_event_type, PROCESSING",
		"d_run_event_type, QUALITY_TRANSITION",
		"d_subject_role, ANY",
		"d_subject_role, LEAD_ORGANIZATION",
		"d_subject_role, PARTICIPANT_ORGANIZATION",
		"d_subject_role, PRINCIPAL_INVESTIGATOR",
		"d_subject_role, CONSORTIUM"})
	void 확정된_허용값은_DOMAIN을_통과한다(String domain, String value) {
		assertThat(castsTo(domain, value)).isTrue();
	}

	@ParameterizedTest
	@CsvSource({
		// 조회 계약(BE1)의 값은 009 DB 상태가 아니다.
		"d_evidence_span_availability_status, BLOCKED",
		"d_evidence_span_availability_status, DELETED",
		"d_evidence_span_availability_status, available",
		"d_run_event_type, OCR",
		"d_subject_role, BIDDER"})
	void 사전에_없는_값은_거절된다(String domain, String value) {
		assertThat(castsTo(domain, value)).isFalse();
	}

	@ParameterizedTest
	@CsvSource({"d_evidence_span_availability_status", "d_run_event_type", "d_subject_role"})
	void text_기반_DOMAIN으로_생성된다(String domain) {
		List<String> baseTypes = jdbcTemplate.queryForList("""
				SELECT format_type(t.typbasetype, NULL) FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace
				WHERE t.typtype = 'd' AND n.nspname = 'public' AND t.typname = ?
				""", String.class, domain);

		assertThat(baseTypes).containsExactly("text");
	}

	private boolean castsTo(String domain, String value) {
		// pg_input_is_valid(PostgreSQL 16)는 DOMAIN CHECK 위반을 예외 없이 false로 돌려준다. DOMAIN이 없으면 오류로 실패한다.
		return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
			"SELECT pg_input_is_valid(?, ?)", Boolean.class, value, domain));
	}
}
