package a509.sai42.notice.preorder;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 사전규격·발주계획 정기 수집(NTC-009). {@code sai42.notice.pre-order.collection.enabled=true}일 때만 빈이 생긴다(기본 꺼짐).
 * 기본 매일 04:00(한국): 공고 수집 03:00·BE1 기업 프로필 갱신 03:30과 외부 호출이 몰리지 않게 띄운다(2026-11-06).
 *
 * <ul>
 *   <li>사전규격: 실행 시각 직전 {@code pre-spec-window}(기본 30일. 본공고가 나중에 나와 공고번호 목록이 채워져도 원천 변경일시가 바뀌지 않아 — 11-06 실호출 확인 — 등록 뒤 한 달은 다시 받는다. 내용이 같으면 쓰지 않는다)</li>
 *   <li>발주계획: 지난달부터 {@code order-plan-months-ahead}(기본 3)개월 뒤까지 발주년월. 같은 계획을 다시 받아도 내용이 같으면
 *       쓰지 않는다</li>
 *   <li>공고 수집과 달리 047 작업을 만들지 않는다(원천이 기간 단위 재조회로 충분하고 진행 위치가 없다). 서버 여러 대에서 같은
 *       시각에 돌면 호출이 겹칠 수 있으나 저장은 원천 키 UNIQUE·행 잠금으로 한 번만 반영된다</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(prefix = "sai42.notice.pre-order.collection", name = "enabled", havingValue = "true")
public class PreOrderCollectionScheduler {

	private static final Logger log = LoggerFactory.getLogger(PreOrderCollectionScheduler.class);
	private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

	private final PreOrderCollectionService service;
	private final Clock clock;
	private final int preSpecWindowDays;
	private final int monthsAhead;

	public PreOrderCollectionScheduler(PreOrderCollectionService service, Clock clock,
		@Value("${sai42.notice.pre-order.collection.pre-spec-window-days:30}") int preSpecWindowDays,
		@Value("${sai42.notice.pre-order.collection.order-plan-months-ahead:3}") int monthsAhead) {
		this.service = service;
		this.clock = clock;
		this.preSpecWindowDays = Math.max(1, preSpecWindowDays);
		this.monthsAhead = Math.max(0, monthsAhead);
	}

	@Scheduled(cron = "${sai42.notice.pre-order.collection.cron:0 0 4 * * *}", zone = "Asia/Seoul")
	public void collectDaily() {
		LocalDateTime now = LocalDateTime.now(clock.withZone(ZONE));
		try {
			service.collectPreSpecs(now.minusDays(preSpecWindowDays), now);
		} catch (RuntimeException e) {
			log.warn("사전규격 정기 수집 실패: {}", e.getMessage());
		}
		YearMonth thisMonth = YearMonth.from(now);
		try {
			// 지난달부터: 발주 월이 지난 계획도 본공고가 나면 공고번호 목록이 채워진다
			service.collectOrderPlans(thisMonth.minusMonths(1), thisMonth.plusMonths(monthsAhead));
		} catch (RuntimeException e) {
			log.warn("발주계획 정기 수집 실패: {}", e.getMessage());
		}
	}
}
