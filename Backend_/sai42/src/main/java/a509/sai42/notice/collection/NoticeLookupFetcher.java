package a509.sai42.notice.collection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Component;

import a509.sai42.integration.procurement.notice.BidNoticeApiClient;
import a509.sai42.integration.procurement.notice.BidNoticeApiException;
import a509.sai42.integration.procurement.notice.NoticeConditionApiClient;
import a509.sai42.integration.procurement.notice.NoticeConditionListResult;
import a509.sai42.integration.procurement.notice.dto.NoticeConditionSearchRequest;
import a509.sai42.integration.procurement.notice.dto.NoticeConditionSearchRequest.ByNotice;
import a509.sai42.integration.support.ApiCallOutcome.Failure;
import a509.sai42.integration.support.ApiCallOutcome.FailureType;
import a509.sai42.integration.support.ApiCallOutcome.Success;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.integration.support.ApiCallRequest;
import a509.sai42.notice.collection.input.LookupApplicability;
import a509.sai42.notice.collection.input.LookupCallRecord;
import a509.sai42.notice.collection.input.LookupInputJudgment;
import a509.sai42.notice.collection.input.NoticeLookupInput;
import a509.sai42.notice.collection.input.NoticeLookupInputJudge;
import a509.sai42.notice.version.NoticeDraftInputs.Lookup;
import a509.sai42.notice.version.NoticeDraftInputs.LookupPage;
import a509.sai42.notice.version.NoticeDraftInputs.Lookups;
import a509.sai42.notice.version.NoticeInputComponents;

/**
 * 공고 1건의 조건 조회 3종(기초금액·면허제한·참가가능지역)을 75 클라이언트로 받아 041에 페이지마다 기록하고, 입력 상태 판정 함수로
 * 전체 응답 확보를 확인한 뒤 003 구성 요소 값으로 바꾼다.
 *
 * <ul>
 *   <li><b>트랜잭션 없이</b> 부른다(외부 호출 중 DB 잠금 없음). 041은 {@link ApiCallRecorder}가 별도 트랜잭션으로 남긴다.</li>
 *   <li>v1은 세 조회 모두 필요하다({@link LookupApplicability#v1}). 목록 필드로 비적용을 추정하지 않는다.</li>
 *   <li>공고번호 조회. 1페이지부터 {@code numOfRows}씩 받고, 받은 건수 합이 total_count에 이르거나 빈 페이지가 오면 멈춘다.
 *       {@code maxPages}를 넘으면 더 받지 않고 판정에 맡긴다(나머지 페이지 미확인 → 판정 불가).</li>
 *   <li>호출 실패는 {@link BidNoticeApiException}(실패 041 기록 후)으로 그대로 던진다. 재시도 여부는 클라이언트의 기존 분류를 따른다.
 *       전체 응답을 확보했다고 판정할 수 없으면 {@link LookupIncompleteException}. 어느 경우든 정상 0건·미수집으로 바꾸지 않는다.</li>
 *   <li>정상: total_count = 반환 합 &gt; 0이면 COLLECTED({@link NoticeInputComponents#lookupSha256}), 두 건수가 모두 0이면 EMPTY.</li>
 * </ul>
 */
@Component
public class NoticeLookupFetcher {

	static final String RESPONSE_SCHEMA_VERSION = "v1";
	static final String ADAPTER_VERSION = "v1";
	static final String MAPPING_VERSION = "v1";

	private final NoticeConditionApiClient client;
	private final ApiCallRecorder recorder;

	public NoticeLookupFetcher(NoticeConditionApiClient client, ApiCallRecorder recorder) {
		this.client = client;
		this.recorder = recorder;
	}

	/**
	 * @throws BidNoticeApiException     조회 호출 실패(041 기록됨)
	 * @throws LookupIncompleteException 전체 응답 확보를 판정할 수 없음(041 기록됨)
	 */
	public Lookups fetch(NoticeSyncJob job, String noticeNo, String noticeOrder, int numOfRows, int maxPages) {
		Objects.requireNonNull(job, "job");
		CallContext context = new CallContext(job.criteria().policyVersion(), job.id(), base -> {
			base.put("sync_job_id", job.id().toString());
			base.put("attempt", job.attemptCount());
		});
		return new Lookups(fetchOne(context, NoticeLookupInput.BASIS_AMOUNT, noticeNo, noticeOrder, numOfRows, maxPages),
			fetchOne(context, NoticeLookupInput.LICENSE_LIMIT, noticeNo, noticeOrder, numOfRows, maxPages),
			fetchOne(context, NoticeLookupInput.PARTICIPATION_REGION, noticeNo, noticeOrder, numOfRows, maxPages));
	}

