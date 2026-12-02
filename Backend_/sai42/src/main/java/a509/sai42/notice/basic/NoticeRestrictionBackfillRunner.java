package a509.sai42.notice.basic;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.notice.collection.NoticeLookupFetcher;
import a509.sai42.notice.collection.input.NoticeLookupInput;
import a509.sai42.notice.version.NoticeDraftInputs.Lookup;
import a509.sai42.notice.version.NoticeInputComponents;

/**
 * 제한 조건 저장(2026-11-05) 전에 확정된 FINALIZED 버전의 면허 제한·참가 가능 지역 행을 채운다.
 *
 * <ul>
 *   <li><b>대상</b>: 공고마다 가장 최신 FINALIZED 버전 중, 봉인된 입력 구성({@code input_components_json})에서 면허 제한 또는 참가 가능
 *       지역이 COLLECTED인데 그 종류의 행이 하나도 없는 것. EMPTY(정상 0건)는 채울 것이 없어 대상이 아니다.</li>
 *   <li><b>검증</b>: 조건 조회 원응답은 041에 남지 않아(NOT_STORED) 원천을 다시 호출한다(트랜잭션 밖). 다시 받은 결과가 COLLECTED이고
 *       해시가 봉인된 {@code content_sha256}과 <b>같을 때만</b> 그 종류를 채운다. 다르면(원천이 바뀜) 쓰지 않고 WARN — 바뀐 원천은
 *       다음 수집에서 새 DRAFT로 들어간다.</li>
 *   <li><b>쓰기</b>: 건마다 각자 트랜잭션으로 {@link NoticeRestrictionWriter#fillSealed}(행이 없을 때만 삽입, 갱신·삭제 없음).
 *       봉인 값(003 해시·입력 구성)은 바꾸지 않는다.</li>
 *   <li>한 건이 실패해도 다음 건으로 넘어간다. 불일치·실패한 건은 다음 실행에 다시 대상이 되므로, 채운 뒤에는 스위치를 끈다.</li>
 *   <li><b>기초금액(017, 11-09)</b>: 같은 규칙으로 봉인 {@code basis_amount}가 COLLECTED인데 017 행이 없는 버전도 대상이다(운영 46행 중
 *       신청 단위를 만들지 못한 1개 버전). 채우면 신청 단위 백필이 분류 번호로 단위 키를 정할 수 있다. 해시가 다르면 채우지 않는다
 *       — 그 확정 버전은 고치지 않고, 바뀐 원천은 새 버전으로 들어가며 BE3가 옛 버전 139를 이전 세대로 닫는다.</li>
 * </ul>
 */
@Service
public class NoticeRestrictionBackfillRunner {

	public static final String POLICY_VERSION = "restriction-backfill-v1";
	public static final String PURPOSE = "RESTRICTION_BACKFILL";
	private static final Logger log = LoggerFactory.getLogger(NoticeRestrictionBackfillRunner.class);

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeLookupFetcher fetcher;
	private final NoticeRestrictionWriter writer;
	private final TransactionTemplate transaction;

	public NoticeRestrictionBackfillRunner(NamedParameterJdbcTemplate jdbc, NoticeLookupFetcher fetcher,
		NoticeRestrictionWriter writer, PlatformTransactionManager transactionManager) {
		this.jdbc = jdbc;
		this.fetcher = fetcher;
		this.writer = writer;
		this.transaction = new TransactionTemplate(transactionManager);
	}

	/** 한 번 실행: 대상 최대 {@code limit}건을 차례로 채운다. */
	public Summary runOnce(int limit, int pageSize, int maxPages) {
		int filled = 0;
		int mismatched = 0;
		int failed = 0;
		List<Candidate> candidates = candidates(limit);
		for (Candidate candidate : candidates) {
			try {
				switch (backfill(candidate, pageSize, maxPages)) {
					case FILLED -> filled++;
					case MISMATCHED -> mismatched++;
					case NOTHING -> {
					}
				}
			} catch (RuntimeException e) {
				failed++;
				log.warn("확정 버전 제한 조건 채우기 실패 revisionId={} noticeNo={}: {}", candidate.revisionId(),
					candidate.noticeNo(), e.toString());
			}
		}
		Summary summary = new Summary(candidates.size(), filled, mismatched, failed);
		log.info("확정 버전 제한 조건 채우기 실행: 대상 {}, 채움 {}, 원천 변경 {}, 실패 {}", summary.candidates(), summary.filled(),
			summary.mismatched(), summary.failed());
		return summary;
	}

