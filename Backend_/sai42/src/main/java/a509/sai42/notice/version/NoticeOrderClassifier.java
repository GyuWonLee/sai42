package a509.sai42.notice.version;

import java.util.Objects;
import java.util.Set;

/**
 * 관측한 공고·차수를 이미 알고 있는 공고·차수와 비교해 분류한다(NTC-001·NTC-006).
 *
 * <ul>
 *   <li>공고가 없으면 {@link Kind#NEW_NOTICE}. 재공고로 새 공고번호가 부여된 경우도 여기서는 새 공고다.
 *       기존 공고와의 RENOTICE 관계(004)를 무엇으로 찾는지는 정해지지 않아 판단하지 않는다.</li>
 *   <li>공고는 있고 차수가 처음이면 {@link Kind#NEW_ORDER}(새 차수 = 새 버전 후보).</li>
 *   <li>같은 차수가 이미 있으면 {@link Kind#KNOWN_ORDER}. 내용이 바뀐 정정 수집본인지 단순 재수집인지는
 *       003 {@code input_hash} 정의가 정해진 뒤 판단한다.</li>
 * </ul>
 *
 * <p>차수는 원천 문자열 그대로 비교한다. 숫자 크기·정렬로 최신 여부를 판단하지 않는다(ERD 003).</p>
 */
public final class NoticeOrderClassifier {

	private NoticeOrderClassifier() {
	}

	/**
	 * @param noticeExists      같은 식별 키의 002 공고가 있는지
	 * @param knownNoticeOrders 그 공고에서 이미 기록한 원천 차수들. 공고가 없으면 비어 있어야 한다
	 */
	public static Kind classify(String sourceNoticeOrder, boolean noticeExists, Set<String> knownNoticeOrders) {
		Objects.requireNonNull(sourceNoticeOrder, "sourceNoticeOrder");
		Objects.requireNonNull(knownNoticeOrders, "knownNoticeOrders");
		if (!noticeExists) {
			if (!knownNoticeOrders.isEmpty()) {
				throw new IllegalArgumentException("공고가 없는데 기록된 차수가 있습니다.");
			}
			return Kind.NEW_NOTICE;
		}
		return knownNoticeOrders.contains(sourceNoticeOrder) ? Kind.KNOWN_ORDER : Kind.NEW_ORDER;
	}

	public enum Kind {
		NEW_NOTICE, NEW_ORDER, KNOWN_ORDER
	}
}
