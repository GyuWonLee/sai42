package a509.sai42.integration.procurement.attachment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;
import tools.jackson.databind.json.JsonMapper;

class NoticeAttachmentSourcesTest {

	private final JsonMapper mapper = JsonMapper.builder().build();

	@Test
	void 표준_공고서와_규격서를_원천_필드_순서대로_꺼낸다() {
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("ntceSpecDocUrl3", "https://www.g2b.go.kr/file/3");
		fields.put("stdNtceDocUrl", "https://www.g2b.go.kr/file/std");
		fields.put("ntceSpecDocUrl1", "  https://www.g2b.go.kr/file/1 ");
		fields.put("ntceSpecDocUrl10", "https://www.g2b.go.kr/file/10");

		var sources = NoticeAttachmentSources.from(item(fields));

		assertThat(sources).extracting(NoticeAttachmentSource::sourceFieldPath)
			.containsExactly("stdNtceDocUrl", "ntceSpecDocUrl1", "ntceSpecDocUrl3", "ntceSpecDocUrl10");
		assertThat(sources.get(0).role()).isEqualTo(NoticeAttachmentRole.STANDARD_NOTICE);
		assertThat(sources.get(0).slot()).isZero();
		assertThat(sources.get(1).role()).isEqualTo(NoticeAttachmentRole.SPECIFICATION_ATTACHMENT);
		assertThat(sources.get(1).sourceUrl()).isEqualTo("https://www.g2b.go.kr/file/1");
		assertThat(sources.get(3).slot()).isEqualTo(10);
	}

	@Test
	void 값이_없거나_빈_문자열인_필드는_첨부가_없는_것으로_본다() {
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("stdNtceDocUrl", "");
		fields.put("ntceSpecDocUrl2", "   ");

		assertThat(NoticeAttachmentSources.from(item(fields))).isEmpty();
	}

	@Test
	void 파일명은_있는데_URL이_비어_있으면_누락하지_않고_URL_없는_첨부로_남긴다() {
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("ntceSpecDocUrl3", "  ");
		fields.put("ntceSpecFileNm3", "과업지시서.hwp");
		fields.put("ntceSpecDocUrl4", "");
		fields.put("ntceSpecFileNm4", " ");

		List<NoticeAttachmentSource> sources = NoticeAttachmentSources.from(item(fields));

		assertThat(sources).singleElement().satisfies(source -> {
			assertThat(source.sourceFieldPath()).isEqualTo("ntceSpecDocUrl3");
			assertThat(source.sourceUrl()).isNull();
			assertThat(source.sourceFileName()).isEqualTo("과업지시서.hwp");
		});
	}

	@Test
	void URL과_파일명이_모두_없으면_첨부를_만들_수_없다() {
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> new NoticeAttachmentSource(
				NoticeAttachmentRole.SPECIFICATION_ATTACHMENT, 1, "ntceSpecDocUrl1", " ", null))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 같은_URL이_여러_칸에_있어도_칸마다_따로_남긴다() {
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("ntceSpecDocUrl1", "https://www.g2b.go.kr/file/same");
		fields.put("ntceSpecDocUrl2", "https://www.g2b.go.kr/file/same");

		assertThat(NoticeAttachmentSources.from(item(fields))).extracting(NoticeAttachmentSource::slot)
			.containsExactly(1, 2);
	}

	@Test
	void 규격서는_같은_번호의_파일명을_함께_남기고_표준_공고서는_파일명이_없다() {
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("stdNtceDocUrl", "https://www.g2b.go.kr/file/std");
		fields.put("ntceSpecDocUrl1", "https://www.g2b.go.kr/file/1");
		fields.put("ntceSpecFileNm1", " 제안요청서.hwp ");
		fields.put("ntceSpecDocUrl2", "https://www.g2b.go.kr/file/2");
		fields.put("ntceSpecFileNm2", "  ");
		fields.put("ntceSpecFileNm3", "URL 없는 파일명.pdf");

		var sources = NoticeAttachmentSources.from(item(fields));

		// 3번은 URL이 없지만 파일명이 있어 누락하지 않는다(저장 단계에서 URL_MISSING)
		assertThat(sources).extracting(NoticeAttachmentSource::sourceFileName)
			.containsExactly(null, "제안요청서.hwp", null, "URL 없는 파일명.pdf");
		assertThat(sources.get(3).sourceUrl()).isNull();
	}

	private ServiceNoticeItem item(Map<String, Object> fields) {
		return mapper.convertValue(fields, ServiceNoticeItem.class);
	}
}
