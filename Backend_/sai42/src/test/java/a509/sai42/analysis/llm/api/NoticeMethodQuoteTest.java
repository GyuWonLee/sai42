package a509.sai42.analysis.llm.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 1단계 방식 인용 대조(11-16): 공백 차이만 무시하고 나머지 글자는 그대로 비교한다. */
class NoticeMethodQuoteTest {

	static final String ANCHOR = "위험, 진도, 사업수행 성과물이나 산출물의 형상 및 문서를 관리하는 방법 제시";

	@Test
	@DisplayName("PDF 줄바꿈 자리에서 띄어쓰기가 빠지거나 줄바꿈·여러 칸·NBSP가 들어간 인용은 같은 인용으로 본다")
	void 공백_차이는_무시() {
		assertThat(NoticeMethodEnrichment.quoted(ANCHOR, "형상 및 문서를 관리하는 방법 제시")).isTrue();
		assertThat(NoticeMethodEnrichment.quoted(ANCHOR, "형상 및 문서를관리하는 방법 제시")).isTrue();
		assertThat(NoticeMethodEnrichment.quoted(ANCHOR, "형상 및 문서를\n              관리하는 방법")).isTrue();
		assertThat(NoticeMethodEnrichment.quoted(ANCHOR, "형상 및  문서를")).isTrue();
		assertThat(NoticeMethodEnrichment.quoted("개발환경의 구성여부와 해결방안 등", "개발환경의구성여부와 해결방안 등")).isTrue();
	}

	@Test
	@DisplayName("공백 밖의 글자가 다르거나 근거에 없는 문구, 공백뿐인 인용은 받지 않는다")
	void 다른_글자는_거절() {
		assertThat(NoticeMethodEnrichment.quoted(ANCHOR, "형상 및 문서의 관리 방법 제시")).isFalse();
		assertThat(NoticeMethodEnrichment.quoted(ANCHOR, "성과물 관리 방법")).isFalse();
		assertThat(NoticeMethodEnrichment.quoted(ANCHOR, "형상 및 문서를 관리하는 방법 제시함")).isFalse();
		assertThat(NoticeMethodEnrichment.quoted(ANCHOR, " \n\t")).isFalse();
	}
}
