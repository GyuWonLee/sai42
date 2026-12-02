package a509.sai42.company.document.processing;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.document.processing.GmsUsage.Tokens;

/**
 * 기업 문서 값 추출 GMS 사용량 장부(be1_gms_daily_usage·be1_gms_usage_events). 호출자 트랜잭션 안에서 쓴다.
 */
@Repository
class GmsBudgetRepository {

	private final NamedParameterJdbcTemplate jdbc;

	GmsBudgetRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 예약끼리 줄을 세운다(트랜잭션이 끝나면 풀린다). 날짜 행 잠금만으로는 자정 앞뒤 예약이 서로 다른 행을 잠가 누적·같은 파일 한도를
	 * 함께 통과할 수 있다. 같은 날 예약은 원래 날짜 행에서 줄을 서므로 처리량은 거의 같다. 정산은 이 잠금을 잡지 않는다.
	 */
	void lockReservations() {
		jdbc.query("SELECT pg_advisory_xact_lock(hashtext('be1_gms_usage_ledger'))", new MapSqlParameterSource(),
			rs -> null);
	}

	/** 그날 행을 만들고(없으면) 잠근 뒤 사용 + 미정산 예약을 읽는다. */
	BigDecimal lockDay(LocalDate day) {
		MapSqlParameterSource params = new MapSqlParameterSource("day", day);
		jdbc.update("INSERT INTO be1_gms_daily_usage (usage_date) VALUES (:day) ON CONFLICT (usage_date) DO NOTHING",
			params);
		return jdbc.queryForObject("""
			SELECT used_credits + reserved_credits FROM be1_gms_daily_usage WHERE usage_date = :day FOR UPDATE
			""", params, BigDecimal.class);
	}

	/** 장부 전체의 사용 + 미정산 예약(누적 한도 검사용, 이전 사용액은 호출자가 더한다). */
	BigDecimal total() {
		return jdbc.queryForObject("SELECT COALESCE(sum(used_credits + reserved_credits), 0) FROM be1_gms_daily_usage",
			new MapSqlParameterSource(), BigDecimal.class);
	}

	/**
	 * 같은 기업의 같은 파일(내용 해시) 누적: 결과가 있으면 결과 금액, 아직 없으면 예약 금액. 문서를 지우고 같은 파일을 다시 올려도
	 * 이어서 센다(문서 ID가 바뀌어도 한도를 우회하지 않게).
	 */
	BigDecimal sameFileTotal(UUID companyId, String fileHash) {
		return jdbc.queryForObject("""
			SELECT COALESCE(sum(COALESCE(result.credits, reserved.credits)), 0)
			FROM be1_gms_usage_events reserved
			JOIN company_document_extraction_runs x ON x.id = reserved.extraction_run_id
			JOIN company_documents xd ON xd.id = x.company_document_id
			LEFT JOIN be1_gms_usage_events result ON result.call_id = reserved.call_id AND result.event_type <> 'RESERVED'
			WHERE reserved.event_type = 'RESERVED' AND xd.company_id = :companyId AND x.file_hash = :fileHash
			""", new MapSqlParameterSource("companyId", companyId).addValue("fileHash", fileHash), BigDecimal.class);
	}

	/** 호출의 예약(정산을 이어서 할 때). */
	Optional<Reservation> findReservation(UUID callId) {
		return jdbc.query("""
			SELECT call_id, extraction_run_id, company_document_id, content_version, usage_date, model, price_version, credits
			FROM be1_gms_usage_events WHERE call_id = :callId AND event_type = 'RESERVED'
			""", new MapSqlParameterSource("callId", callId), (rs, i) -> reservation(rs)).stream().findFirst();
	}

	private static Reservation reservation(java.sql.ResultSet rs) throws java.sql.SQLException {
		return new Reservation(rs.getObject("call_id", UUID.class), rs.getObject("extraction_run_id", UUID.class),
			rs.getObject("company_document_id", UUID.class), rs.getLong("content_version"),
			rs.getObject("usage_date", LocalDate.class), rs.getString("model"), rs.getString("price_version"),
			rs.getBigDecimal("credits"));
	}

