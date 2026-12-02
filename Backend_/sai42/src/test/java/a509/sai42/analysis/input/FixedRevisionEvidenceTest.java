package a509.sai42.analysis.input;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.input.FixedRevisionEvidence.Content;
import a509.sai42.analysis.input.FixedRevisionEvidence.Kind;
import a509.sai42.analysis.input.FixedRevisionEvidence.Source;
import a509.sai42.analysis.input.FixedRevisionEvidence.Status;
import a509.sai42.common.domain.DataBasis;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE1 {@code findRevisionEvidence} 11-08 구현 표본(contracts/be1-revision-evidence, BE1 통합 테스트가 실제 확정·문서 값 확인으로 만든 값)을
 * BE3 소비 형태로 옮겨 재생한다. 표본 JSON → 레코드 매핑은 BE1 DTO 어댑터가 할 일과 같다(JSON 객체 칸은 JSON 텍스트로, itemId는 source 안).
 */
class FixedRevisionEvidenceTest {

	static final JsonMapper JSON = new JsonMapper();

	static List<FixedRevisionEvidence> samples() throws Exception {
		try (InputStream in = Objects.requireNonNull(FixedRevisionEvidenceTest.class.getResourceAsStream(
			"/contracts/be1-revision-evidence/found_samples.json"))) {
			List<FixedRevisionEvidence> list = new ArrayList<>();
			for (JsonNode node : JSON.readTree(in)) list.add(map(node));
			return list;
		}
	}

	/** BE1 응답 한 항목 → BE3 레코드. */
	static FixedRevisionEvidence map(JsonNode node) {
		UUID id = UUID.fromString(node.get("revisionEvidenceId").asText());
		Status status = Status.valueOf(node.get("status").asText());
		JsonNode c = node.get("content");
		if (c == null || c.isNull()) return new FixedRevisionEvidence(id, status, null);
		JsonNode s = c.get("source");
		Source source = new Source(Kind.valueOf(s.get("kind").asText()), text(s, "sourceCode"),
			text(s, "observedAt") == null ? null : Instant.parse(text(s, "observedAt")), uuid(s, "itemId"), uuid(s, "documentId"),
			uuid(s, "extractionId"), s.get("location") == null || s.get("location").isNull() ? null : JSON.writeValueAsString(s.get("location")),
			text(s, "sourceText"));
		return new FixedRevisionEvidence(id, status, new Content(text(c, "evidenceType"), text(c, "title"), text(c, "field"),
			JSON.writeValueAsString(c.get("scope")), JSON.writeValueAsString(c.get("value")), text(c, "canonicalText"),
			text(c, "evidenceHash"), source));
	}

	static String text(JsonNode node, String name) {
		JsonNode v = node.get(name);
		return v == null || v.isNull() ? null : v.asText();
	}

	static UUID uuid(JsonNode node, String name) {
		String v = text(node, name);
		return v == null ? null : UUID.fromString(v);
	}

	static List<UUID> ids(List<FixedRevisionEvidence> list) {
		return list.stream().map(FixedRevisionEvidence::revisionEvidenceId).toList();
	}

	static FixedRevisionEvidence with(FixedRevisionEvidence e, Content content) {
		return new FixedRevisionEvidence(e.revisionEvidenceId(), e.status(), content);
	}

	static Content withText(Content c, String canonicalText, String hash) {
		return new Content(c.evidenceType(), c.title(), c.field(), c.scopeJson(), c.valueJson(), canonicalText, hash, c.source());
	}

	@Test
	void BE1_표본_세_건은_받은_canonicalText_그대로_해시가_맞고_종류별_칸이_계약과_같다() throws Exception {
		var samples = samples();
		var result = FixedRevisionEvidence.verify(DataBasis.COMPANY_SHARED, ids(samples), samples);
		assertThat(result.verified()).hasSize(3);
		assertThat(result.notFound()).isEmpty();
		assertThat(result.unverifiable()).isEmpty();
		assertThat(result.verified()).extracting(e -> e.content().source().kind())
			.containsExactly(Kind.DOCUMENT_REVIEW, Kind.PUBLIC_SOURCE, Kind.MEMBER_INPUT);
		var document = result.verified().getFirst().content();
		assertThat(document.source().itemId()).isNotNull();
		assertThat(JSON.readTree(document.source().locationJson()).get("page").asInt()).isEqualTo(1);
		// scope·value는 해석용 JSON 텍스트. 해시 입력(jsonb 텍스트, 공백 포함)과 바이트가 달라도 된다
		assertThat(document.canonicalText()).doesNotContain(document.scopeJson());
		assertThat(JSON.readTree(document.scopeJson()).get("certType").asText()).isEqualTo("ISO_9001");
	}

