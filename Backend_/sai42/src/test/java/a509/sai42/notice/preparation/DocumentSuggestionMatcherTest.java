package a509.sai42.notice.preparation;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.notice.preparation.DocumentSuggestionMatcher.Document;
import a509.sai42.notice.preparation.DocumentSuggestionMatcher.Suggestion;

class DocumentSuggestionMatcherTest {

	private static final Instant T = Instant.parse("2026-11-06T00:00:00Z");

	@Test
	void 서류_이름이_문서_이름에_있으면_강하게_유형만_같으면_약하게_제안하고_무관하면_제안하지_않는다() {
		UUID exact = UUID.randomUUID();
		UUID typeOnly = UUID.randomUUID();
		UUID unrelated = UUID.randomUUID();
		List<Suggestion> result = DocumentSuggestionMatcher.suggest("중소기업확인서 사본 1부", null, List.of(
			new Document(exact, "2026_중소기업 확인서.pdf", "CERTIFICATE", T),
			new Document(typeOnly, "ISO9001 인증서.pdf", "CERTIFICATE", T.minusSeconds(60)),
			new Document(unrelated, "회사소개서.pdf", "PORTFOLIO", T)), Set.of());

		assertThat(result).extracting(Suggestion::documentId).containsExactly(exact, typeOnly);
		assertThat(result.getFirst().score()).isEqualByComparingTo("1.0");
		assertThat(result.getFirst().reasons()).containsExactly("NAME_EXACT", "TYPE");
		assertThat(result.get(1).score()).isEqualByComparingTo("0.3");
	}

	@Test
	void 이미_연결_제안_거절된_문서는_빼고_항목당_최대_5건() {
		UUID linked = UUID.randomUUID();
		List<Document> docs = new java.util.ArrayList<>();
		docs.add(new Document(linked, "사업자등록증.pdf", "CERTIFICATE", T));
		for (int i = 0; i < 7; i++) {
			docs.add(new Document(UUID.randomUUID(), "인증서" + i + ".pdf", "CERTIFICATE", T.minusSeconds(i)));
		}

		List<Suggestion> result = DocumentSuggestionMatcher.suggest("사업자등록증", null, docs, Set.of(linked));

		assertThat(result).hasSize(DocumentSuggestionMatcher.MAX_PER_ITEM)
			.extracting(Suggestion::documentId).doesNotContain(linked);
	}

	@Test
	void 기대_유형은_항목_제목과_설명의_낱말로_정한다() {
		assertThat(DocumentSuggestionMatcher.expectedTypes("최근 3년 사업수행 실적증명서")).contains("PROJECT_EVIDENCE");
		assertThat(DocumentSuggestionMatcher.expectedTypes("국세 완납증명서")).contains("FINANCIAL", "CERTIFICATE");
		assertThat(DocumentSuggestionMatcher.expectedTypes("입찰 참가 신청서")).isEmpty();
		assertThat(DocumentSuggestionMatcher.compact("사업자등록증 사본 1부")).isEqualTo("사업자등록증");
	}
}