	/** 이 시도에서 결과 없이 남은 예약(응답 전 종료 등으로 결과를 남기지 못한 호출). */
	List<Reservation> unfinishedReservations(UUID runId) {
		return jdbc.query("""
			SELECT call_id, extraction_run_id, company_document_id, content_version, usage_date, model, price_version, credits
			FROM be1_gms_usage_events reserved
			WHERE reserved.extraction_run_id = :runId AND reserved.event_type = 'RESERVED'
			  AND NOT EXISTS (SELECT 1 FROM be1_gms_usage_events result
			                  WHERE result.call_id = reserved.call_id AND result.event_type <> 'RESERVED')
			""", new MapSqlParameterSource("runId", runId), (rs, i) -> reservation(rs));
	}

	/** 이 호출의 결과(정산·확인 대기·환급)를 이미 남겼는지. */
	boolean finished(UUID callId) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT EXISTS (SELECT 1 FROM be1_gms_usage_events WHERE call_id = :callId AND event_type <> 'RESERVED')
			""", new MapSqlParameterSource("callId", callId), Boolean.class));
	}

	void reserve(Reservation reservation) {
		jdbc.update("""
			UPDATE be1_gms_daily_usage
			SET reserved_credits = reserved_credits + :credits, call_count = call_count + 1, updated_at = now()
			WHERE usage_date = :day
			""", new MapSqlParameterSource("credits", reservation.credits()).addValue("day", reservation.day()));
		insertEvent(reservation, "RESERVED", reservation.credits(), null);
	}

	/**
	 * 결과를 남긴다. 예약을 풀고 결과 금액을 사용으로 옮긴다(확인 대기는 예약 그대로 둔다).
	 *
	 * @param eventType SETTLED·UNCONFIRMED·RELEASED
	 */
	void finish(Reservation reservation, String eventType, BigDecimal credits, Tokens tokens) {
		if (!"UNCONFIRMED".equals(eventType)) {
			jdbc.update("""
				UPDATE be1_gms_daily_usage
				SET reserved_credits = reserved_credits - :reserved, used_credits = used_credits + :used, updated_at = now()
				WHERE usage_date = :day
				""", new MapSqlParameterSource("reserved", reservation.credits()).addValue("used", credits)
				.addValue("day", reservation.day()));
		}
		insertEvent(reservation, eventType, credits, tokens);
	}

	private void insertEvent(Reservation reservation, String eventType, BigDecimal credits, Tokens tokens) {
		jdbc.update("""
			INSERT INTO be1_gms_usage_events (id, call_id, event_type, extraction_run_id, company_document_id,
			    content_version, usage_date, model, price_version, input_tokens, output_tokens, reasoning_tokens, credits)
			VALUES (:id, :callId, :type, :runId, :documentId, :version, :day, :model, :priceVersion, :input, :output,
			        :reasoning, :credits)
			""", new MapSqlParameterSource("id", IdGenerator.newId()).addValue("callId", reservation.callId())
			.addValue("type", eventType).addValue("runId", reservation.runId())
			.addValue("documentId", reservation.documentId()).addValue("version", reservation.contentVersion())
			.addValue("day", reservation.day()).addValue("model", reservation.model())
			.addValue("priceVersion", reservation.priceVersion())
			.addValue("input", tokens == null ? null : tokens.input())
			.addValue("output", tokens == null ? null : tokens.output())
			.addValue("reasoning", tokens == null ? null : tokens.reasoning()).addValue("credits", credits));
	}

	/**
	 * GMS 호출 하나의 예약.
	 *
	 * @param day 예약한 한국 날짜(정산도 이 날짜 행에 한다)
	 */
	record Reservation(UUID callId, UUID runId, UUID documentId, long contentVersion, LocalDate day, String model,
					   String priceVersion, BigDecimal credits) {
	}
}
