package a509.sai42.common.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * 발송기가 선점한 outbox 행(ERD 138·139 공통 컬럼). id = dispatchRequestId = eventId(API 명세 10.3·10.4).
 *
 * @param payloadJson 10.1 요청 본문(JSON 문자열). 생성 후 바뀌지 않는다
 * @param attemptCount 이번 시도 전까지 실패한 횟수
 */
public record OutboxMessage(
	UUID id,
	String producer,
	String eventType,
	String aggregateType,
	UUID aggregateId,
	UUID companyId,
	UUID opportunityId,
	String dataBasis,
	UUID requestedByUserId,
	String triggerType,
	String changeType,
	Long sourceProfileVersion,
	Long sourceNoticeVersionNo,
	String payloadJson,
	Instant occurredAt,
	int attemptCount,
	int maxAttempts,
	UUID leaseToken
) {
}