	/** 대상: 공고별 최신 FINALIZED, 봉인 입력이 COLLECTED인데 해당 행이 없는 종류가 있는 버전. 확정 시각 최신순. */
	public List<Candidate> candidates(int limit) {
		return jdbc.query("""
			SELECT v.id, o.notice_no, v.source_notice_order,
			       v.input_components_json->'components'->'basis_amount'->>'status' AS basis_status,
			       v.input_components_json->'components'->'basis_amount'->>'content_sha256' AS basis_sha,
			       v.input_components_json->'components'->'license_limit'->>'status' AS license_status,
			       v.input_components_json->'components'->'license_limit'->>'content_sha256' AS license_sha,
			       v.input_components_json->'components'->'participation_region'->>'status' AS region_status,
			       v.input_components_json->'components'->'participation_region'->>'content_sha256' AS region_sha
			FROM opportunity_revision v
			JOIN opportunity o ON o.id = v.opportunity_id
			WHERE v.revision_status = 'FINALIZED'
			  AND NOT EXISTS (SELECT 1 FROM opportunity_revision n WHERE n.opportunity_id = v.opportunity_id
			                  AND n.revision_status = 'FINALIZED' AND n.revision_no > v.revision_no)
			  AND ((v.input_components_json->'components'->'license_limit'->>'status' = 'COLLECTED'
			        AND NOT EXISTS (SELECT 1 FROM notice_license_limit_group g WHERE g.opportunity_revision_id = v.id))
			    OR (v.input_components_json->'components'->'participation_region'->>'status' = 'COLLECTED'
			        AND NOT EXISTS (SELECT 1 FROM notice_region_limit r WHERE r.opportunity_revision_id = v.id))
			    OR (v.input_components_json->'components'->'basis_amount'->>'status' = 'COLLECTED'
			        AND NOT EXISTS (SELECT 1 FROM notice_base_amount b WHERE b.opportunity_revision_id = v.id)))
			ORDER BY v.finalized_at DESC NULLS LAST, v.id
			LIMIT :limit
			""", new MapSqlParameterSource("limit", limit), (rs, i) -> {
			UUID id = rs.getObject("id", UUID.class);
			MapSqlParameterSource rev = new MapSqlParameterSource("rev", id);
			// 이미 행이 있는 종류는 COLLECTED여도 다시 부르지 않는다(빈 종류만 원천 재조회)
			return new Candidate(id, rs.getString("notice_no"), rs.getString("source_notice_order"),
				missing("notice_license_limit_group", rev) ? rs.getString("license_status") : null, rs.getString("license_sha"),
				missing("notice_region_limit", rev) ? rs.getString("region_status") : null, rs.getString("region_sha"),
				missing("notice_base_amount", rev) ? rs.getString("basis_status") : null, rs.getString("basis_sha"));
		});
	}

	private boolean missing(String table, MapSqlParameterSource rev) {
		return !Boolean.TRUE.equals(jdbc.queryForObject(
			"SELECT EXISTS (SELECT 1 FROM " + table + " WHERE opportunity_revision_id = :rev)", rev, Boolean.class));
	}

	/** 한 건: 행이 없고 봉인이 COLLECTED인 종류만 다시 받아 비교하고, 해시가 같은 종류만 채운다. */
	public Outcome backfill(Candidate candidate, int pageSize, int maxPages) {
		List<Map<String, String>> license = sealedItems(candidate, NoticeLookupInput.LICENSE_LIMIT,
			candidate.licenseStatus(), candidate.licenseSha(), pageSize, maxPages);
		List<Map<String, String>> region = sealedItems(candidate, NoticeLookupInput.PARTICIPATION_REGION,
			candidate.regionStatus(), candidate.regionSha(), pageSize, maxPages);
		List<Map<String, String>> basis = sealedItems(candidate, NoticeLookupInput.BASIS_AMOUNT,
			candidate.basisStatus(), candidate.basisSha(), pageSize, maxPages);
		boolean mismatch = (isCollected(candidate.licenseStatus()) && license == null)
			|| (isCollected(candidate.regionStatus()) && region == null)
			|| (isCollected(candidate.basisStatus()) && basis == null);
		if (license == null && region == null && basis == null) {
			return mismatch ? Outcome.MISMATCHED : Outcome.NOTHING;
		}
		NoticeRestrictionWriter.Result result = transaction.execute(status ->
			writer.fillSealed(candidate.revisionId(), license, region, basis));
		log.info("확정 버전 제한 조건 채움 revisionId={} noticeNo={} 면허 항목 {}, 지역 {}, 기초금액 {}{}", candidate.revisionId(),
			candidate.noticeNo(), Objects.requireNonNull(result).licenseLimits(), result.regions(), result.baseAmounts(),
			mismatch ? " (일부 종류는 원천 변경으로 건너뜀)" : "");
		return mismatch ? Outcome.MISMATCHED : Outcome.FILLED;
	}

	/** 봉인 상태가 COLLECTED면 다시 받아 해시가 같을 때 항목을, 다르면 null. COLLECTED가 아니면 null(채울 것 없음). */
	private List<Map<String, String>> sealedItems(Candidate candidate, NoticeLookupInput input, String sealedStatus,
		String sealedSha, int pageSize, int maxPages) {
		if (!isCollected(sealedStatus)) {
			return null;
		}
		Lookup fetched = fetcher.fetchWithoutJob(input, candidate.noticeNo(), candidate.noticeOrder(), POLICY_VERSION,
			PURPOSE, candidate.revisionId(), pageSize, maxPages);
		NoticeInputComponents.Component component = fetched.component();
		if (component.status() != NoticeInputComponents.Status.COLLECTED
			|| !Objects.equals(component.contentSha256(), sealedSha)) {
			log.warn("확정 버전 제한 조건 원천 변경으로 채우지 않음 revisionId={} noticeNo={} 조회={} 봉인={} 현재={}/{}",
				candidate.revisionId(), candidate.noticeNo(), input.operationName(), sealedSha, component.status(),
				component.contentSha256());
			return null;
		}
		return fetched.items();
	}

	private static boolean isCollected(String status) {
		return NoticeInputComponents.Status.COLLECTED.name().equals(status);
	}

	/** 상태가 null이면 그 종류는 이미 행이 있거나 봉인 상태를 모르는 것 — 다시 부르지 않는다. */
	public record Candidate(UUID revisionId, String noticeNo, String noticeOrder, String licenseStatus, String licenseSha,
					 String regionStatus, String regionSha, String basisStatus, String basisSha) {
	}

	public enum Outcome {
		FILLED, MISMATCHED, NOTHING
	}

	/**
	 * @param candidates 이번 실행에서 본 대상 수
	 * @param filled     한 종류 이상 채운 버전 수
	 * @param mismatched 원천이 바뀌어 한 종류 이상 채우지 않은 버전 수(다른 종류는 채웠을 수 있음)
	 * @param failed     호출·저장 실패 수
	 */
	public record Summary(int candidates, int filled, int mismatched, int failed) {
	}
}
