package a509.sai42.notice.version;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 공고 취소 시 BE3 분석 무효화 호출 지점. 구현은 BE3 {@code sp_invalidate_analyses}를 같은 트랜잭션에서 부른다
 * ({@link JdbcNoticeInvalidationGateway}). 실패하면 예외를 던져 취소 전환 전체를 롤백시킨다 — 무효화 없이 취소만 커밋하는 경로는 없다.
 */
public interface NoticeInvalidationGateway {

	/** @return 무효화된 분석 수(BE3 함수 반환값) */
	int invalidate(Invalidation request);

	/**
	 * 신청 단위에 아직 무효화할 게시 결과가 남아 있는지(BE3 {@code fn_be3_invalidation_targets('NOTICE', unit, NULL)} 결과가 있는지).
	 * 이미 취소된 공고에 새 취소 사건이 왔을 때 잔여 단위를 고르는 데 쓴다.
	 */
	boolean hasInvalidationTargets(UUID unitId);

	/**
	 * {@code sp_invalidate_analyses} 인자 그대로(BE3 확정 호출값 2026-11-05: reason {@code NOTICE_CANCELLED}, target_type
	 * {@code NOTICE}, target_id = 신청 단위(APPLICATION_UNIT) id, company NULL, producer {@code BE2}, data_basis NULL).
	 *
	 * @param invalidationId 멱등 키. 같은 신청 단위·같은 사유면 같은 값({@link #forCancelledUnit})
	 */
	record Invalidation(UUID invalidationId, String reason, String targetType, UUID targetId, UUID companyId,
						String producer, Instant occurredAt, String dataBasis) {

		public static final String REASON_NOTICE_CANCELLED = "NOTICE_CANCELLED";
		public static final String TARGET_NOTICE = "NOTICE";
		public static final String PRODUCER_BE2 = "BE2";

		public Invalidation {
			Objects.requireNonNull(invalidationId, "invalidationId");
			Objects.requireNonNull(reason, "reason");
			Objects.requireNonNull(targetType, "targetType");
			Objects.requireNonNull(targetId, "targetId");
			Objects.requireNonNull(producer, "producer");
			Objects.requireNonNull(occurredAt, "occurredAt");
		}

		/**
		 * 취소된 공고의 신청 단위 하나에 대한 확정 호출값. invalidationId·occurredAt은 취소 사건 원장
		 * ({@code notice_cancellation_targets}·{@code notice_cancellation_events})에 고정된 값을 넘긴다 — 같은 사건을 다시 처리하면
		 * 같은 값, 별도 사건이면 새 값(BE3 11-05 DB-08).
		 */
		public static Invalidation forCancelledUnit(UUID invalidationId, UUID unitId, Instant occurredAt) {
			return new Invalidation(invalidationId, REASON_NOTICE_CANCELLED, TARGET_NOTICE, unitId, null, PRODUCER_BE2,
				occurredAt, null);
		}
	}
}
