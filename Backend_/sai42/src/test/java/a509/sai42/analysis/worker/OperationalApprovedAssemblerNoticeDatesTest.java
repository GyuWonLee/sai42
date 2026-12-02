package a509.sai42.analysis.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates;
import a509.sai42.analysis.llm.application.AssessmentPromptFactory;

/** 공고 날짜를 3단계 채점 문맥에 싣는 규칙(11-16): KST 날짜, 공고일은 최초 게시일, 없는 날짜는 생략. */
class OperationalApprovedAssemblerNoticeDatesTest {

	static final Map<String, String> CONTEXT = Map.of("application_role", "PARTICIPATING_COMPANY", "application_scope", "SINGLE", "schema_version", "1");

	@Test
	@DisplayName("공고 날짜를 KST 날짜로 바꿔 정렬된 JSON 문자열로 싣는다. 공고일(noticeDate)은 최초 게시일이다")
	void 공고_날짜를_KST로_싣는다() {
		var dates = new NoticeDates(Instant.parse("2026-11-12T01:00:00Z"), Instant.parse("2026-11-11T15:30:00Z"),
			null, Instant.parse("2026-11-26T01:00:00Z"));

		var context = OperationalApprovedAssembler.withNoticeDates(CONTEXT, dates);

		assertThat(context).containsAllEntriesOf(CONTEXT);
		assertThat(context.get(AssessmentPromptFactory.NOTICE_DATES_CONTEXT_KEY))
			.isEqualTo("{\"bidDeadlineDate\":\"2026-11-26\",\"noticeDate\":\"2026-11-12\",\"noticePublishedDate\":\"2026-11-12\"}");
	}

	@Test
	@DisplayName("날짜가 하나도 없거나 날짜 객체가 없으면 문맥을 그대로 둔다")
	void 날짜가_없으면_그대로() {
		assertThat(OperationalApprovedAssembler.withNoticeDates(CONTEXT, NoticeDates.UNKNOWN)).isEqualTo(CONTEXT);
		assertThat(OperationalApprovedAssembler.withNoticeDates(CONTEXT, null)).isEqualTo(CONTEXT);
	}
}
