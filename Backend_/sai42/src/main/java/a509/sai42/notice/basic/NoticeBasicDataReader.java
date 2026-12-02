package a509.sai42.notice.basic;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 공고 버전별 저장 기관·금액(ERD 023·024·025)을 그대로 읽는다. 응답 필드 선택(어느 기관·금액을 보여 줄지)은 하지 않는다.
 */
@Repository
public class NoticeBasicDataReader {

	private final NamedParameterJdbcTemplate jdbc;

	public NoticeBasicDataReader(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public StoredBasicData findByRevision(UUID revisionId) {
		Objects.requireNonNull(revisionId, "revisionId");
		MapSqlParameterSource params = new MapSqlParameterSource("rev", revisionId);
		List<StoredOrganization> organizations = jdbc.query("""
			SELECT n.role, n.source_organization_name, n.source_organization_code, n.canonical_item_id,
			       p.organization_code, p.organization_name
			FROM notice_organization n LEFT JOIN public_organization p ON p.id = n.public_organization_id
			WHERE n.opportunity_revision_id = :rev
			ORDER BY n.canonical_item_id
			""", params, (rs, i) -> new StoredOrganization(rs.getString("canonical_item_id"),
			NoticeBasicDataWriter.OrganizationRole.valueOf(rs.getString("role")),
			rs.getString("source_organization_code"), rs.getString("source_organization_name"),
			rs.getString("organization_code"), rs.getString("organization_name")));
		List<StoredAmount> amounts = jdbc.query("""
			SELECT amount_type, amount, amount_raw, currency, canonical_item_id FROM notice_amount
			WHERE opportunity_revision_id = :rev
			ORDER BY canonical_item_id
			""", params, (rs, i) -> new StoredAmount(rs.getString("canonical_item_id"),
			NoticeBasicDataWriter.AmountType.valueOf(rs.getString("amount_type")), rs.getBigDecimal("amount"),
			rs.getString("amount_raw"), rs.getString("currency")));
		return new StoredBasicData(organizations, amounts);
	}

	/**
	 * @param sourceCode   이 공고 원천이 준 기관 코드 원문(024). 원천에 없으면 null
	 * @param sourceName   이 공고 원천이 준 기관 이름 원문(024)
	 * @param registryCode 연결된 기관 원장(023) 코드. 원장 연결이 없으면 null
	 * @param registryName 기관 원장(023)에 처음 저장된 이름. 공고마다 다를 수 있고 원장 연결이 없으면 null
	 */
	public record StoredOrganization(String canonicalItemId, NoticeBasicDataWriter.OrganizationRole role,
									 String sourceCode, String sourceName, String registryCode, String registryName) {
	}

	/**
	 * @param amount 숫자로 읽지 못했으면 null(원문은 raw)
	 */
	public record StoredAmount(String canonicalItemId, NoticeBasicDataWriter.AmountType type, BigDecimal amount,
							   String raw, String currency) {
	}

	public record StoredBasicData(List<StoredOrganization> organizations, List<StoredAmount> amounts) {

		public StoredBasicData {
			organizations = List.copyOf(organizations);
			amounts = List.copyOf(amounts);
		}
	}
}
