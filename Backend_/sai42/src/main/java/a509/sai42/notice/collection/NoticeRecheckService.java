package a509.sai42.notice.collection;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;

import a509.sai42.notice.collection.NoticeCollectionService.CollectionWindow;
import a509.sai42.notice.collection.NoticeCollectionService.RunReport;

/**
 * 공고번호 재확인 조회(NTC-001, {@code inqryDiv=2}). 기간 수집 창이 지나간 뒤에 생긴 정정·취소를 놓치지 않도록, 아직 마감 전인 공고를
 * 공고번호로 다시 조회해 기존 수집 흐름(047 작업 → 041 → 002·003, 같은 차수 정정 수집본·새 차수·취소 판정)에 그대로 태운다.
 *
 * <ul>
 *   <li>대상: ANNOUNCEMENT, ACTIVE, 공개 버전 있음, 대표 마감(v1)이 아직 안 지났거나 미확정, 마지막 관측이 {@code minAge}보다 오래됨.
 *       오래 안 본 것부터 {@code batchSize}건.</li>
 *   <li>공고마다 작업 1개(정책 {@value NoticeCollectionService#RECHECK_POLICY_VERSION}, 같은 공고·같은 분이면 같은 멱등 키).
 *       한 건이 실패해도 다음 건으로 넘어간다.</li>
 *   <li>목록 API의 {@code inqryDiv=2}는 아직 실호출 미검증이라 스위치({@code NOTICE_RECHECK_ENABLED}) 기본 꺼짐. 켜기 전에 1회 실호출로
 *       응답이 그 공고의 차수들인지 확인한다.</li>
 * </ul>
 */
@Service
public class NoticeRecheckService {

	private static final Logger log = LoggerFactory.getLogger(NoticeRecheckService.class);

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeCollectionService collection;
	private final Clock clock;

	public NoticeRecheckService(NamedParameterJdbcTemplate jdbc, NoticeCollectionService collection, Clock clock) {
		this.jdbc = jdbc;
		this.collection = collection;
		this.clock = clock;
	}

	/** 재확인 대상 공고번호(오래 안 본 순). */
	public List<String> candidates(Instant now, Duration minAge, int limit) {
		return jdbc.queryForList("""
			SELECT o.notice_no
			FROM opportunity o
			JOIN LATERAL (SELECT r.id FROM opportunity_revision r
			              WHERE r.opportunity_id = o.id AND r.revision_status = 'FINALIZED'
			              ORDER BY r.revision_no DESC LIMIT 1) v ON true
			LEFT JOIN LATERAL (
			    SELECT CASE WHEN count(d.id) > 0 AND bool_and(d.interpretation_status = 'SUCCEEDED' AND d.ends_at IS NOT NULL)
			                THEN min(d.ends_at) END AS deadline
			    FROM opportunity_deadlines d
			    WHERE d.opportunity_revision_id = v.id AND d.is_required IS TRUE
			      AND d.requirement_policy_version = 'notice-deadline/v1') dl ON true
			WHERE o.unit_type = 'ANNOUNCEMENT' AND o.record_status = 'ACTIVE'
			  AND o.last_seen_at < :seenBefore
			  AND (dl.deadline IS NULL OR dl.deadline >= :now)
			ORDER BY o.last_seen_at, o.id
			LIMIT :limit
			""", new MapSqlParameterSource("now", Timestamp.from(now))
			.addValue("seenBefore", Timestamp.from(now.minus(minAge))).addValue("limit", limit), String.class);
	}

	public Summary runOnce(Duration minAge, int limit) {
		Instant now = clock.instant();
		List<String> targets = candidates(now, minAge, limit);
		List<String> failed = new ArrayList<>();
		int ran = 0;
		for (String noticeNo : targets) {
			try {
				RunReport report = collection.collect(CollectionWindow.recheck(noticeNo, now));
				if (report.skipped()) {
					log.warn("공고 재확인 건너뜀: {}", report.summary());
					break;
				}
				ran++;
			} catch (RuntimeException e) {
				failed.add(noticeNo);
				log.warn("공고 재확인 실패 noticeNo={}: {}", noticeNo, e.toString());
			}
		}
		Summary summary = new Summary(targets.size(), ran, failed.size());
		log.info("공고 재확인 실행: 대상 {}, 실행 {}, 실패 {}", summary.candidates(), summary.ran(), summary.failed());
		return summary;
	}

	public record Summary(int candidates, int ran, int failed) {
	}

	/** 주기 실행. {@code sai42.notice.recheck.enabled=true}일 때만 빈이 만들어진다(기본 false). */
	@Component
	@ConditionalOnProperty(prefix = "sai42.notice.recheck", name = "enabled", havingValue = "true")
	@EnableConfigurationProperties(Scheduler.Properties.class)
	public static class Scheduler {

		private final NoticeRecheckService service;
		private final Properties properties;

		public Scheduler(NoticeRecheckService service, Properties properties) {
			this.service = service;
			this.properties = properties;
		}

		@Scheduled(fixedDelayString = "${sai42.notice.recheck.interval:6h}",
			initialDelayString = "${sai42.notice.recheck.initial-delay:10m}")
		public void run() {
			service.runOnce(properties.minAge(), properties.batchSize());
		}

		@ConfigurationProperties(prefix = "sai42.notice.recheck")
		public record Properties(boolean enabled, Duration interval, Duration minAge, int batchSize) {

			public Properties {
				interval = interval == null ? Duration.ofHours(6) : interval;
				minAge = minAge == null ? Duration.ofHours(12) : minAge;
				batchSize = batchSize <= 0 ? 50 : batchSize;
			}
		}
	}
}
