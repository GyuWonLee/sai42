package a509.sai42.company.profile.collect;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.company.profile.PublicDataCutoff;
import a509.sai42.company.profile.collect.ProcurementProjects.SavedAward;
import a509.sai42.integration.procurement.award.G2bAwardClient;
import a509.sai42.integration.procurement.award.G2bAwardClient.AwardRecord;

/**
 * 나라장터 낙찰 수집(G2B/AWARD)의 지난 성공 기록. 정기 갱신이 최근 구간만 받을 때 어디까지 받았는지 본다.
 * 성공 작업을 고르는 규칙(공공 자료 기준 시각 뒤 요청, 완료 최신 순)은 프로필 확정이 쓰는 {@code CollectionJobRepository}와 같게 둔다.
 */
@Repository
class G2bAwardHistoryRepository {

	// 정기 갱신 한 번에 계약을 다시 볼 최대 건수(한 기업의 진행 중 조달 계약은 보통 몇 건)
	static final int MAX_OPEN_CONTRACTS = 500;

	private final NamedParameterJdbcTemplate jdbc;

	G2bAwardHistoryRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 이 기업의 가장 최근 성공한 낙찰 수집이 받은 기간의 끝 날짜(완료 기록 {@code periodTo}). 공공 자료 기준 시각
	 * ({@link PublicDataCutoff}) 전에 요청한 수집은 프로필에 쓰지 않으므로 보지 않는다. 없으면 empty(처음부터 다시 받는다).
	 */
	Optional<LocalDate> lastCoveredUntil(UUID companyId) {
		return jdbc.queryForList("""
			SELECT j.completion_evidence_json ->> 'periodTo'
			FROM external_api_sync_jobs j
			JOIN company_source_connections s ON s.id = j.company_source_connection_id
			WHERE s.company_id = :companyId AND j.source_system = :source AND j.domain_code = :domain
			  AND j.job_status = 'SUCCEEDED' AND j.completion_evidence_json ->> 'periodTo' IS NOT NULL
			  AND %s
			ORDER BY j.completed_at DESC, j.id DESC
			LIMIT 1
			""".formatted(PublicDataCutoff.after("j.requested_at", "s.company_id")),
			new MapSqlParameterSource().addValue("companyId", companyId)
				.addValue("source", G2bAwardClient.SOURCE).addValue("domain", G2bAwardCollector.DOMAIN), String.class)
			.stream().findFirst().map(LocalDate::parse);
	}

	/**
	 * 마지막 성공 뒤에 실패로 끝난 낙찰 수집의 진행 위치(받은 데까지). 다음 작업이 처음부터 다시 받지 않고 이어 받게 한다
	 * (나라장터 일일 호출 한도에 걸려 3년 첫 수집이 하루에 끝나지 않을 때). 공공 자료 기준 시각 전에 요청한 작업은 보지 않는다.
	 */
	Optional<Unfinished> lastUnfinished(UUID companyId) {
		String mine = """
			s.company_id = :companyId AND j.source_system = :source AND j.domain_code = :domain AND %s
			""".formatted(PublicDataCutoff.after("j.requested_at", "s.company_id"));
		return jdbc.query("""
			SELECT j.checkpoint_json ->> 'periodFrom' AS period_from, j.checkpoint_json ->> 'periodTo' AS period_to,
			       j.checkpoint_json ->> 'range' AS range, j.checkpoint_json ->> 'nextFrom' AS next_from
			FROM external_api_sync_jobs j
			JOIN company_source_connections s ON s.id = j.company_source_connection_id
			WHERE %1$s AND j.job_status = 'FAILED'
			  AND j.checkpoint_json ->> 'periodFrom' IS NOT NULL AND j.checkpoint_json ->> 'periodTo' IS NOT NULL
			  AND j.checkpoint_json ->> 'nextFrom' IS NOT NULL
			  AND j.completed_at > COALESCE((
			      SELECT max(j.completed_at) FROM external_api_sync_jobs j
			      JOIN company_source_connections s ON s.id = j.company_source_connection_id
			      WHERE %1$s AND j.job_status = 'SUCCEEDED'), '-infinity')
			ORDER BY j.completed_at DESC, j.id DESC
			LIMIT 1
			""".formatted(mine), new MapSqlParameterSource().addValue("companyId", companyId)
			.addValue("source", G2bAwardClient.SOURCE).addValue("domain", G2bAwardCollector.DOMAIN), (rs, row) ->
			new Unfinished(LocalDate.parse(rs.getString("period_from")), LocalDate.parse(rs.getString("period_to")),
				rs.getString("range"), LocalDate.parse(rs.getString("next_from")))).stream().findFirst();
	}

