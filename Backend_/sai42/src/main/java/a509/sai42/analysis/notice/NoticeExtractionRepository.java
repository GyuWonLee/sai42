package a509.sai42.analysis.notice;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.analysis.llm.api.AssessmentExecutionManifest;
import a509.sai42.common.entity.IdGenerator;
import tools.jackson.databind.json.JsonMapper;

/**
 * 공고 추출 표(notice_llm_extractions, V202611171000_03). 공고 버전·문서 묶음·모델·프롬프트마다 한 행이고, 성공 행은 바꾸지 않는다.
 * 점유는 짧은 트랜잭션으로만 하고, 유료 호출은 트랜잭션 밖에서 한다.
 */
@Repository
public class NoticeExtractionRepository {

	/** 같은 조합의 실패·거절 재시도 상한(점유 횟수). 넘으면 그 공고 분석은 보류된다. */
	public static final int MAX_ATTEMPTS = 3;

	public record Row(UUID id, UUID revisionId, String documentsChecksum, String modelVersion, String promptVersion, String status, int attempt,
		UUID requestId, String errorCode, NoticeExtractionItems items, String itemsChecksum,
		List<NoticeExtractionResponseReader.ManifestDocument> manifest) {}

	public sealed interface Claim permits Claimed, Done, Busy, Exhausted {}
	public record Claimed(UUID id, UUID requestId, int attempt) implements Claim {}
	public record Done(Row row) implements Claim {}
	public record Busy() implements Claim {}
	public record Exhausted(String errorCode) implements Claim {}

	private final NamedParameterJdbcTemplate jdbc;
	private final TransactionTemplate tx;
	private final JsonMapper json = new JsonMapper();

	public NoticeExtractionRepository(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions) {
		this.jdbc = jdbc;
		this.tx = new TransactionTemplate(transactions);
	}

	/** 행 ID(=고정 입력의 채택 묶음 ID)로 찾는다. 성공 행만 분석 입력이 된다. */
	public Optional<Row> find(UUID id) {
		return jdbc.query("SELECT * FROM notice_llm_extractions WHERE id=:id", new MapSqlParameterSource("id", id), (rs, n) -> row(rs)).stream()
			.findFirst();
	}

	/** 이 공고 버전·실행 구성의 가장 최근 성공 추출. */
	public Optional<Row> latestSucceeded(UUID revisionId, String modelVersion, String promptVersion) {
		return jdbc.query("""
			SELECT * FROM notice_llm_extractions
			WHERE opportunity_revision_id=:rev AND model_version=:model AND prompt_version=:prompt AND extraction_status='SUCCEEDED'
			ORDER BY completed_at DESC, id DESC LIMIT 1
			""", new MapSqlParameterSource("rev", revisionId).addValue("model", modelVersion).addValue("prompt", promptVersion),
			(rs, n) -> row(rs)).stream().findFirst();
	}

