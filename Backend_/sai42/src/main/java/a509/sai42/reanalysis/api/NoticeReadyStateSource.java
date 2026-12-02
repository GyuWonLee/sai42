package a509.sai42.reanalysis.api;

import java.util.Optional;
import java.util.UUID;

/**
 * READY·채택 변경 접수 재검사용 BE2 포트(BE3 11-06 요청: reanalysis.api 포트 + BE2 notice 구현).
 *
 * <ul>
 *   <li>{@link #currentTransition}: 공고 버전(신청 단위 003이면 부모 공고 003 기준)의 현재 품질 전이. READY 이벤트의
 *       {@code ready.transition}과 대조한다(transitionId = 부모 015 id = READY eventId).</li>
 *   <li>{@link #checkAdoption}: {@code fn_be2_check_current_adoption}과 같은 판정. 신청 단위면 부모 공고의 S0를 본다(B7).
 *       MATCHES만 접수, POINTER_ADVANCED는 STALE_IGNORED, MISMATCH·NO_ADOPTION은 오류(BE3 접수 규칙).</li>
 * </ul>
 */
public interface NoticeReadyStateSource {

	/** 버전이 없거나 전이 기록이 없으면 빈 값. */
	Optional<CurrentTransition> currentTransition(UUID noticeVersionId);

	/** @return MATCHES / POINTER_ADVANCED / MISMATCH / NO_ADOPTION */
	String checkAdoption(UUID noticeVersionId, long pointerSeq, UUID bundleId);

	/**
	 * @param noticeVersionId       요청한 버전(단위 003 또는 공고 003)
	 * @param parentNoticeVersionId 전이가 기록된 공고 003(공고 버전이면 자기 자신)
	 * @param overallStatus         현재 overall(READY·NOT_READY·BLOCKED 등)
	 * @param transitionId          현재 부모 015 전이 id
	 * @param transitionSeq         현재 전이 seq
	 */
	record CurrentTransition(UUID noticeVersionId, UUID parentNoticeVersionId, String overallStatus, UUID transitionId,
							 long transitionSeq) {
	}
}