	/**
	 * @param range 범위 표시(FULL·RECENT). 이 표시가 생기기 전 작업이면 null
	 * @param next  다음에 받을 구간의 첫날
	 */
	record Unfinished(LocalDate from, LocalDate to, String range, LocalDate next) {
	}

	/**
	 * 정기 갱신 때 계약을 다시 볼 낙찰: 계약이 연결된 조달 수행 이력 중 끝나지 않았거나({@code end_date} 없음) {@code since}
	 * 이후에 끝나는 것의 낙찰 행(공고마다 가장 최근 관측 1건). 변경계약(증액·기간 연장)을 반영하려는 것이다.
	 * 낙찰일이 {@code floor}(3년 시작일)보다 이른 것은 뺀다. 오래된 순으로 최대 {@value #MAX_OPEN_CONTRACTS}건.
	 */
	List<SavedAward> openContractAwards(UUID companyId, LocalDate since, LocalDate floor) {
		return jdbc.query("""
			SELECT * FROM (
			    SELECT DISTINCT ON (a.notice_no, COALESCE(a.notice_order, ''))
			        a.id, a.api_call_id, a.notice_no, a.notice_order, a.bid_classification_no, a.rebid_no,
			        a.notice_title, a.awarded_at, a.award_amount_raw, a.award_rate, a.winner_business_no,
			        a.winner_name, a.demand_organization_name, a.record_locator
			    FROM company_projects p
			    JOIN company_project_sources ps ON ps.company_project_id = p.id AND ps.procurement_award_id IS NOT NULL
			    JOIN procurement_awards a ON a.id = ps.procurement_award_id
			    WHERE p.company_id = :companyId AND p.project_kind = 'PROCUREMENT'
			      AND EXISTS (SELECT 1 FROM company_project_sources c
			                  WHERE c.company_project_id = p.id AND c.company_contract_relation_id IS NOT NULL)
			      AND (p.end_date IS NULL OR p.end_date >= :since)
			      AND (a.awarded_at IS NULL OR a.awarded_at >= :floorAt)
			    ORDER BY a.notice_no, COALESCE(a.notice_order, ''), a.observed_at DESC, a.id DESC
			) latest
			ORDER BY awarded_at NULLS LAST, notice_no
			LIMIT %d
			""".formatted(MAX_OPEN_CONTRACTS), new MapSqlParameterSource().addValue("companyId", companyId)
			.addValue("since", since)
			.addValue("floorAt", Timestamp.from(floor.atStartOfDay(SourceRecords.KST).toInstant())), (rs, row) -> {
				Timestamp awardedAt = rs.getTimestamp("awarded_at");
				String locator = rs.getString("record_locator");
				BigDecimal rate = rs.getBigDecimal("award_rate");
				AwardRecord record = new AwardRecord(Integer.parseInt(locator.substring(locator.lastIndexOf('/') + 1)),
					rs.getString("notice_no"), rs.getString("notice_order"), rs.getString("bid_classification_no"),
					rs.getString("rebid_no"), rs.getString("notice_title"), rs.getString("winner_name"),
					rs.getString("winner_business_no"), rs.getString("award_amount_raw"),
					rate == null ? null : rate.toPlainString(), null,
					awardedAt == null ? null : awardedAt.toInstant().atZone(SourceRecords.KST).toLocalDate().toString(),
					rs.getString("demand_organization_name"));
				return new SavedAward(rs.getObject("id", UUID.class), rs.getObject("api_call_id", UUID.class), record);
			});
	}
}
