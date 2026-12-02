package a509.sai42.notice.structuring;

import java.util.UUID;

import tools.jackson.databind.JsonNode;

/**
 * 구조화 실행기 가운데 구간(AI 후처리 준비 → GMS 모델 호출 → 후처리 → FINAL → R 봉인)의 자리.
 *
 * <p>AI GMS 공개 송신 메서드(검증한 바이트를 그대로 보내는 메서드)가 정해지면 구현을 넣는다. 그 전에는
 * {@link Unavailable}이 빈으로 등록돼 {@link #available()}이 false이고, 실행기는 <b>시도를 시작하지 않는다</b>
 * (시도는 공고 버전당 3회 상한이라 처리하지 못할 시도를 열면 횟수만 줄어든다).</p>
 */
public interface NoticeStructuringModelStage {

	/** 가운데 구간을 실제로 돌릴 수 있는지. false면 실행기가 새 시도를 시작하지 않는다. */
	boolean available();

	/**
	 * 시도 하나의 가운데 구간. 호출 기록(159)·임대 연장은 구현 몫이다. 바깥 트랜잭션 없이 불린다.
	 *
	 * @return FINAL까지 가서 R을 봉인했으면 {@link Outcome#finished}, 아니면 {@link Outcome#failed}(시도 error_code)
	 */
	Outcome run(Attempt attempt);

	/**
	 * @param revisionId       공고 확정 버전
	 * @param runId            시도(PROCESSING)
	 * @param lease            시도 임대 토큰
	 * @param inputSelectionId 이 시도의 S1
	 */
	record Attempt(UUID revisionId, UUID runId, UUID lease, UUID inputSelectionId) {
	}

	/**
	 * @param resultSetId   봉인된 R(finished일 때)
	 * @param finalResponse 검증을 통과한 FINAL 응답(finished일 때)
	 * @param errorCode     실패 사유(failed일 때)
	 */
	record Outcome(UUID resultSetId, JsonNode finalResponse, String errorCode) {

		public static Outcome finished(UUID resultSetId, JsonNode finalResponse) {
			return new Outcome(resultSetId, finalResponse, null);
		}

		public static Outcome failed(String errorCode) {
			return new Outcome(null, null, errorCode);
		}

		public boolean isFinished() {
			return resultSetId != null && finalResponse != null;
		}
	}

	/** 가운데 구간이 아직 없음(기본 빈). */
	final class Unavailable implements NoticeStructuringModelStage {

		@Override
		public boolean available() {
			return false;
		}

		@Override
		public Outcome run(Attempt attempt) {
			return Outcome.failed("MODEL_STAGE_UNAVAILABLE");
		}
	}
}
