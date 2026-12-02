package a509.sai42.company.profile;

import java.time.Instant;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.outbox.ReanalysisRequest.ChangedResource;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.outbox.CompanyOutboxWriter;
import a509.sai42.company.outbox.CompanyOutboxWriter.Event;

/**
 * 프로필 확정에 따른 재분석 요청 기록(ERD 138 company_outbox_events, API 10.1). 확정·가입과 같은 트랜잭션에서 쓴다.
 * <ul>
 *   <li>내용이 바뀐 버전만 보낸다(같은 근거 범위의 직전 확정 버전과 profile_hash가 다르거나 첫 버전)</li>
 *   <li>PUBLIC_ONLY는 활성 관리자 후보가 있을 때만(API 4.9·10.1). COMPANY_SHARED 버전은 연결 회원이 있을 때만 만들어진다</li>
 *   <li>관리자 후보가 새로 생기면 최신 PUBLIC_ONLY 버전을 아직 보내지 않았을 때 보낸다(확정 당시 후보가 없던 경우)</li>
 *   <li>changeType: 근거 범위의 첫 요청이면 ADDED, 이후 MODIFIED</li>
 *   <li>changedResource: {type: COMPANY_PROFILE, id: 053 id, version: revision_no}</li>
 * </ul>
 */
@Component
public class ProfileChangeOutbox {

	static final String EVENT_TYPE = "company.profile.changed.v1";
	static final String TRIGGER = "COMPANY_PROFILE_CHANGED";
	static final String RESOURCE_TYPE = "COMPANY_PROFILE";

	private final NamedParameterJdbcTemplate jdbc;
	private final CompanyOutboxWriter writer;
	private final MembershipQueryService memberships;

	public ProfileChangeOutbox(NamedParameterJdbcTemplate jdbc, CompanyOutboxWriter writer,
		MembershipQueryService memberships) {
		this.jdbc = jdbc;
		this.writer = writer;
		this.memberships = memberships;
	}

	/**
	 * 확정한 버전이 보낼 대상이면 outbox 1행을 남긴다.
	 *
	 * @param firstOfBasis 그 근거 범위의 첫 확정 버전이면 true(ADDED)
	 * @param changed      직전 버전과 내용이 다르거나 첫 버전이면 true
	 * @param requestedBy  확정을 일으킨 회원(직접 보완 등). 수집 후 자동 확정 같은 시스템 변경이면 null
	 * @param removed      근거를 지운 변경이면 true(REMOVED, 10.1. 무효화는 10.2로 먼저 했다)
	 * @param cause        원인·변경 자원을 지정하는 변경(문서 값 확인 등). 프로필 변경이면 null. 회원 근거 원인이라
	 *                     COMPANY_SHARED에만 쓰고, 같은 확정에서 PUBLIC_ONLY 내용이 바뀌었으면 프로필 변경으로 보낸다
	 * @return 기록한 행 ID(= dispatchRequestId). 보내지 않으면 null
	 */
	UUID record(UUID companyId, DataBasis dataBasis, UUID revisionId, long revisionNo, boolean firstOfBasis,
		boolean changed, UUID requestedBy, boolean removed, Cause cause, Instant now) {
		// 근거 삭제처럼 프로필이 그대로여도 그 근거를 쓴 분석을 다시 돌려야 하는 원인은 연결 회원용에 남긴다.
		// 공개 프로필(PUBLIC_ONLY)은 회원 문서·보완값을 쓰지 않아 다시 돌릴 분석이 없다
		boolean dispatchUnchanged = cause != null && cause.evenIfUnchanged() && dataBasis == DataBasis.COMPANY_SHARED;
		if (!changed && !dispatchUnchanged
			|| dataBasis == DataBasis.PUBLIC_ONLY && !memberships.hasActiveAdminCandidate(companyId)) {
			return null;
		}
		if (cause != null && dataBasis == DataBasis.COMPANY_SHARED) {
			return writer.record(new Event(cause.eventType(), companyId, dataBasis, cause.trigger(), cause.changeType(),
				cause.changedResource(), requestedBy, revisionNo, now));
		}
		return write(companyId, dataBasis, revisionId, revisionNo, removed ? "REMOVED" : firstOfBasis ? "ADDED"
			: "MODIFIED", requestedBy, now);
	}

