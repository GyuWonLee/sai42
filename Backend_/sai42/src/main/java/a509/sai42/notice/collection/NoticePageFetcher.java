package a509.sai42.notice.collection;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import a509.sai42.integration.procurement.notice.BidNoticeApiClient;
import a509.sai42.integration.procurement.notice.BidNoticeApiException;
import a509.sai42.integration.procurement.notice.BidNoticeApiFailureType;
import a509.sai42.integration.procurement.notice.ServiceNoticeListResult;
import a509.sai42.integration.procurement.notice.dto.ServiceNoticeSearchRequest;
import a509.sai42.integration.support.ApiCallOutcome.Failure;
import a509.sai42.integration.support.ApiCallOutcome.FailureType;
import a509.sai42.integration.support.ApiCallOutcome.StoredResponse;
import a509.sai42.integration.support.ApiCallOutcome.Success;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.integration.support.ApiCallRequest;

/**
 * 선점한 공고 수집 작업의 다음 페이지 한 쪽을 나라장터에서 받아 041 {@code api_call}에 작업 ID와 함께 기록한다.
 *
 * <p>트랜잭션 없이 부른다(외부 호출 중 DB 잠금을 잡지 않는다). 호출 기록은 {@link ApiCallRecorder}가 별도 트랜잭션으로 남긴다.
 * 진행 위치 전진·수집 완료 표시·003 적재·outbox는 하지 않는다. 받은 페이지는 적재가 생긴 뒤 페이지 커밋
 * (ERD 5.2.2 {@code sp_commit_collection_page})에서 처리하며, 그 전까지 같은 페이지를 다시 받는다.</p>
 *
 * <p>041 버전 컬럼(BE2 소유 축의 현재 의미):</p>
 * <ul>
 *   <li>{@code schema_version} {@value #RESPONSE_SCHEMA_VERSION}: {@link BidNoticeApiClient}가 검증하는
 *       {@code getBidPblancListInfoServc} JSON 응답 구조(response.header·body.items·totalCount) 1판</li>
 *   <li>{@code adapter_version} {@value #ADAPTER_VERSION}: {@link BidNoticeApiClient} 호출·실패 분류 1판.
 *       작업 완료 기준의 {@code adapter_version}과 같아야 하며 다르면 호출하지 않는다(범위·어댑터를 바꾸면 새 작업)</li>
 *   <li>{@code mapping_version} {@value #MAPPING_VERSION}: 응답 항목 → {@code ServiceNoticeItem} 필드 매핑 1판.
 *       003 정규화(canonical) 매핑은 003 {@code schema_version}·{@code structure_version}이 따로 나타내므로 이 값에 포함하지
 *       않는다</li>
 *   <li>{@code policy_version}: 작업 완료 기준의 {@code policy_version}(수집 정책, 등록한 쪽이 정함)</li>
 * </ul>
 *
 * <p><b>원문 응답은 041 {@code response_text}에 보관 기한({@code retention_until})과 함께 저장한다(AVAILABLE).</b>
 * 최종화 직전 첨부 목록 대조({@code NoticeAttachmentInventory})가 이 원문의 {@code response.body.items[i]}를 다시 읽기
 * 때문이다. 저장하지 않으면 첨부 목록을 확인할 수 없어 어떤 공고도 FINALIZED가 되지 못한다. 보관 기한은
 * {@code integration.procurement.bid-notice.collection.response-retention}(기본 30일)이며 확정 정책 전 임시값이다.
 * 본문이 없는 성공 응답은 NOT_STORED로 남는다.</p>
 *
 * <p>
 * {@link BidNoticeApiFailureType#INCONSISTENT_RESPONSE}는 041 상태 사전에 대응 값이 없어, 응답을 해석할 수 없는 경우를
 * PARSING_ERROR로 남기는 기존 공통 기록 방식({@code RecordedLookup})을 따라 PARSING_ERROR로 쓰고
 * {@code error_code}에 원래 분류를 남긴다. 정상 0건으로 기록하지 않는다(ERD 2.3).</p>
 */
@Component
public class NoticePageFetcher {

	static final String RESPONSE_SCHEMA_VERSION = "v1";
	static final String ADAPTER_VERSION = "v1";
	static final String MAPPING_VERSION = "v1";

	static final Duration DEFAULT_RESPONSE_RETENTION = Duration.ofDays(30);

	private final BidNoticeApiClient client;
	private final ApiCallRecorder recorder;
	private final Clock clock;
	private final Duration responseRetention;

	/** 테스트·수동 조립용: 시스템 시계와 기본 보관 기한(30일)을 쓴다. */
	public NoticePageFetcher(BidNoticeApiClient client, ApiCallRecorder recorder) {
		this(client, recorder, Clock.systemUTC(), DEFAULT_RESPONSE_RETENTION);
	}