	@Test
	void 범위_밖_NOT_FOUND와_옛_행의_null_canonicalText는_예외가_아니라_따로_모은다() throws Exception {
		var samples = samples();
		UUID missing = UUID.randomUUID();
		var old = with(samples.get(2), withText(samples.get(2).content(), null, samples.get(2).content().evidenceHash()));
		List<FixedRevisionEvidence> response = List.of(samples.get(0), new FixedRevisionEvidence(missing, Status.NOT_FOUND, null), old);
		var result = FixedRevisionEvidence.verify(DataBasis.COMPANY_SHARED, ids(response), response);
		assertThat(ids(result.verified())).containsExactly(samples.get(0).revisionEvidenceId());
		assertThat(result.notFound()).containsExactly(missing);
		assertThat(result.unverifiable()).containsExactly(old.revisionEvidenceId());
		assertThatThrownBy(() -> new FixedRevisionEvidence(missing, Status.NOT_FOUND, samples.get(0).content()))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 다시_만든_문자열이나_다른_필드의_본문은_거절한다() throws Exception {
		var sample = samples().get(2);
		var c = sample.content();
		// BE3가 scope·value로 다시 만든 문자열(공백 없음)은 BE1 해시와 맞지 않는다
		String rebuilt = c.field() + "\n" + c.scopeJson() + "\n" + c.valueJson();
		var rebuiltText = with(sample, withText(c, rebuilt, c.evidenceHash()));
		assertThatThrownBy(() -> FixedRevisionEvidence.verify(DataBasis.COMPANY_SHARED, List.of(sample.revisionEvidenceId()), List.of(rebuiltText)))
			.hasMessageContaining("does not cover");
		var upper = with(sample, withText(c, c.canonicalText(), c.evidenceHash().toUpperCase()));
		assertThatThrownBy(() -> FixedRevisionEvidence.verify(DataBasis.COMPANY_SHARED, List.of(sample.revisionEvidenceId()), List.of(upper)))
			.hasMessageContaining("does not cover");
		var otherField = with(sample, new Content(c.evidenceType(), c.title(), "employeeCount", c.scopeJson(), c.valueJson(),
			c.canonicalText(), c.evidenceHash(), c.source()));
		assertThatThrownBy(() -> FixedRevisionEvidence.verify(DataBasis.COMPANY_SHARED, List.of(sample.revisionEvidenceId()), List.of(otherField)))
			.hasMessageContaining("another field");
	}

	@Test
	void 순서_누락과_상한을_넘는_요청을_거절하고_중복_요청은_한_번으로_센다() throws Exception {
		var samples = samples();
		UUID a = samples.get(0).revisionEvidenceId(), b = samples.get(1).revisionEvidenceId();
		assertThat(FixedRevisionEvidence.verify(DataBasis.COMPANY_SHARED, List.of(a, b, a), samples.subList(0, 2)).verified()).hasSize(2);
		assertThatThrownBy(() -> FixedRevisionEvidence.verify(DataBasis.COMPANY_SHARED, List.of(a, b), List.of(samples.get(1), samples.get(0))))
			.hasMessageContaining("order");
		assertThatThrownBy(() -> FixedRevisionEvidence.verify(DataBasis.COMPANY_SHARED, List.of(a, b), List.of(samples.get(0))))
			.hasMessageContaining("Incomplete");
		List<UUID> tooMany = IntStream.range(0, 101).mapToObj(i -> UUID.randomUUID()).toList();
		assertThatThrownBy(() -> FixedRevisionEvidence.verify(DataBasis.COMPANY_SHARED, tooMany, List.of()))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> FixedRevisionEvidence.verify(DataBasis.COMPANY_SHARED, Collections.emptyList(), List.of()))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 종류별_필수_칸과_공개_범위를_지킨다() throws Exception {
		var samples = samples();
		var member = samples.get(2);
		assertThatThrownBy(() -> FixedRevisionEvidence.verify(DataBasis.PUBLIC_ONLY, List.of(member.revisionEvidenceId()), List.of(member)))
			.hasMessageContaining("PUBLIC_ONLY");
		// 공개 범위에서도 공공 원천 근거는 통과한다
		var pub = samples.get(1);
		assertThat(FixedRevisionEvidence.verify(DataBasis.PUBLIC_ONLY, List.of(pub.revisionEvidenceId()), List.of(pub)).verified()).hasSize(1);
		var c = member.content();
		var noItem = with(member, new Content(c.evidenceType(), c.title(), c.field(), c.scopeJson(), c.valueJson(), c.canonicalText(),
			c.evidenceHash(), new Source(Kind.MEMBER_INPUT, null, null, null, null, null, null, null)));
		assertThatThrownBy(() -> FixedRevisionEvidence.verify(DataBasis.COMPANY_SHARED, List.of(member.revisionEvidenceId()), List.of(noItem)))
			.hasMessageContaining("itemId");
		var d = samples.get(0).content();
		var noExtraction = with(samples.get(0), new Content(d.evidenceType(), d.title(), d.field(), d.scopeJson(), d.valueJson(),
			d.canonicalText(), d.evidenceHash(), new Source(Kind.DOCUMENT_REVIEW, null, null, d.source().itemId(), d.source().documentId(),
				null, null, null)));
		assertThatThrownBy(() -> FixedRevisionEvidence.verify(DataBasis.COMPANY_SHARED, List.of(samples.get(0).revisionEvidenceId()),
			List.of(noExtraction))).hasMessageContaining("extractionId");
	}
}
