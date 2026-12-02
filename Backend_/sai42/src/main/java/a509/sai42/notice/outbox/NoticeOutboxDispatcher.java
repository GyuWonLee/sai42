package a509.sai42.notice.outbox;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import a509.sai42.common.outbox.OutboxDelivery;
import a509.sai42.common.outbox.OutboxDispatcher;
import a509.sai42.common.outbox.OutboxMessage;
import a509.sai42.common.outbox.OutboxSupport;
import a509.sai42.common.outbox.ReanalysisRequest;
import a509.sai42.common.outbox.ReanalysisRequestGateway;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE2 공고 outbox(ERD 139) 발송기(API 10.3, service-rules BE2 9절). 공통 {@link OutboxDispatcher}를 상속해
 * 저장한 10.1 요청 본문을 BE3 접수 연결부에 넘긴다. 신규·정정 공고의 두 basis 행은 각각 독립적으로 전달 결과를 기록한다.
 * BE3 접수 구현 빈이 없으면 행을 선점하지 않는다(QUEUED·시도 0 유지).
 * 스케줄은 {@code sai42.scheduling.enabled=false}(테스트)면 꺼지며, 테스트는 {@link #dispatch()}를 직접 부른다.
 */
@Component
public class NoticeOutboxDispatcher extends OutboxDispatcher {

	static final String TABLE = "notice_outbox_events";

	private final ObjectProvider<ReanalysisRequestGateway> gateways;
	private final JsonMapper jsonMapper;

	private final boolean readyDispatchEnabled;

	public NoticeOutboxDispatcher(OutboxSupport support, ObjectProvider<ReanalysisRequestGateway> gateways,
		JsonMapper jsonMapper,
		@org.springframework.beans.factory.annotation.Value("${sai42.notice.outbox.ready-dispatch-enabled:false}")
		boolean readyDispatchEnabled) {
		super(support, TABLE);
		this.gateways = gateways;
		this.jsonMapper = jsonMapper;
		this.readyDispatchEnabled = readyDispatchEnabled;
	}

	@Scheduled(fixedDelayString = "${sai42.outbox.dispatch-interval:5s}")
	public void dispatch() {
		dispatchBatch();
	}

	@Scheduled(fixedDelayString = "${sai42.outbox.recover-interval:60s}")
	public void recover() {
		recoverExpiredLeases();
	}

	@Override
	protected boolean isReady() {
		return gateways.getIfAvailable() != null;
	}

	/**
	 * BE3가 READY·채택 변경 접수를 열기 전에는 그 행을 선점하지 않는다(QUEUED·시도 0 유지, 재시도 소진 FAILED 방지).
	 * {@code sai42.notice.outbox.ready-dispatch-enabled=true}(BE3가 접수를 연 뒤 켠다)면 함께 보낸다.
	 */
	@Override
	protected String claimCondition() {
		return readyDispatchEnabled ? "TRUE"
			: "trigger_type NOT IN ('NOTICE_VERSION_READY', 'NOTICE_ANALYSIS_INPUT_CHANGED')";
	}

	// 원문(payload_json)을 그대로 함께 넘긴다. BE3 멱등 비교(136)가 기본값 적용 전 본문을 쓰게 한다.
	// 본문을 읽지 못하면 접수 실패와 구분되는 코드(PAYLOAD_DESERIALIZATION_FAILED)로 기록된다(공통 발송기가 last_error에 남김).
	@Override
	protected OutboxDelivery deliver(OutboxMessage message) {
		ReanalysisRequest request;
		try {
			request = jsonMapper.readValue(message.payloadJson(), ReanalysisRequest.class);
		} catch (RuntimeException e) {
			throw new NoticeOutboxPayloadException(message.id(), e);
		}
		return gateways.getObject().submit(request, message.payloadJson());
	}
}
