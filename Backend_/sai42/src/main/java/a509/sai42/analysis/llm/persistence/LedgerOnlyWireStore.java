package a509.sai42.analysis.llm.persistence;

import java.util.UUID;

/**
 * 운영 기본 전송 기록 저장소(11-11): 원장을 거치지 않는 유료 호출을 보내기 전에 거절한다.
 * <p>
 * GMS 클라이언트는 이 저장소를 "원장 밖 직접 호출"에만 쓴다. 운영 분석은 분석 시도마다 원장 경로
 * ({@code GmsChatCompletionClient.completeRecorded}, {@code GmsDocumentExtractionClient.recordedExtraction})로만 보내고,
 * 그 경로는 원장이 준 전송 기록을 쓴다. 따라서 이 저장소가 불리면 원장 기록 없이 보내려는 것이므로 송신 전에 멈춘다
 * (보관 없는 유료 호출, UNKNOWN 재송신 판단 불가를 막는다).
 */
public final class LedgerOnlyWireStore implements AssessmentWireStore {

	@Override
	public void beforeSend(UUID requestId, String exactBody, String sha256) {
		throw new IllegalStateException("Paid LLM calls must go through the BE3 LLM ledger");
	}

	@Override
	public void received(UUID requestId, int status, String body) {
		throw new IllegalStateException("Paid LLM calls must go through the BE3 LLM ledger");
	}
}
