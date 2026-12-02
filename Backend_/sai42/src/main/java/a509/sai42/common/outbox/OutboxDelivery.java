package a509.sai42.common.outbox;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 재분석 접수 결과(API 명세 10.1). 두 값을 모두 outbox 행에 기록한다.
 *
 * @param analysisJobId 분석 작업 ID. STALE_IGNORED(연결된 기존 작업 없음)·OBSERVED(작업을 만들지 않는 관측)면 null일 수 있다
 * @param disposition   CREATED, DUPLICATE, MERGED, STALE_IGNORED, OBSERVED (d_dispatch_disposition)
 */
public record OutboxDelivery(UUID analysisJobId, String disposition) {

	// 작업 없이 닫을 수 있는 처리 방식. OBSERVED는 NOTICE_CORRECTION_DRAFTED(`notice`) 전용이라 `company` outbox(138)에는 오지 않는다
	private static final Set<String> WITHOUT_JOB = Set.of("STALE_IGNORED", "OBSERVED");

	public OutboxDelivery {
		Objects.requireNonNull(disposition, "disposition");
		if (!WITHOUT_JOB.contains(disposition)) {
			Objects.requireNonNull(analysisJobId, "analysisJobId");
		}
	}
}
