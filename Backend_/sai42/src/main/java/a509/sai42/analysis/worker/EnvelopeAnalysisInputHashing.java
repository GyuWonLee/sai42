package a509.sai42.analysis.worker;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import a509.sai42.analysis.input.FixedInputEnvelope;
import a509.sai42.analysis.input.FixedInputEnvelopeAssembler;
import a509.sai42.analysis.input.FixedInputEnvelopeAssembler.Catalog;
import a509.sai42.analysis.input.FixedInputEnvelopeAssembler.CompanyEvidence;
import a509.sai42.analysis.input.FixedInputEnvelopeAssembler.ResultSetSeal;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim;
import tools.jackson.databind.node.ObjectNode;

/**
 * 101 입력 해시 = 전체 고정 봉투 {@code be3-fixed-input/v1}의 해시(§10, D1~D5 확정 11-11). 봉투에 필요한 값 가운데 고정 입력에 없는 것을 읽는다.
 * <ul>
 *   <li>결과 묶음 봉인: 채택 묶음의 검토 스냅샷(S2)이 채택한 R들의 봉인 해시·형식(BE2 원문).</li>
 *   <li>기업 근거: 입력 고정과 같은 규칙으로 고른 확정 프로필(054)의 056 행 UUID·해시.</li>
 * </ul>
 * 봉투를 만들 수 없으면(봉인 전 R, 봉인 형식 없는 R, 값 없는 가중치 등) {@link IllegalStateException}으로 알리고, 운영 조립이 유료 호출 전에 보류한다.
 */
public class EnvelopeAnalysisInputHashing implements AnalysisInputHashing {

	private final NamedParameterJdbcTemplate jdbc;
	private final Catalog catalog;

	public EnvelopeAnalysisInputHashing(NamedParameterJdbcTemplate jdbc, Catalog catalog) {
		this.jdbc = jdbc;
		this.catalog = catalog;
	}

	@Override
	public String inputHash(Claim claim, NoticeFixedInputSource.FixedInput input) {
		return FixedInputEnvelope.inputHash(envelope(claim, input));
	}

	/** 봉투(형식 검사 통과본). 101 {@code fixed_input_json}에 남길 때도 이 값을 쓴다. */
	public ObjectNode envelope(Claim claim, NoticeFixedInputSource.FixedInput input) {
		var profile = profile(claim);
		try {
			return FixedInputEnvelopeAssembler.envelope(
				new FixedInputEnvelopeAssembler.Subject(claim.companyId(), claim.noticeId(), claim.basis().name()), input,
				resultSets(input.bundleId()), profile.revisionNo(), companyEvidence(profile.id()), List.of(), catalog);
		} catch (IllegalArgumentException e) {
			throw new IllegalStateException("INPUT_ENVELOPE_NOT_READY: " + e.getMessage(), e);
		}
	}

	private List<ResultSetSeal> resultSets(UUID bundle) {
		// 원문 추출 모드(11-17): 묶음이 공고 추출이면 추출 행 하나가 봉인된 결과 묶음 자리다(형식 be3-notice-extraction/v1, 해시 = 추출 항목 해시)
		List<ResultSetSeal> extracted = jdbc.query("""
			SELECT id, items_checksum FROM notice_llm_extractions WHERE id=:bundle AND extraction_status='SUCCEEDED'
			""", new MapSqlParameterSource("bundle", bundle), (rs, n) -> new ResultSetSeal(rs.getObject("id", UUID.class),
			a509.sai42.analysis.notice.NoticeExtractionItems.SCHEMA_VERSION, rs.getString("items_checksum")));
		if (!extracted.isEmpty()) return extracted;
		List<ResultSetSeal> sets = jdbc.query("""
			SELECT DISTINCT s.id, s.set_status::text AS status, s.seal_schema_version, s.content_hash
			FROM notice_adoption_bundle b
			JOIN notice_review_input_adoption a ON a.review_snapshot_id=b.review_snapshot_id
			JOIN notice_result_set s ON s.id=a.result_set_id
			WHERE b.id=:bundle
			""", new MapSqlParameterSource("bundle", bundle), (rs, n) -> {
			if (!"SEALED".equals(rs.getString("status"))) {
				throw new IllegalStateException("INPUT_ENVELOPE_NOT_READY: adopted result set " + rs.getObject("id") + " is not sealed");
			}
			return new ResultSetSeal(rs.getObject("id", UUID.class), rs.getString("seal_schema_version"), rs.getString("content_hash"));
		});
		if (sets.isEmpty()) throw new IllegalStateException("INPUT_ENVELOPE_NOT_READY: adoption bundle " + bundle + " has no adopted result set");
		return sets;
	}

	private record Profile(UUID id, long revisionNo) {
	}

	/** {@link AnalysisInputFixingRepository}와 같은 규칙: 점유의 프로필 버전(없으면 최신) 확정본. */
	private Profile profile(Claim claim) {
		List<Map<String, Object>> found = jdbc.queryForList("""
			SELECT id, revision_no FROM company_profile_revisions
			WHERE company_id=:company AND data_basis=:basis AND profile_status='FINALIZED'
			  AND (CAST(:no AS bigint) IS NULL OR revision_no=:no)
			ORDER BY revision_no DESC LIMIT 1
			""", new MapSqlParameterSource("company", claim.companyId()).addValue("basis", claim.basis().name())
			.addValue("no", claim.profileVersion()));
		if (found.isEmpty()) throw new IllegalStateException("No finalized company profile for the claim");
		return new Profile((UUID) found.getFirst().get("id"), ((Number) found.getFirst().get("revision_no")).longValue());
	}

	private List<CompanyEvidence> companyEvidence(UUID profile) {
		return jdbc.query("SELECT id, evidence_hash FROM company_profile_revision_evidence WHERE company_profile_revision_id=:profile",
			new MapSqlParameterSource("profile", profile),
			(rs, n) -> new CompanyEvidence(rs.getObject("id", UUID.class), rs.getString("evidence_hash")));
	}
}
