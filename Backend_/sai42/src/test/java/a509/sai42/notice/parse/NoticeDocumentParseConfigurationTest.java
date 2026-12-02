package a509.sai42.notice.parse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class NoticeDocumentParseConfigurationTest {
	private final ApplicationContextRunner context = new ApplicationContextRunner()
		.withUserConfiguration(NoticeDocumentParseConfiguration.class);

	@Test
	void 기본_OFF에서는_연결_설정이나_외부_클라이언트가_없어도_빈을_만들지_않는다() {
		context.run(c -> assertThat(c).hasNotFailed().doesNotHaveBean(NoticeDocumentParseRunner.class)
			.doesNotHaveBean(NoticeDocumentParseScheduler.class));
	}

	@Test
	void ON인데_지정공고와_시간설정이_없으면_시작에_실패한다() {
		context.withPropertyValues("sai42.notice.parse.enabled=true")
			.run(c -> assertThat(c).hasFailed());
	}

	@Test
	void 명시한_설정과_기존_클라이언트_결과저장기로_운영빈을_조립한다() {
		context
			.withBean(a509.sai42.notice.quality.DocumentProcessingRunRecorder.class,
				() -> mock(a509.sai42.notice.quality.DocumentProcessingRunRecorder.class))
			.withBean(org.springframework.jdbc.core.JdbcTemplate.class,
				() -> mock(org.springframework.jdbc.core.JdbcTemplate.class))
			.withBean(a509.sai42.integration.storage.FileStorage.class,
				() -> mock(a509.sai42.integration.storage.FileStorage.class))
			.withBean(a509.sai42.integration.ai.parse.DocumentParseApiClient.class,
				() -> mock(a509.sai42.integration.ai.parse.DocumentParseApiClient.class))
			.withBean(ParseResultSink.class, () -> mock(ParseResultSink.class))
			.withBean(tools.jackson.databind.json.JsonMapper.class, tools.jackson.databind.json.JsonMapper::new)
			.withBean(java.time.Clock.class, java.time.Clock::systemUTC)
			.withPropertyValues("sai42.notice.parse.enabled=true",
				"sai42.notice.parse.revision-id=00000000-0000-4000-8000-000000000397",
				"sai42.notice.parse.policy-version=notice-parse/limited-v1",
				"sai42.notice.parse.signed-url-ttl=5m", "sai42.notice.parse.poll-interval=30s",
				"sai42.notice.parse.lease-duration=5m", "sai42.notice.parse.submit-timeout=3m",
				"sai42.notice.parse.unconfirmed-timeout=30m", "sai42.notice.parse.batch-size=1")
			.run(c -> assertThat(c).hasNotFailed().hasSingleBean(NoticeDocumentParseRunner.class)
				.hasSingleBean(NoticeDocumentParseScheduler.class));
	}

	@Test
	void 신고형식은_대소문자와_점이있는_파일명을_지원하고_불명은_OTHER다() {
		assertThat(NoticeDocumentParseScheduler.declaredFormat("공고문.최종.PdF")).isEqualTo(
			a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat.PDF);
		for (String name : new String[] {"공고문", "파일.zip", "파일.pdf.exe", "파일."}) {
			assertThat(NoticeDocumentParseScheduler.declaredFormat(name)).isEqualTo(
				a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat.OTHER);
		}
	}

	@Test
	void 확장자없는_실제문서는_저장MIME으로_신고하고_확장자가있으면_보존한다() {
		var pdf = a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat.PDF;
		assertThat(NoticeDocumentParseScheduler.declaredFormat("입찰공고서", "application/pdf")).isEqualTo(pdf);
		assertThat(NoticeDocumentParseScheduler.declaredFormat("입찰공고서", "Application/PDF; charset=binary")).isEqualTo(pdf);
		assertThat(NoticeDocumentParseScheduler.declaredFormat("공고문.pdf", "application/octet-stream")).isEqualTo(pdf);
		assertThat(NoticeDocumentParseScheduler.declaredFormat("공고문", "application/octet-stream")).isEqualTo(
			a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat.OTHER);
	}
}
