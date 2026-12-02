package a509.sai42.analysis.llm.persistence;

/**
 * 운영 산출물 저장소(11-11): 본문을 따로 저장하지 않고 원장 행을 가리키는 참조만 돌려준다.
 * 운영 분석의 정확한 요청 본문·응답은 원장 CALL 행(같은 요청 ID)에 이미 보관되므로, 두 곳에 같은 본문을 두지 않는다
 * (파기도 원장 한 곳에서 한다). 참조 모양: {@code ledger:<단계>:<요청 ID>}.
 */
public final class LedgerArtifactRefs implements AssessmentArtifactStore {

	@Override
	public ArtifactRef store(Artifact artifact) {
		return new ArtifactRef("ledger:" + artifact.stage().name() + ":" + artifact.requestId());
	}
}
