package a509.sai42.company.abandonment;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.analysis.AnalysisInvalidation;
import a509.sai42.common.analysis.AnalysisInvalidation.Target;
import a509.sai42.common.analysis.AnalysisInvalidator;
import a509.sai42.company.abandonment.CompanyAbandonmentRepository.Pending;
import a509.sai42.company.document.DocumentDeletionService;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.ProfileFinalizer.FinalizedRevision;
import a509.sai42.company.profile.supplement.ProfileItemService;
import a509.sai42.conversation.ConversationPurgeService;
import a509.sai42.notice.retention.CompanyNoticeDataCleanup;

/**
 * 마지막 연결 회원이 떠난 기업의 회원 작성 자료 정리(ERD 156). 기업 하나를 한 트랜잭션으로 끝내 "반쯤 지운 상태"가 없다.
 * <ol>
 *   <li>분석 무효화(기업 잠금 전): 기업 단위(COMPANY_ABANDONED, 이 기업의 공유·공개 분석 전체) → 지우지 않은 문서·ACTIVE 보완
 *       항목마다</li>
 *   <li>기업 잠금 → 정리 대기 재확인(없으면 중단·전체 롤백) → AI 대화 파기(AI ConversationPurgeService)</li>
 *   <li>문서 삭제(6.12B 삭제와 같음, 사유 COMPANY_ABANDONED·삭제자 없음) → 남은 보완 항목 삭제 버전 → 공고 자료
 *       정리(purgeCompany) → 관심 분야·자동 수집 제외 삭제·회원이 확인한 사업장 후보 미확인으로 → 공공 자료 기준 시각 → 재확정(옛 공공 자료 없이) → 회원 입력 내용 비우기(이번 재확정본 제외,
 *       CompanyAbandonmentPurgeRepository) → 완료</li>
 * </ol>
 * 원본 파일·AI 색인은 커밋 뒤 기존 정리 장치가 지운다. 기업 행과 공공 수집 원본은 지우지 않는다(다른 표가 FK로 가리키고 관측은
 * 추가 전용). 대신 기준 시각 전 공공 자료는 프로필에 쓰지 않는다.
 * 보관 기간이 지난 기업에 새 관리자가 연결되면 연결 전에 같은 트랜잭션에서 이 정리를 먼저 끝낸다(옛 자료가 보이지 않게).
 */
@Service
@EnableConfigurationProperties(CompanyAbandonmentProperties.class)
public class CompanyAbandonmentCleanup {

	// 053 change_reason
	static final String CHANGE_REASON = "COMPANY_ABANDONED";
	// 기업 단위 분석 무효화(API 10.2, 이 기업의 공유·공개 분석 전체, 분석 결과 내용도 `analysis` 모듈이 비운다).
	// 값은 CHANGE_REASON과 같지만 쓰임이 달라 따로 둔다
	static final String INVALIDATION_REASON = "COMPANY_ABANDONED";
	static final String INVALIDATION_TARGET = "COMPANY";

	private final CompanyAbandonmentRepository abandonments;
	private final DocumentDeletionService documents;
	private final ProfileItemService supplements;
	private final CompanyNoticeDataCleanup notices;
	private final ProfileFinalizer finalizer;
	private final CompanyAbandonmentProperties properties;
	private final AnalysisInvalidator invalidator;
	private final CompanyAbandonmentPurgeRepository purges;
	private final ConversationPurgeService conversations;

	public CompanyAbandonmentCleanup(CompanyAbandonmentRepository abandonments, DocumentDeletionService documents,
		ProfileItemService supplements, CompanyNoticeDataCleanup notices, ProfileFinalizer finalizer,
		CompanyAbandonmentProperties properties, AnalysisInvalidator invalidator, CompanyAbandonmentPurgeRepository purges,
		ConversationPurgeService conversations) {
		this.invalidator = invalidator;
		this.purges = purges;
		this.conversations = conversations;
		this.abandonments = abandonments;
		this.documents = documents;
		this.supplements = supplements;
		this.notices = notices;
		this.finalizer = finalizer;
		this.properties = properties;
	}