	/**
	 * 점유: 성공 행이 있으면 {@link Done}, 다른 작업자가 점유 중이면 {@link Busy}, 재시도 상한이면 {@link Exhausted}.
	 * 그 밖에는 새 행을 만들거나(첫 시도) 실패·거절·만료 점유 행을 다음 시도로 넘긴다.
	 */
	public Claim claim(UUID revisionId, String documentsChecksum, List<NoticeExtractionResponseReader.ManifestDocument> manifest,
		AssessmentExecutionManifest.ProviderStage config, String owner, int leaseSeconds) {
		return tx.execute(status -> {
			var params = new MapSqlParameterSource("rev", revisionId).addValue("docs", documentsChecksum).addValue("model", config.modelVersion())
				.addValue("prompt", config.promptVersion());
			UUID newId = IdGenerator.newId(), newRequest = IdGenerator.newId();
			int inserted = jdbc.update("""
				INSERT INTO notice_llm_extractions(id,opportunity_revision_id,documents_checksum,document_manifest_json,provider,model_version,
				    prompt_version,prompt_checksum,response_schema_version,extraction_status,attempt_no,request_id,lease_owner,lease_until)
				VALUES(:id,:rev,:docs,CAST(:manifest AS jsonb),:provider,:model,:prompt,:checksum,:schema,'CLAIMED',1,:request,:owner,
				    CURRENT_TIMESTAMP + make_interval(secs => :lease))
				ON CONFLICT (opportunity_revision_id,documents_checksum,model_version,prompt_version) DO NOTHING
				""", new MapSqlParameterSource(params.getValues()).addValue("id", newId)
				.addValue("manifest", json.writeValueAsString(manifest)).addValue("provider", config.provider())
				.addValue("checksum", config.promptChecksum()).addValue("schema", config.responseSchemaVersion())
				.addValue("request", newRequest).addValue("owner", owner).addValue("lease", leaseSeconds));
			if (inserted == 1) return new Claimed(newId, newRequest, 1);
			Map<String, Object> current = jdbc.queryForMap("""
				SELECT id,extraction_status,attempt_no,request_id,lease_owner,lease_until<CURRENT_TIMESTAMP AS expired,error_code
				FROM notice_llm_extractions
				WHERE opportunity_revision_id=:rev AND documents_checksum=:docs AND model_version=:model AND prompt_version=:prompt
				FOR UPDATE
				""", params);
			UUID id = (UUID) current.get("id");
			String state = (String) current.get("extraction_status");
			int attempt = ((Number) current.get("attempt_no")).intValue();
			if ("SUCCEEDED".equals(state)) return new Done(find(id).orElseThrow());
			if ("CLAIMED".equals(state) && !Boolean.TRUE.equals(current.get("expired"))) return new Busy();
			if (attempt >= MAX_ATTEMPTS) {
				String code = (String) current.get("error_code");
				return new Exhausted(code == null ? "NOTICE_EXTRACTION_ATTEMPTS_EXHAUSTED" : code);
			}
			UUID request = IdGenerator.newId();
			jdbc.update("""
				UPDATE notice_llm_extractions SET extraction_status='CLAIMED',attempt_no=attempt_no+1,request_id=:request,lease_owner=:owner,
				    lease_until=CURRENT_TIMESTAMP + make_interval(secs => :lease),error_code=NULL,request_sha256=NULL,response_text=NULL,
				    document_manifest_json=CAST(:manifest AS jsonb),completed_at=NULL
				WHERE id=:id
				""", new MapSqlParameterSource("id", id).addValue("request", request).addValue("owner", owner).addValue("lease", leaseSeconds)
				.addValue("manifest", json.writeValueAsString(manifest)));
			return new Claimed(id, request, attempt + 1);
		});
	}

	public void succeed(UUID id, UUID requestId, String requestSha256, String responseText, NoticeExtractionItems items) {
		int updated = jdbc.update("""
			UPDATE notice_llm_extractions SET extraction_status='SUCCEEDED',request_sha256=:sha,response_text=:response,
			    items_json=CAST(:items AS jsonb),items_checksum=:checksum,lease_owner=NULL,lease_until=NULL,error_code=NULL,completed_at=CURRENT_TIMESTAMP
			WHERE id=:id AND request_id=:request AND extraction_status='CLAIMED'
			""", new MapSqlParameterSource("id", id).addValue("request", requestId).addValue("sha", requestSha256).addValue("response", responseText)
			.addValue("items", json.writeValueAsString(items)).addValue("checksum", items.checksum()));
		if (updated != 1) throw new IllegalStateException("Notice extraction claim was lost");
	}

	/** @param rejected 응답을 받았지만 분석 입력으로 쓸 수 없음(REJECTED). 아니면 호출 실패(FAILED) */
	public void fail(UUID id, UUID requestId, boolean rejected, String errorCode, String requestSha256, String responseText) {
		jdbc.update("""
			UPDATE notice_llm_extractions SET extraction_status=:status,error_code=:code,request_sha256=:sha,response_text=:response,
			    lease_owner=NULL,lease_until=NULL,completed_at=CURRENT_TIMESTAMP
			WHERE id=:id AND request_id=:request AND extraction_status='CLAIMED'
			""", new MapSqlParameterSource("id", id).addValue("request", requestId).addValue("status", rejected ? "REJECTED" : "FAILED")
			.addValue("code", errorCode).addValue("sha", requestSha256).addValue("response", responseText));
	}

	private Row row(java.sql.ResultSet rs) throws java.sql.SQLException {
		String items = rs.getString("items_json");
		String manifest = rs.getString("document_manifest_json");
		return new Row(rs.getObject("id", UUID.class), rs.getObject("opportunity_revision_id", UUID.class), rs.getString("documents_checksum"),
			rs.getString("model_version"), rs.getString("prompt_version"), rs.getString("extraction_status"), rs.getInt("attempt_no"),
			rs.getObject("request_id", UUID.class), rs.getString("error_code"),
			items == null ? null : json.readValue(items, NoticeExtractionItems.class), rs.getString("items_checksum"),
			manifest == null ? List.of() : List.of(json.readValue(manifest, NoticeExtractionResponseReader.ManifestDocument[].class)));
	}
}
