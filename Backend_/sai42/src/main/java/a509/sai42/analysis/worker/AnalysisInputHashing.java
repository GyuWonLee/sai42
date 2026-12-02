package a509.sai42.analysis.worker;

import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim;

/**
 * 101 입력 해시(전체 고정 봉투 {@code be3-fixed-input/v1}, 체크리스트 §10).
 * 구현이 없으면 운영 {@code Bindings}는 준비되지 않은 것으로 보고 유료 호출 전에 보류한다.
 */
@FunctionalInterface
public interface AnalysisInputHashing {

	/** @return 소문자 hex 64. 같은 고정 입력이면 같은 값 */
	String inputHash(Claim claim, NoticeFixedInputSource.FixedInput input);

	/**
	 * 해시를 낸 봉투 원문(형식 검사 통과본). 있으면 101 {@code fixed_input_json.envelope}에 남겨 9.6 근거 대조·사후 추적에 쓴다.
	 * 봉투를 쓰지 않는 구현(시험 대역 등)은 null.
	 */
	default tools.jackson.databind.JsonNode envelope(Claim claim, NoticeFixedInputSource.FixedInput input) {
		return null;
	}
}
