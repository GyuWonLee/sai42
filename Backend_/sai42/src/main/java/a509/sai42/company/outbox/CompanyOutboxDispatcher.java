package a509.sai42.company.outbox;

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
 * `company` outbox(ERD 138) 발송기. 저장한 요청 본문(10.1)을 재분석 접수 연결부로 넘긴다.
 * 재분석 접수 구현 빈이 없으면 행을 선점하지 않는다(QUEUED·시도 0 유지, 접수 기능이 생기면 쌓인 요청부터 보낸다).
 */
@Component
class CompanyOutboxDispatcher extends OutboxDispatcher {

	static final String TABLE = "company_outbox_events";

	private final ObjectProvider<ReanalysisRequestGateway> gateways;
	private final JsonMapper jsonMapper;

	CompanyOutboxDispatcher(OutboxSupport support, ObjectProvider<ReanalysisRequestGateway> gateways,
		JsonMapper jsonMapper) {
		super(support, TABLE);
		this.gateways = gateways;
		this.jsonMapper = jsonMapper;
	}

	@Scheduled(fixedDelayString = "${sai42.outbox.dispatch-interval:5s}")
	void dispatch() {
		dispatchBatch();
	}

	@Scheduled(fixedDelayString = "${sai42.outbox.recover-interval:60s}")
	void recover() {
		recoverExpiredLeases();
	}

	@Override
	protected boolean isReady() {
		return gateways.getIfAvailable() != null;
	}

	// 원문(payload_json)을 그대로 함께 넘긴다. `reanalysis` 모듈의 멱등 비교가 기본값 적용 전 본문을 쓰게 한다
	@Override
	protected OutboxDelivery deliver(OutboxMessage message) {
		return gateways.getObject().submit(jsonMapper.readValue(message.payloadJson(), ReanalysisRequest.class),
			message.payloadJson());
	}
}