	/**
	 * 수집 작업 없이 조건 조회 1종을 받는다(확정 버전 제한 조건 채우기용, 2026-11-05). 041에는 작업 ID 없이
	 * {@code purpose}·대상 버전을 범위로 남긴다. 판정·예외는 {@link #fetch}와 같다.
	 *
	 * @param input      {@link NoticeLookupInput#LICENSE_LIMIT}·{@link NoticeLookupInput#PARTICIPATION_REGION} 등
	 * @param purpose    041 범위에 남길 호출 목적
	 * @param revisionId 이 조회로 채울 공고 버전(041 범위 기록용)
	 */
	public Lookup fetchWithoutJob(NoticeLookupInput input, String noticeNo, String noticeOrder, String policyVersion,
		String purpose, UUID revisionId, int numOfRows, int maxPages) {
		Objects.requireNonNull(input, "input");
		Objects.requireNonNull(revisionId, "revisionId");
		CallContext context = new CallContext(policyVersion, null, base -> {
			base.put("purpose", purpose);
			base.put("opportunity_revision_id", revisionId.toString());
		});
		return fetchOne(context, input, noticeNo, noticeOrder, numOfRows, maxPages);
	}

	/** 041 기록 문맥: 정책 버전, 작업 ID(없으면 null), 범위 앞부분. */
	private record CallContext(String policyVersion, UUID jobId,
							   java.util.function.Consumer<Map<String, Object>> scopeBase) {
	}

	private Lookup fetchOne(CallContext context, NoticeLookupInput input, String noticeNo, String noticeOrder,
		int numOfRows, int maxPages) {
		// 기초금액 공고번호 조회에는 차수 파라미터가 없다(75 클라이언트 규칙)
		String order = input == NoticeLookupInput.BASIS_AMOUNT ? null : noticeOrder;
		List<LookupCallRecord> records = new ArrayList<>();
		List<LookupPage> pages = new ArrayList<>();
		List<Map<String, String>> items = new ArrayList<>();
		long received = 0;
		boolean pageLimitReached = false;
		for (int pageNo = 1; pageNo <= maxPages; pageNo++) {
			NoticeConditionSearchRequest request = new NoticeConditionSearchRequest(pageNo, numOfRows,
				new ByNotice(noticeNo, order));
			UUID callId = recorder.start(new ApiCallRequest(NoticeSyncJobService.SOURCE_SYSTEM,
				BidNoticeApiClient.SERVICE_NAME, input.operationName(),
				new ApiCallRequest.Versions(RESPONSE_SCHEMA_VERSION, ADAPTER_VERSION, MAPPING_VERSION,
					context.policyVersion()),
				requestParams(noticeNo, order, pageNo, numOfRows), scope(context, noticeNo, noticeOrder, pageNo),
				context.jobId()));
			NoticeConditionListResult<?> result = call(input, request, callId);
			recorder.complete(callId, new Success(result.httpStatus(), result.resultCode(), result.resultMessage(),
				result.totalCount(), result.returnedCount(), null));
			records.add(new LookupCallRecord(callId, input.operationName(),
				result.returnedCount() == 0 ? "SUCCESS_EMPTY" : "SUCCESS_WITH_DATA", result.totalCount(),
				(long) result.returnedCount(), result.requestedAt()));
			pages.add(new LookupPage(callId, pageNo));
			items.addAll(result.rawItems());
			received += result.returnedCount();
			if (result.returnedCount() == 0 || received >= result.totalCount()) {
				break;
			}
			pageLimitReached = pageNo == maxPages;
		}
		LookupInputJudgment judgment = NoticeLookupInputJudge.judgeFetch(input, LookupApplicability.v1(input), records);
		NoticeInputComponents.Component component = switch (judgment.state()) {
			case COLLECTED -> NoticeInputComponents.Component.collected(NoticeInputComponents.lookupSha256(items));
			case EMPTY -> NoticeInputComponents.Component.of(NoticeInputComponents.Status.EMPTY);
			default -> throw LookupIncompleteException.of(input, judgment, pageLimitReached);
		};
		return new Lookup(component, input.operationName(), pages, items);
	}

