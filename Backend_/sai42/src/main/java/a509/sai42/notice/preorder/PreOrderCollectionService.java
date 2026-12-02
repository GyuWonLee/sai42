package a509.sai42.notice.preorder;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import a509.sai42.integration.procurement.preorder.PreOrderApiClient;
import a509.sai42.integration.procurement.preorder.PreOrderApiClient.Page;
import a509.sai42.integration.support.RecordedLookup.Recorded;
import a509.sai42.notice.preorder.PreOrderWriter.Outcome;
import a509.sai42.notice.preorder.PreOrderWriter.Source;
import tools.jackson.databind.JsonNode;

/**
 * 사전규격·발주계획 기간 수집(NTC-009). 쪽마다 041에 남기고 항목마다 {@link PreOrderWriter}로 저장한다.
 *
 * <p>호출은 트랜잭션 밖에서 한다. 한 항목 저장이 실패해도 그 항목만 FAILED로 세고 다음 항목을 저장한다(다음 수집에서 같은
 * 항목을 다시 받으면 해시가 달라 다시 저장한다). 호출 자체가 실패하면 그 수집을 멈추고 예외를 올린다(이미 041에 기록됨).
 * 끝에 늦게 수집된 공고와의 자동 연결을 다시 시도한다.</p>
 */
@Service
public class PreOrderCollectionService {

	private static final Logger log = LoggerFactory.getLogger(PreOrderCollectionService.class);

	private final PreOrderApiClient client;
	private final PreOrderWriter writer;
	private final Clock clock;
	private final int pageSize;
	private final int maxPages;

	public PreOrderCollectionService(PreOrderApiClient client, PreOrderWriter writer, Clock clock,
		@Value("${sai42.notice.pre-order.collection.page-size:999}") int pageSize,
		@Value("${sai42.notice.pre-order.collection.max-pages:100}") int maxPages) {
		if (pageSize <= 0 || maxPages <= 0) {
			throw new IllegalArgumentException("사전규격·발주계획 수집 page-size·max-pages는 0보다 커야 합니다.");
		}
		this.client = client;
		this.writer = writer;
		this.clock = clock;
		this.pageSize = pageSize;
		this.maxPages = maxPages;
	}

	// 나라장터 조회 기간 한도(2026-11-10 개정: 전체 오퍼레이션 1개월 → 7일). 경계 계산 차이를 피하려고 한도보다 짧게 나눈다.
	private int preSpecChunkDays = 6;

	@org.springframework.beans.factory.annotation.Autowired
	void preSpecChunkDays(@Value("${sai42.notice.pre-order.collection.pre-spec-chunk-days:6}") int days) {
		if (days < 1) {
			throw new IllegalArgumentException("sai42.notice.pre-order.collection.pre-spec-chunk-days는 1 이상이어야 합니다.");
		}
		this.preSpecChunkDays = days;
	}

	/**
	 * 등록일시 기간(양 끝 포함)의 사전규격. 기간이 조회 한도보다 길면 {@code pre-spec-chunk-days}(기본 6일) 단위로 나눠 오래된 구간부터
	 * 받는다(한 번에 조회하면 07 입력범위값 초과 에러). 구간 경계가 겹쳐도 같은 사전규격은 한 행이다.
	 */
	public Summary collectPreSpecs(LocalDateTime from, LocalDateTime to) {
		if (to.isBefore(from)) {
			throw new IllegalArgumentException("조회 끝이 시작보다 앞입니다.");
		}
		Summary total = null;
		LocalDateTime chunkFrom = from;
		while (true) {
			LocalDateTime limit = chunkFrom.plusDays(preSpecChunkDays);
			LocalDateTime chunkTo = limit.isBefore(to) ? limit : to;
			LocalDateTime f = chunkFrom;
			Summary part = collect("pre-spec", page -> client.preSpecs(f, chunkTo, page, pageSize), writer::storePreSpec);
			total = total == null ? part : new Summary(part.kind(), total.totalCount() + part.totalCount(),
				total.pages() + part.pages(), total.created() + part.created(), total.updated() + part.updated(),
				total.unchanged() + part.unchanged(), total.skipped() + part.skipped(), total.failed() + part.failed(),
				total.linked() + part.linked());
			if (!chunkTo.isBefore(to)) {
				return total;
			}
			chunkFrom = chunkTo;
		}
	}

	/** 발주년월 기간(양 끝 포함)의 발주계획. */
	public Summary collectOrderPlans(YearMonth from, YearMonth to) {
		if (to.isBefore(from)) {
			throw new IllegalArgumentException("조회 끝이 시작보다 앞입니다.");
		}
		return collect("order-plan", page -> client.orderPlans(from, to, page, pageSize), writer::storeOrderPlan);
	}

	private Summary collect(String kind, java.util.function.IntFunction<Recorded<Page>> fetch,
		BiFunction<Source, JsonNode, Outcome> store) {
		Map<Outcome, Integer> counts = new EnumMap<>(Outcome.class);
		int failed = 0;
		int pages = 0;
		long total = 0;
		for (int pageNo = 1; pageNo <= maxPages; pageNo++) {
			Recorded<Page> recorded = fetch.apply(pageNo);
			Page page = recorded.value();
			pages++;
			total = page.totalCount();
			Instant observedAt = clock.instant();
			List<JsonNode> items = page.items();
			for (int i = 0; i < items.size(); i++) {
				try {
					Outcome outcome = store.apply(new Source(recorded.callId(), pageNo, i, observedAt), items.get(i));
					counts.merge(outcome, 1, Integer::sum);
				} catch (RuntimeException e) {
					failed++;
					log.warn("{} 항목 저장 실패 call={} page={} index={}: {} {}", kind, recorded.callId(), pageNo, i,
						e.getClass().getSimpleName(), reason(e));
				}
			}
			if (!page.hasNext()) {
				break;
			}
		}
		int linked = writer.linkPending();
		Summary summary = new Summary(kind, total, pages, counts.getOrDefault(Outcome.CREATED, 0),
			counts.getOrDefault(Outcome.UPDATED, 0), counts.getOrDefault(Outcome.UNCHANGED, 0),
			counts.getOrDefault(Outcome.SKIPPED, 0), failed, linked);
		log.info("NTC-009 수집 {}", summary);
		return summary;
	}

	/** DB 제약 이름 등 원인 요약(원천 값 노출을 줄이려 200자로 자른다). */
	private static String reason(RuntimeException e) {
		Throwable root = e;
		while (root.getCause() != null) {
			root = root.getCause();
		}
		String message = String.valueOf(root.getMessage());
		return message.length() > 200 ? message.substring(0, 200) : message;
	}

	/**
	 * @param linked 이번에 새로 이은 본공고 자동 연결 수(늦게 수집된 공고 포함)
	 */
	public record Summary(String kind, long totalCount, int pages, int created, int updated, int unchanged,
						  int skipped, int failed, int linked) {
	}
}
