package a509.sai42.integration.procurement.notice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import a509.sai42.integration.procurement.notice.dto.ServiceNoticeSearchRequest;

/**
 * 실제 나라장터 API를 소량(페이지 1, 5건) 호출해 전체 응답 매핑을 확인한다.
 *
 * <p>{@code live} 태그라 {@code ./gradlew test}에서는 실행되지 않고 {@code ./gradlew liveTest}로만 실행된다.
 * 서비스키는 환경변수 {@code OPEN_DATA_PORTAL_SERVICE_KEY}에서 읽으며, 없으면 건너뛴다.
 * 키·원문 응답은 출력하지 않는다.</p>
 */
@Tag("live")
class BidNoticeApiClientLiveTest {

	private static final String BASE_URL = "https://apis.data.go.kr/1230000/ad/BidPublicInfoService";

	@Test
	void 오늘_등록된_용역_공고_5건을_조회한다() {
		String serviceKey = System.getenv("OPEN_DATA_PORTAL_SERVICE_KEY");
		assumeTrue(serviceKey != null && !serviceKey.isBlank(), "OPEN_DATA_PORTAL_SERVICE_KEY가 없어 실호출하지 않음");

		BidNoticeApiProperties properties = new BidNoticeApiProperties(
				BASE_URL, serviceKey, Duration.ofSeconds(3), Duration.ofSeconds(10));
		BidNoticeApiClient client = new BidNoticeApiClient(
				new BidNoticeApiClientConfig().bidNoticeRestClient(properties), properties);

		Instant now = Instant.now();
		Instant startOfTodayKst = now.atZone(ZoneId.of("Asia/Seoul")).truncatedTo(ChronoUnit.DAYS).toInstant();

		ServiceNoticeListResult result;
		try {
			result = client.fetchServiceNotices(new ServiceNoticeSearchRequest(1, 5, startOfTodayKst, now));
		} catch (BidNoticeApiException e) {
			throw new AssertionError("실호출 실패: failureType=%s, retryable=%s, httpStatus=%s, resultCode=%s, message=%s"
					.formatted(e.failureType(), e.retryable(), e.httpStatus(), e.resultCode(), e.getMessage()));
		}

		System.out.println("[LIVE] " + result);
		System.out.println("[LIVE] requestParams=" + result.requestParams());
		result.items().forEach(item -> System.out.printf(
				"[LIVE]   - %s | 차수=%s | %s | %s | 공고=%s | 마감=%s | 개찰=%s | 추정가격=%s | 원문URL=%s%n",
				item.bidNtceNo(), item.bidNtceOrd(), item.ntceKindNm(), item.bidNtceNm(),
				item.bidNtceDt(), item.bidClseDt(), item.opengDt(), item.presmptPrce(),
				item.bidNtceDtlUrl() == null || item.bidNtceDtlUrl().isBlank() ? "없음" : "있음"));

		assertThat(result.resultCode()).isEqualTo("00");
		assertThat(result.httpStatus()).isEqualTo(200);
		assertThat(result.rawResponse()).doesNotContain(serviceKey);
		assertThat(result.rawResponseHash()).hasSize(64);
		if (result.outcome() == ServiceNoticeListOutcome.WITH_DATA) {
			assertThat(result.returnedCount()).isEqualTo((int) Math.min(result.totalCount(), 5));
			assertThat(result.items()).allSatisfy(item -> {
				assertThat(item.bidNtceNo()).isNotBlank();
				assertThat(item.bidNtceOrd()).isNotBlank();
				assertThat(item.bidNtceNm()).isNotBlank();
				assertThat(item.bidNtceDt()).isNotBlank();
			});
		}
	}
}
