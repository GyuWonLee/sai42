package a509.sai42.notice.parse;

import java.util.UUID;

import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.integration.ai.parse.ParsedDocumentLocations.Parsed;

/**
 * 검증을 통과한 AI 파싱 결과를 받아 보존하는 곳. 구현체는 {@link NoticeParseResultStore}(DB-03 개정판 1부, 11-05).
 *
 * <p>실행기는 이 호출이 정상으로 끝난 뒤에만 015를 SUCCEEDED로 닫는다. 일반 예외면 015는 PROCESSING으로 남고 다음 폴링에서
 * 다시 결과를 받는다(같은 결과를 두 번 받을 수 있으므로 구현체는 {@code parseResultId} 기준으로 멱등이어야 한다).
 * 충돌·입력 불일치처럼 재시도해도 같은 결과면 실행기가 015를 FAILED로 닫는다.</p>
 */
public interface ParseResultSink {

	/**
	 * @param runId 015 행 id(= serviceJobId)
	 * 원응답 봉투를 손실 없이 보존해야 한다. 요약 locations만 저장하면 conversion(원본/파생 해시,
	 * DERIVED_HWPX), warnings, ocrSources 및 coverage가 사라진다. locations는 보조 색인이다.
	 * 같은 parseResultId+resultContentSha256은 멱등 수용, 같은 ID에 다른 지문은 거절한다.
	 * 원본 HWP 쪽 번호로 파생 HWPX 좌표를 바꾸거나 PARTIAL을 PARSED로 승격하지 않는다.
	 */
	void accept(UUID runId, VerifiedResult result, Parsed locations);

	/**
	 * P 없이 끝난 시도의 결과(FAILED·UNSUPPORTED_FORMAT)를 006에 반영한다. 기본은 아무것도 하지 않는다.
	 */
	default void recordOutcome(UUID runId, String outcome) {
	}
}