	/**
	 * 프로필 변경이 아닌 원인의 재분석 요청(API 10.1 원인표). sourceVersions.companyProfileVersion은 새 확정 버전이다.
	 *
	 * @param changedResource 바뀐 자원(outbox aggregate_type·aggregate_id)
	 * @param evenIfUnchanged 프로필 내용이 같아도 연결 회원용(COMPANY_SHARED) 요청을 남기는지
	 */
	public record Cause(String eventType, String trigger, String changeType, ChangedResource changedResource,
						boolean evenIfUnchanged) {

		/**
		 * 문서 값 확인으로 근거가 더해졌다(COMPANY_EVIDENCE_CONFIRMED, ADDED, 변경 자원 = 문서·내용 버전).
		 */
		public static Cause evidenceConfirmed(UUID documentId, long contentVersion) {
			return new Cause("company.evidence.confirmed.v1", "COMPANY_EVIDENCE_CONFIRMED", "ADDED",
				document(documentId, contentVersion), false);
		}

		/**
		 * 문서를 지웠다(COMPANY_EVIDENCE_DELETED, REMOVED, 변경 자원 = 문서·내용 버전). 그 문서를 근거로 쓴 분석은 프로필이
		 * 같아도 다시 돌려야 하므로 내용이 같아도 요청을 남긴다.
		 */
		public static Cause evidenceDeleted(UUID documentId, long contentVersion) {
			return new Cause("company.evidence.deleted.v1", "COMPANY_EVIDENCE_DELETED", "REMOVED",
				document(documentId, contentVersion), true);
		}

		/**
		 * 관리자 이의제기 인정으로 옛 관리자 권한을 회수했다(ADMIN_AUTHORITY_REVOKED, REMOVED, 변경 자원 = 옛 관리자 연결).
		 * 옛 관리자 자료가 판정 근거에서 빠졌으므로 프로필이 같아도 요청을 남긴다.
		 *
		 * @param previousAdminMemberId 옛 관리자의 회원 연결(140) ID
		 */
		public static Cause adminAuthorityRevoked(UUID previousAdminMemberId) {
			return new Cause("company.admin.authority.revoked.v1", "ADMIN_AUTHORITY_REVOKED", "REMOVED",
				new ChangedResource("COMPANY_MEMBER", previousAdminMemberId.toString(), null), true);
		}

		private static ChangedResource document(UUID documentId, long contentVersion) {
			return new ChangedResource("COMPANY_DOCUMENT", documentId.toString(), contentVersion);
		}
	}

	/**
	 * 관리자 후보가 등록됐을 때 그 후보가 볼 공개 프로필(PUBLIC_ONLY) 분석을 요청한다. 가입과 같은 트랜잭션에서 부른다.
	 * 확정 버전이 없거나(확정 때 후보가 있으니 그때 보낸다) 최신 버전을 이미 보냈으면 남기지 않는다.
	 *
	 * @return 기록한 행 ID. 남기지 않으면 null
	 */
	public UUID recordForNewCandidate(UUID companyId, UUID candidateUserId, Instant now) {
		// 최신 PUBLIC_ONLY 확정 버전과, 그 버전·범위로 요청을 남긴 적이 있는지
		return jdbc.query("""
			SELECT r.id, r.revision_no,
			       EXISTS (SELECT 1 FROM company_outbox_events o WHERE o.company_id = r.company_id
			               AND o.data_basis = 'PUBLIC_ONLY' AND o.aggregate_id = r.id) AS sent,
			       EXISTS (SELECT 1 FROM company_outbox_events o WHERE o.company_id = r.company_id
			               AND o.data_basis = 'PUBLIC_ONLY') AS basis_sent
			FROM company_profile_revisions r
			WHERE r.company_id = :companyId AND r.data_basis = 'PUBLIC_ONLY' AND r.profile_status = 'FINALIZED'
			ORDER BY r.revision_no DESC
			LIMIT 1
			""", new MapSqlParameterSource("companyId", companyId), (rs, rowNum) -> new Latest(
			rs.getObject("id", UUID.class), rs.getLong("revision_no"), rs.getBoolean("sent"),
			rs.getBoolean("basis_sent")))
			.stream().findFirst()
			.filter(latest -> !latest.sent())
			.map(latest -> write(companyId, DataBasis.PUBLIC_ONLY, latest.revisionId(), latest.revisionNo(),
				latest.basisSent() ? "MODIFIED" : "ADDED", candidateUserId, now))
			.orElse(null);
	}

	private record Latest(UUID revisionId, long revisionNo, boolean sent, boolean basisSent) {
	}

	private UUID write(UUID companyId, DataBasis dataBasis, UUID revisionId, long revisionNo, String changeType,
		UUID requestedBy, Instant now) {
		return writer.record(new Event(EVENT_TYPE, companyId, dataBasis, TRIGGER, changeType,
			new ChangedResource(RESOURCE_TYPE, revisionId.toString(), revisionNo), requestedBy, revisionNo, now));
	}
}