	/**
	 * 정리 본체. 호출한 쪽 트랜잭션에서 실행하고, 실패하면 무효화까지 전부 되돌린다.
	 *
	 * @throws IllegalStateException 기업을 잠근 뒤 보니 정리 대기가 없음(다른 실행이 끝냈거나 취소됨)
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void cleanUp(UUID companyId, Instant now) {
		// 무효화 ID·발생 시각은 정리 대기 건에서 정한다: 실패 뒤 재시도해도 `analysis` 모듈에 같은 요청이 가서 처음 결과를 받는다
		Pending expected = abandonments.findPending(companyId)
			.orElseThrow(() -> new IllegalStateException("정리 대기가 없습니다"));
		invalidator.invalidate(new AnalysisInvalidation(expected.id(), INVALIDATION_REASON, companyId,
			new Target(INVALIDATION_TARGET, companyId.toString()), expected.lastLeftAt().plus(properties.retention())));
		List<UUID> documentIds = documents.invalidateAllForAbandonment(companyId, now);
		supplements.invalidateAllForAbandonment(companyId, now);
		finalizer.lockCompany(companyId);
		Pending pending = abandonments.lockPending(companyId)
			.filter(locked -> locked.id().equals(expected.id()))
			.orElseThrow(() -> new IllegalStateException("정리 대기가 없거나 바뀌었습니다"));
		conversations.purgeCompanyConversations(companyId);
		documents.removeAllForAbandonment(companyId, documentIds, now);
		supplements.deleteAllForAbandonment(companyId, now);
		notices.purgeCompany(companyId);
		abandonments.deleteMemberSettings(companyId);
		abandonments.resetPublicData(companyId, now);
		List<UUID> finalized = finalizer.finalizeProfile(companyId, CHANGE_REASON, null, true).stream()
			.map(FinalizedRevision::revisionId).toList();
		purges.purge(companyId, finalized, now);
		abandonments.markDone(pending.id(), now);
	}

	/**
	 * 정리 대기 중인 기업에 최초 관리자가 연결되기 직전(기업 잠금 아래). 보관 기간 안이면 정리를 취소하고 자료를 남긴다.
	 * 보관 기간이 지났으면 지금 정리를 끝낸다.
	 *
	 * @return 정리했으면 true(연결 뒤 프로필을 다시 확정해야 한다)
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean beforeFirstAdmin(UUID companyId, Instant now) {
		return abandonments.lockPending(companyId).map(pending -> {
			if (pending.lastLeftAt().plus(properties.retention()).isAfter(now)) {
				abandonments.cancel(pending.id(), now);
				return false;
			}
			cleanUp(companyId, now);
			return true;
		}).orElse(false);
	}

	/**
	 * 처음 가입하는 기업처럼 다시 시작할 기업인지(가입·사업자 확인 판단용). 지금 연결된 사람이 아무도 없고, 가장 최근
	 * 정리가 끝났거나(DONE) 보관 기간이 지났는데 아직 정리 전(PENDING)이면 true다. 보관 기간 안 대기는 예전 자료를 이어 쓰는
	 * 재가입이라 false, 정리 사건이 없는 기업도 false다.
	 */
	@Transactional(readOnly = true)
	public boolean isFreshStart(UUID companyId, Instant now) {
		if (abandonments.hasCurrentConnection(companyId)) {
			return false;
		}
		return abandonments.latest(companyId).map(latest -> switch (latest.status()) {
			case "DONE" -> true;
			case "PENDING" -> !latest.lastLeftAt().plus(properties.retention()).isAfter(now);
			default -> false;
		}).orElse(false);
	}

	/**
	 * 보관 기간이 지났는데 아직 정리하지 않은 기업이면 지금 정리한다(기업 잠금 아래, 처음 가입처럼 다시 시작하기 전에 옛 자료를
	 * 먼저 지운다). 관리자 후보로 연결될 때도 쓴다. 보관 기간 안이면 아무것도 하지 않는다(취소는 첫 관리자 확정만 한다).
	 *
	 * @return 정리했으면 true
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean finishIfDue(UUID companyId, Instant now) {
		return abandonments.lockPending(companyId).map(pending -> {
			if (pending.lastLeftAt().plus(properties.retention()).isAfter(now)) {
				return false;
			}
			cleanUp(companyId, now);
			return true;
		}).orElse(false);
	}

	/**
	 * 정리 뒤 연결된 새 관리자 기준으로 다시 확정한다. 회원이 0명일 때는 연결 회원용 판이 만들어지지 않아, 이것을 하지 않으면
	 * 마지막 판(옛 보완값 포함)이 보인다.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void afterFirstAdmin(UUID companyId, UUID adminUserId) {
		finalizer.finalizeProfile(companyId, CHANGE_REASON, adminUserId, false);
	}
}
