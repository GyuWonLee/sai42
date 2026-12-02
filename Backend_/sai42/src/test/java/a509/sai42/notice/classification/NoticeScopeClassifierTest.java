package a509.sai42.notice.classification;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

import a509.sai42.notice.classification.NoticeScopeClassifier.Code;
import a509.sai42.notice.classification.NoticeScopeClassifier.Level;
import a509.sai42.notice.classification.NoticeScopeClassifier.Result;
import a509.sai42.notice.classification.NoticeScopeClassifier.ScopeStatus;

class NoticeScopeClassifierTest {

	@Test
	void 세부_키워드가_있으면_세부_코드와_부모_그룹을_주고_그룹만_코드는_뺀다() {
		Result result = NoticeScopeClassifier.classify("2026년 AI 민원 상담 챗봇 구축 용역", Map.of());

		assertThat(result.status()).isEqualTo(ScopeStatus.IN_SERVICE_SCOPE);
		assertThat(result.codes()).extracting(Code::code).contains("AI_CHATBOT").doesNotContain("AI");
		assertThat(result.codes()).filteredOn(c -> c.code().equals("AI_CHATBOT"))
			.extracting(Code::parentCode, Code::level).containsExactly(org.assertj.core.groups.Tuple.tuple("AI", Level.DETAIL));
	}

	@Test
	void 그룹만_분명하면_그룹_코드만_준다() {
		Result result = NoticeScopeClassifier.classify("인공지능 기반 행정 혁신 컨설팅", Map.of());

		assertThat(result.codes()).extracting(Code::code, Code::parentCode, Code::level)
			.containsExactly(org.assertj.core.groups.Tuple.tuple("AI", null, Level.GROUP_ONLY));
	}

	@Test
	void 영문_약어는_다른_단어_안에서는_맞지_않는다() {
		assertThat(NoticeScopeClassifier.contains("mainframe", "ai")).isFalse();
		assertThat(NoticeScopeClassifier.contains("ai기반", "ai")).isTrue();
	}

	@Test
	void 정보화_문맥이_없으면_유지관리_고도화를_붙이지_않고_범위_밖이다() {
		Result facility = NoticeScopeClassifier.classify("청사 시설물 유지관리 용역", Map.of());
		Result sewer = NoticeScopeClassifier.classify("하수처리시설 고도화 기본설계", Map.of());

		assertThat(facility.status()).isEqualTo(ScopeStatus.OUT_OF_SERVICE_SCOPE);
		assertThat(facility.codes()).isEmpty();
		assertThat(sewer.status()).isEqualTo(ScopeStatus.OUT_OF_SERVICE_SCOPE);
	}

	@Test
	void 정보화_문맥이_있으면_유지관리_코드를_준다() {
		Result result = NoticeScopeClassifier.classify("홈페이지 유지관리 용역", Map.of());

		assertThat(result.codes()).extracting(Code::code).containsExactlyInAnyOrder("SW_MAINTENANCE", "SW_WEB_MOBILE");
	}

	@Test
	void 공공조달분류가_정보화면_코드_없이도_범위_안이고_경계_단어만_있으면_검토_필요다() {
		Result byClass = NoticeScopeClassifier.classify("통합 운영 지원 용역",
			Map.of("pubPrcrmntLrgClsfcNm", "소프트웨어개발및유지보수서비스"));
		Result weak = NoticeScopeClassifier.classify("스마트 관광 안내 체계 구축", Map.of());

		assertThat(byClass.status()).isEqualTo(ScopeStatus.IN_SERVICE_SCOPE);
		assertThat(byClass.usedFields()).containsExactly(NoticeScopeClassifier.TITLE_FIELD, "pubPrcrmntLrgClsfcNm");
		assertThat(weak.status()).isEqualTo(ScopeStatus.REVIEW_REQUIRED);
		assertThat(weak.codes()).isEmpty();
	}
}
