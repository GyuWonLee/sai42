package a509.sai42.notice.collection;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 공고 수집 작업 완료 증거(047 {@code completion_evidence_json}, ERD 5.2.2 필수 구조).
 *
 * <p>{@code unresolved_record_count = 0}, {@code pending_db_write_count = 0}, {@code required_outbox_registered = true}가
 * 아니면 완료 증거가 될 수 없으므로 생성 자체를 거절한다({@code sp_complete_collection}의 "완료 정책/증거/미처리 실패 확인").
 * 값이 참인지(실제로 003 적재·outbox 등록이 끝났는지)는 호출자가 같은 트랜잭션에서 확인한 뒤 넘긴다.</p>
 *
 * <p>2026-11-04 BE3 회신 이후 139는 003 DRAFT 생성이 아니라 DRAFT→FINALIZED 전이 때 기록한다. 따라서 "필요한 outbox"는
 * 이 수집 실행이 FINALIZED로 전환한 버전의 139 두 basis 행이며, DRAFT만 만든 실행에는 필요한 139가 없다(BE2 해석, 제안 단계 —
 * 수집 완료와 최종화 조건이 합의되면 확정). DRAFT 생성 결과로 이 값을 채우지 않는다.</p>
 *
 * @param evaluatedAt       완료 판정 시각
 * @param terminalApiCallId 종료를 확정한 041 호출(빈 페이지 등) id
 * @param terminalReason    종료 사유(stop_rule 이름 등)
 * @param committedPages    커밋한 페이지 수
 * @param committedRecords  커밋한 레코드 수
 * @param sourceTotalCount  원천이 알린 전체 건수. 모르면 null
 */
public record CollectionCompletionEvidence(Instant evaluatedAt, UUID terminalApiCallId, String terminalReason,
										   long committedPages, long committedRecords, Long sourceTotalCount,
										   long unresolvedRecordCount, long pendingDbWriteCount,
										   boolean requiredOutboxRegistered) {

	public CollectionCompletionEvidence {
		Objects.requireNonNull(evaluatedAt, "evaluatedAt");
		Objects.requireNonNull(terminalApiCallId, "terminalApiCallId");
		if (terminalReason == null || terminalReason.isBlank()) {
			throw new IllegalArgumentException("terminalReason은 비어 있을 수 없습니다.");
		}
		if (committedPages < 0 || committedRecords < 0) {
			throw new IllegalArgumentException("committed 수는 0 이상이어야 합니다.");
		}
		if (unresolvedRecordCount != 0) {
			throw new IllegalArgumentException("미처리 레코드가 남아 있으면 완료할 수 없습니다: " + unresolvedRecordCount);
		}
		if (pendingDbWriteCount != 0) {
			throw new IllegalArgumentException("미반영 DB 쓰기가 남아 있으면 완료할 수 없습니다: " + pendingDbWriteCount);
		}
		if (!requiredOutboxRegistered) {
			throw new IllegalArgumentException("필요한 outbox가 등록되지 않았으면 완료할 수 없습니다.");
		}
	}

	/** 047에 저장할 본문(schema_version 제외). */
	Map<String, Object> toJson() {
		Map<String, Object> json = new LinkedHashMap<>();
		json.put("evaluated_at", evaluatedAt.toString());
		json.put("terminal_api_call_id", terminalApiCallId.toString());
		json.put("terminal_reason", terminalReason);
		json.put("committed_pages", committedPages);
		json.put("committed_records", committedRecords);
		json.put("unresolved_record_count", unresolvedRecordCount);
		json.put("pending_db_write_count", pendingDbWriteCount);
		json.put("required_outbox_registered", requiredOutboxRegistered);
		json.put("source_total_count", sourceTotalCount);
		return json;
	}
}