	private NoticeConditionListResult<?> call(NoticeLookupInput input, NoticeConditionSearchRequest request,
		UUID callId) {
		try {
			return switch (input) {
				case BASIS_AMOUNT -> client.fetchServiceBaseAmounts(request);
				case LICENSE_LIMIT -> client.fetchLicenseLimits(request);
				case PARTICIPATION_REGION -> client.fetchParticipableRegions(request);
			};
		} catch (BidNoticeApiException e) {
			recorder.complete(callId, NoticePageFetcher.failure(e));
			throw e;
		} catch (RuntimeException e) {
			recorder.complete(callId, new Failure(FailureType.TRANSPORT_ERROR, null, null, null,
				e.getClass().getSimpleName(), "공고 조건 조회 호출을 완료하지 못했습니다."));
			throw e;
		}
	}

	private static Map<String, Object> requestParams(String noticeNo, String order, int pageNo, int numOfRows) {
		Map<String, Object> params = new LinkedHashMap<>();
		params.put("pageNo", String.valueOf(pageNo));
		params.put("numOfRows", String.valueOf(numOfRows));
		params.put("inqryDiv", "2");
		params.put("bidNtceNo", noticeNo);
		if (order != null) {
			params.put("bidNtceOrd", order);
		}
		return params;
	}

	private static Map<String, Object> scope(CallContext context, String noticeNo, String noticeOrder, int pageNo) {
		Map<String, Object> scope = new LinkedHashMap<>();
		context.scopeBase().accept(scope);
		scope.put("notice_no", noticeNo);
		scope.put("notice_order", noticeOrder);
		scope.put("page_no", pageNo);
		return scope;
	}

	/**
	 * 조건 조회 응답이 끝까지 확보됐는지 판정할 수 없다. 페이지 저장을 하지 않는다(checkpoint 유지, 041 보존).
	 * 사유별 오류 코드·재시도 여부는 목록 수집의 기존 분류와 맞춘다.
	 * <ul>
	 *   <li>{@value #PAGE_LIMIT_EXCEEDED}: 최대 페이지까지 받아도 전체 건수에 못 미침. 설정 한도라 다시 받아도 같으므로 목록의
	 *       {@code PAGE_LIMIT_EXCEEDED}처럼 재시도 불가.</li>
	 *   <li>{@value #COUNT_CHANGED}: 페이지마다 total_count가 다르거나, 받은 합이 넘치거나, 전체 건수 전에 빈 페이지가 옴.
	 *       각 페이지 응답은 정상이고 페이지를 받는 사이 원천 건수가 바뀐 일시적 상황이라 재시도 가능(047 시도 한도·대기는 기존 정책).
	 *       한 응답 안의 불일치(클라이언트 INCONSISTENT_RESPONSE, 재시도 불가)와 다르다.</li>
	 *   <li>{@value #COUNT_MISSING}: 건수가 없음. 응답 구조 문제라 파싱 오류처럼 재시도 불가.</li>
	 * </ul>
	 */
	public static class LookupIncompleteException extends RuntimeException {

		public static final String PAGE_LIMIT_EXCEEDED = "LOOKUP_PAGE_LIMIT_EXCEEDED";
		public static final String COUNT_CHANGED = "LOOKUP_COUNT_CHANGED";
		public static final String COUNT_MISSING = "LOOKUP_COUNT_MISSING";

		private final String errorCode;
		private final boolean retryable;

		LookupIncompleteException(String errorCode, boolean retryable, String message) {
			super(message);
			this.errorCode = errorCode;
			this.retryable = retryable;
		}

		static LookupIncompleteException of(NoticeLookupInput input, LookupInputJudgment judgment,
			boolean pageLimitReached) {
			String message = input.operationName() + " 전체 응답 확보를 판정할 수 없습니다: " + judgment.state() + "/"
				+ judgment.reason() + (judgment.detail() == null ? "" : " " + judgment.detail());
			return switch (judgment.reason()) {
				case INCOMPLETE_PAGES -> pageLimitReached
					? new LookupIncompleteException(PAGE_LIMIT_EXCEEDED, false, message)
					: new LookupIncompleteException(COUNT_CHANGED, true, message);
				case COUNT_MISMATCH -> new LookupIncompleteException(COUNT_CHANGED, true, message);
				default -> new LookupIncompleteException(COUNT_MISSING, false, message);
			};
		}

		public String errorCode() {
			return errorCode;
		}

		public boolean retryable() {
			return retryable;
		}
	}
}
