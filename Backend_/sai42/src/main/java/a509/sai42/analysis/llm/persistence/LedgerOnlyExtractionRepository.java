package a509.sai42.analysis.llm.persistence;

import java.util.Optional;
import java.util.UUID;

import a509.sai42.analysis.llm.api.DocumentExtractionResponse;

/**
 * 운영 추출 저장소(11-11): 쓰이면 안 된다. 운영 분석은 추출을 원장 경로({@code recordedExtraction})로만 하고, 그 경로는 원장이
 * 점유·보관·재사용을 맡는다({@code LedgerCallAdapter.extract}). 이 저장소는 원장 밖 이전 경로용이라, 불리면 유료 호출 전에 멈춘다.
 */
public final class LedgerOnlyExtractionRepository implements DocumentExtractionRepository {

	private static IllegalStateException ledgerOnly() {
		return new IllegalStateException("Document extraction must go through the BE3 LLM ledger");
	}

	@Override
	public Optional<Saved> findValidated(String inputChecksum, String configurationChecksum) {
		throw ledgerOnly();
	}

	@Override
	public boolean claim(UUID requestId, String inputChecksum, String configurationChecksum) {
		throw ledgerOnly();
	}

	@Override
	public void transition(UUID requestId, State state, DocumentExtractionResponse response) {
		throw ledgerOnly();
	}
}
