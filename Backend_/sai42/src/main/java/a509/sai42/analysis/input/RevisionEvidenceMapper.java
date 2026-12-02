package a509.sai42.analysis.input;

import a509.sai42.company.api.RevisionEvidence;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE1 {@link RevisionEvidence}(11-08 구현) → BE3 {@link FixedRevisionEvidence}. JSON 객체 칸(scope·value·location)은 해석·표시용 JSON 텍스트로
 * 옮기고, {@code canonicalText}는 받은 문자열 그대로 둔다(BE1: scope·value는 확정 때 DB jsonb 텍스트라 다시 만들면 해시가 달라진다).
 */
public final class RevisionEvidenceMapper {

	private static final JsonMapper JSON = new JsonMapper();

	private RevisionEvidenceMapper() {
	}

	public static FixedRevisionEvidence map(RevisionEvidence evidence) {
		if (evidence.status() == RevisionEvidence.Status.NOT_FOUND) {
			return new FixedRevisionEvidence(evidence.revisionEvidenceId(), FixedRevisionEvidence.Status.NOT_FOUND, null);
		}
		var c = evidence.content();
		var s = c.source();
		var source = new FixedRevisionEvidence.Source(FixedRevisionEvidence.Kind.valueOf(s.kind().name()), s.sourceCode(), s.observedAt(),
			s.itemId(), s.documentId(), s.extractionId(), s.location() == null ? null : JSON.writeValueAsString(s.location()), s.sourceText());
		return new FixedRevisionEvidence(evidence.revisionEvidenceId(), FixedRevisionEvidence.Status.FOUND,
			new FixedRevisionEvidence.Content(c.evidenceType(), c.title(), c.field(),
				JSON.writeValueAsString(c.scope() == null ? java.util.Map.of() : c.scope()), JSON.writeValueAsString(c.value()),
				c.canonicalText(), c.evidenceHash(), source));
	}
}
