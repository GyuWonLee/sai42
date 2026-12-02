package a509.sai42.notice.version;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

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

import a509.sai42.notice.query.NoticeBidInfoReader;

/**
 * 게시일 고정(2026-11-11, BE3 리뷰) 전에 만든 공고 버전의 003 {@code notice_published_at}을 한 번 채운다.
 *
 * <ul>
 *   <li><b>대상</b>: {@code notice_published_at}이 비어 있는 버전(상태 무관). 신청 단위 버전은 부모 공고 버전의 원문을 쓴다.</li>
 *   <li><b>값</b>: 그 버전이 봉인한 목록 원문(041, 해시 대조 통과)의 {@code bidNtceDt} — 새 버전이 수집 때 넣는 값과 같은 규칙
 *       ({@link NoticeBidInfoReader}). 원문 보관 기한(기본 30일)이 지났거나 형식이 다르면 채우지 않고 건너뛴다(추측하지 않음).</li>
 *   <li><b>확정 버전 불변과의 관계</b>: 확정 뒤 변경 금지 칸(canonical·input 해시·원천 위치·구성 요소·부모, 서비스 규칙 BE2 9절)을
 *       건드리지 않는다. 게시일은 버전 식별·해시에 들어가지 않고, 같은 버전 원문에서 정해지는 값이다. 비어 있을 때만 쓴다
 *       ({@code WHERE notice_published_at IS NULL}) — 이미 있는 값은 바꾸지 않고, 동시 실행해도 결과가 같다.</li>
 *   <li>139를 내지 않는다. {@code updated_at}은 트리거로 갱신된다.</li>
 * <li><b>실행 간 커서</b>(BE3 재리뷰 P2): 한 번에 볼 수({@code maxRows})를 넘으면 다음 실행이 이어서 본다. 끝까지 보면 다음
 *       실행은 처음부터 다시 본다(한 바퀴). 그래서 채울 수 없는 행(원문 만료 등)이 앞쪽에 한도만큼 쌓여도 뒤쪽 행에 도달하고, 채울 수
 *       없는 행은 한 바퀴에 한 번만 다시 본다. 커서는 메모리에만 두며 재시작하면 처음부터 본다(결과는 같고 다시 볼 뿐).</li>
 * </ul>
 * 원문이 만료되기 전에 켜야 의미가 있다. 대상이 남지 않으면(또는 남은 것이 모두 원문 만료) 끈다.
 */
@Service
public class NoticePublishedAtBackfillRunner {

	private static final Logger log = LoggerFactory.getLogger(NoticePublishedAtBackfillRunner.class);

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeBidInfoReader bidInfo;
	/** 다음 실행이 이어서 볼 위치(이 id 다음부터). null이면 처음부터. */
	private UUID cursor;

	public NoticePublishedAtBackfillRunner(NamedParameterJdbcTemplate jdbc, NoticeBidInfoReader bidInfo) {
		this.jdbc = jdbc;
		this.bidInfo = bidInfo;
	}

	/**
	 * 비어 있는 버전을 id 순으로 지난 실행이 멈춘 곳부터 훑는다(채우지 못한 건이 다음 페이지·다음 실행을 막지 않게 커서로 넘김).
	 *
	 * @param pageSize 한 번에 읽을 버전 수
	 * @param maxRows  이번 실행에서 볼 최대 버전 수
	 */
	public synchronized Summary runOnce(int pageSize, int maxRows) {
		UUID after = cursor;
		int seen = 0;
		int filled = 0;
		int unavailable = 0;
		boolean reachedEnd = false;
		while (seen < maxRows) {
			List<Map<String, Object>> page = jdbc.queryForList("""
				SELECT r.id, coalesce(r.parent_opportunity_revision_id, r.id) AS basis
				FROM opportunity_revision r
				WHERE r.notice_published_at IS NULL AND (CAST(:after AS uuid) IS NULL OR r.id > CAST(:after AS uuid))
				ORDER BY r.id
				LIMIT :limit
				""", new MapSqlParameterSource("after", after).addValue("limit", Math.min(pageSize, maxRows - seen)));
			if (page.isEmpty()) {
				reachedEnd = true;
				break;
			}
			for (Map<String, Object> row : page) {
				UUID id = (UUID) row.get("id");
				after = id;
				seen++;
				Instant published = bidInfo.read((UUID) row.get("basis")).get("publishedAt") instanceof Instant at ? at : null;
				if (published == null) {
					unavailable++;
					continue;
				}
				filled += jdbc.update("""
					UPDATE opportunity_revision SET notice_published_at = :at
					WHERE id = :id AND notice_published_at IS NULL
					""", new MapSqlParameterSource("id", id).addValue("at", java.sql.Timestamp.from(published)));
			}
		}
		// 끝까지 봤으면 다음 실행은 처음부터(한 바퀴), 한도에서 멈췄으면 여기서 이어서
		cursor = reachedEnd ? null : after;
		Summary summary = new Summary(seen, filled, unavailable, reachedEnd);
		log.info("공고 게시일 채우기: 본 버전 {}, 채움 {}, 원문 없음·형식 다름 {}, 한 바퀴 끝 {}", summary.seen(), summary.filled(),
			summary.unavailable(), summary.passCompleted());
		return summary;
	}

	/**
	 * @param seen        이번에 본 버전 수
	 * @param filled      채운 버전 수
	 * @param unavailable 원문 만료·없음·게시일 형식이 달라 채우지 못한 수
	 * @param passCompleted 이번 실행에서 끝까지 봤는지(그러면 다음 실행은 처음부터)
	 */
	public record Summary(int seen, int filled, int unavailable, boolean passCompleted) {
	}

	/** 주기 실행. {@code sai42.notice.published-at-backfill.enabled=true}일 때만 빈이 만들어진다(기본 false). */
	@Component
	@ConditionalOnProperty(prefix = "sai42.notice.published-at-backfill", name = "enabled", havingValue = "true")
	@EnableConfigurationProperties(Scheduler.Properties.class)
	public static class Scheduler {

		private final NoticePublishedAtBackfillRunner runner;
		private final Properties properties;

		public Scheduler(NoticePublishedAtBackfillRunner runner, Properties properties) {
			this.runner = runner;
			this.properties = properties;
		}

		@Scheduled(fixedDelayString = "${sai42.notice.published-at-backfill.interval:30m}",
			initialDelayString = "${sai42.notice.published-at-backfill.initial-delay:2m}")
		public void run() {
			try {
				runner.runOnce(properties.pageSize(), properties.maxRows());
			} catch (RuntimeException e) {
				log.warn("공고 게시일 채우기 실패: {}", e.toString());
			}
		}

		@ConfigurationProperties(prefix = "sai42.notice.published-at-backfill")
		public record Properties(boolean enabled, Duration interval, Integer pageSize, Integer maxRows) {

			public Properties {
				pageSize = pageSize == null ? 200 : pageSize;
				maxRows = maxRows == null ? 20_000 : maxRows;
			}
		}
	}
}