	@Autowired
	public NoticePageFetcher(BidNoticeApiClient client, ApiCallRecorder recorder, Clock clock,
		@Value("${integration.procurement.bid-notice.collection.response-retention:30d}") Duration responseRetention) {
		if (responseRetention == null || responseRetention.isNegative() || responseRetention.isZero()) {
			throw new IllegalArgumentException("공고 목록 응답 원문 보관 기한은 0보다 커야 합니다.");
		}
		this.client = client;
		this.recorder = recorder;
		this.clock = Objects.requireNonNull(clock, "clock");
		this.responseRetention = responseRetention;
	}

	/**
	 * @param numOfRows 페이지 크기. 같은 작업에서는 바꾸지 않아야 한다(페이지 번호 진행 위치의 전제)
	 * @throws BidNoticeApiException 호출이 실패했을 때. 실패는 이미 041에 기록되어 있다
	 */
	public PageFetch fetchNextPage(NoticeSyncJob job, int numOfRows) {
		Objects.requireNonNull(job, "job");
		NoticeCollectionCriteria criteria = job.criteria();
		requireSupported(criteria);
		ServiceNoticeSearchRequest request = new ServiceNoticeSearchRequest(job.nextPageNo(), numOfRows,
			criteria.inquiryFrom(), criteria.inquiryTo(), criteria.noticeNo());

		UUID callId = recorder.start(new ApiCallRequest(NoticeSyncJobService.SOURCE_SYSTEM,
			BidNoticeApiClient.SERVICE_NAME, BidNoticeApiClient.SERVICE_NOTICE_LIST_OPERATION,
			new ApiCallRequest.Versions(RESPONSE_SCHEMA_VERSION, ADAPTER_VERSION, MAPPING_VERSION,
				criteria.policyVersion()),
			BidNoticeApiClient.requestParams(request), requestScope(job), job.id()));
		ServiceNoticeListResult result;
		try {
			result = client.fetchServiceNotices(request);
		} catch (BidNoticeApiException e) {
			recorder.complete(callId, failure(e));
			throw e;
		} catch (RuntimeException e) {
			recorder.complete(callId, new Failure(FailureType.TRANSPORT_ERROR, null, null, null,
				e.getClass().getSimpleName(), "공고 목록 호출을 완료하지 못했습니다."));
			throw e;
		}
		recorder.complete(callId, new Success(result.httpStatus(), result.resultCode(), result.resultMessage(),
			result.totalCount(), result.returnedCount(), storedResponse(result)));
		return new PageFetch(callId, request.pageNo(), result);
	}

	private StoredResponse storedResponse(ServiceNoticeListResult result) {
		String raw = result.rawResponse();
		if (raw == null || raw.isEmpty()) {
			return null;
		}
		return new StoredResponse("json", raw, clock.instant().plus(responseRetention));
	}

	private static void requireSupported(NoticeCollectionCriteria criteria) {
		if (!NoticeSyncJobService.SOURCE_SYSTEM.equals(criteria.sourceSystem())
			|| !BidNoticeApiClient.SERVICE_NAME.equals(criteria.serviceName())
			|| !BidNoticeApiClient.SERVICE_NOTICE_LIST_OPERATION.equals(criteria.operationName())) {
			throw new IllegalStateException("이 작업의 원천 오퍼레이션은 공고 목록 조회가 아닙니다.");
		}
		if (!ADAPTER_VERSION.equals(criteria.adapterVersion())) {
			throw new IllegalStateException("작업의 어댑터 버전(" + criteria.adapterVersion() + ")이 현재 어댑터("
				+ ADAPTER_VERSION + ")와 다릅니다.");
		}
	}

	static Failure failure(BidNoticeApiException e) {
		FailureType type = switch (e.failureType()) {
			case TRANSPORT_ERROR -> FailureType.TRANSPORT_ERROR;
			case HTTP_ERROR -> FailureType.HTTP_ERROR;
			case PROVIDER_ERROR -> FailureType.PROVIDER_ERROR;
			case PARSING_ERROR, INCONSISTENT_RESPONSE -> FailureType.PARSING_ERROR;
		};
		return new Failure(type, e.httpStatus(), e.resultCode(), e.resultMessage(), e.failureType().name(),
			e.getMessage());
	}

	private static Map<String, Object> requestScope(NoticeSyncJob job) {
		Map<String, Object> scope = new LinkedHashMap<>();
		scope.put("sync_job_id", job.id().toString());
		scope.put("attempt", job.attemptCount());
		scope.put("partition", job.criteria().partition());
		scope.put("page_no", job.nextPageNo());
		return scope;
	}

	/**
	 * @param apiCallId 이 페이지 호출의 041 행. 페이지 커밋 때 checkpoint의 last_committed_api_call_id 후보다
	 */
	public record PageFetch(UUID apiCallId, int pageNo, ServiceNoticeListResult result) {
	}
}
