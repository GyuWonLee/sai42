package a509.sai42.notice.version;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import a509.sai42.notice.version.NoticeRevisionFinalization.Candidate;
import a509.sai42.notice.version.NoticeRevisionFinalization.Outcome;
import a509.sai42.notice.version.NoticeRevisionFinalization.SkipReason;

/**
 * 공고 버전 최종화 한 번 실행. DRAFT 후보를 생성 순서로 페이지씩 읽어 {@link NoticeRevisionFinalization#finalizeIfReady}를
 * <b>한 건씩 각자 트랜잭션으로</b> 부른다.
 *
 * <ul>
 *   <li>한 건이 실패(예외)해도 롤백은 그 건만이고 다음 후보로 넘어간다. 실패는 WARN으로 남기고 집계한다.</li>
 *   <li>후보는 커서({@code created_at, id})로 넘기므로 오래 막혀 있는 DRAFT(첨부 PENDING 등)가 뒤의 후보를 가리지 않는다.
 *       한 실행에서 {@code maxPerRun}건까지 보고, 남으면 다음 실행이 처음부터 다시 본다.</li>
 *   <li>건너뛴 사유는 건별 DEBUG, 실행 요약(사유별 건수)은 INFO로 남긴다. 입력 해시 불일치·첨부 해시 불일치는 무결성 문제라 건별 WARN.
 *       더 새 버전 때문에 후보에서 빠진 옛 DRAFT 수도 요약에 넣는다(목록은 {@link NoticeRevisionFinalization#supersededDrafts}).</li>
 *   <li>서버가 여러 대여도 최종화는 002·003 잠금 아래에서 F1(DRAFT)을 다시 보므로 같은 버전을 두 번 봉인하지 않는다.</li>
 * </ul>
 */
@Service
public class NoticeFinalizationRunner {

	private static final Logger log = LoggerFactory.getLogger(NoticeFinalizationRunner.class);
	private static final int SUPERSEDED_SAMPLE = 1_000;

	private final NoticeRevisionFinalization finalization;

	public NoticeFinalizationRunner(NoticeRevisionFinalization finalization) {
		this.finalization = finalization;
	}

	public RunReport runOnce(int batchSize, int maxPerRun) {
		if (batchSize <= 0 || maxPerRun < batchSize) {
			throw new IllegalArgumentException("batchSize는 1 이상, maxPerRun은 batchSize 이상이어야 합니다.");
		}
		Map<SkipReason, Integer> skipped = new EnumMap<>(SkipReason.class);
		int examined = 0;
		int finalized = 0;
		int failed = 0;
		Candidate cursor = null;
		boolean truncated = false;
		while (true) {
			int limit = Math.min(batchSize, maxPerRun - examined);
			if (limit <= 0) {
				truncated = true;
				break;
			}
			List<Candidate> page = finalization.candidates(cursor, limit);
			for (Candidate candidate : page) {
				examined++;
				try {
					Outcome outcome = finalization.finalizeIfReady(candidate.revisionId());
					if (outcome instanceof Outcome.Finalized f) {
						finalized++;
						log.info("공고 버전 최종화: revision={} revisionNo={} transitionSeq={} overall={}", f.revisionId(),
							f.revisionNo(), f.transitionSeq(), f.quality().overallStatus());
					} else if (outcome instanceof Outcome.Skipped s) {
						skipped.merge(s.reason(), 1, Integer::sum);
						logSkipped(s);
					}
				} catch (RuntimeException e) {
					failed++;
					log.warn("공고 버전 최종화 실패(이 건만 롤백, 다음 후보 계속): revision={}", candidate.revisionId(), e);
				}
			}
			if (page.size() < limit) {
				break;
			}
			cursor = page.getLast();
		}
		int superseded = finalization.supersededDrafts(SUPERSEDED_SAMPLE).size();
		RunReport report = new RunReport(examined, finalized, Map.copyOf(skipped), failed, truncated, superseded);
		log.info("공고 버전 최종화 실행 종료: {}", report.summary());
		return report;
	}

	private static void logSkipped(Outcome.Skipped s) {
		if (s.reason() == SkipReason.INPUT_HASH_MISMATCH || s.reason() == SkipReason.ATTACHMENT_HASH_MISMATCH) {
			log.warn("공고 버전 최종화 보류(무결성): revision={} reason={} detail={}", s.revisionId(), s.reason(), s.detail());
		} else {
			log.debug("공고 버전 최종화 보류: revision={} reason={} detail={} latest={}", s.revisionId(), s.reason(), s.detail(),
				s.latestRevisionId());
		}
	}

	/**
	 * @param examined   검사한 후보 수
	 * @param finalized  FINALIZED로 봉인한 수
	 * @param skipped    건너뛴 사유별 수(DRAFT 유지)
	 * @param failed     예외로 그 건만 롤백한 수
	 * @param truncated  maxPerRun에 닿아 남은 후보를 다음 실행으로 미룸
	 * @param superseded 더 새 버전 때문에 후보에서 빠진 옛 DRAFT 수(최대 1000까지 셈)
	 */
	public record RunReport(int examined, int finalized, Map<SkipReason, Integer> skipped, int failed, boolean truncated,
							int superseded) {

		public RunReport {
			Objects.requireNonNull(skipped, "skipped");
		}

		public String summary() {
			return "examined=" + examined + " finalized=" + finalized + " skipped=" + skipped + " failed=" + failed
				+ " truncated=" + truncated + " supersededDrafts=" + superseded;
		}
	}
}
