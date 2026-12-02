package a509.sai42.notice.version;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;
import a509.sai42.notice.version.CancellationJudgment.Kind;
import a509.sai42.notice.version.CancellationJudgment.UndeterminedReason;

/**
 * 취소 판정기: 공식 자료(참고자료 1.2 {@code ntceKindNm})가 명시한 값만 정확히 인정하고 나머지는 판정 보류.
 */
class NoticeCancellationJudgeTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	@ParameterizedTest
	@ValueSource(strings = {"등록공고", "변경공고", "재공고"})
	void 공식_자료의_정상_값과_정확히_같으면_정상이다(String kind) {
		CancellationJudgment judgment = NoticeCancellationJudge.judge(observed(kind));

		assertThat(judgment.kind()).isEqualTo(Kind.NORMAL);
		assertThat(judgment.observedKind()).isEqualTo(kind);
		assertThat(judgment.undeterminedReason()).isEmpty();
	}

	@Test
	void 취소공고와_정확히_같으면_취소다() {
		CancellationJudgment judgment = NoticeCancellationJudge.judge(observed("취소공고"));

		assertThat(judgment.kind()).isEqualTo(Kind.CANCELLED);
		assertThat(judgment.observedKind()).isEqualTo("취소공고");
	}

	@ParameterizedTest
	@NullAndEmptySource
	void 공고_종류가_없으면_보류다(String kind) {
		CancellationJudgment judgment = NoticeCancellationJudge.judge(observed(kind));

		assertThat(judgment.kind()).isEqualTo(Kind.UNDETERMINED);
		assertThat(judgment.undeterminedReason()).contains(UndeterminedReason.KIND_MISSING);
	}

	@ParameterizedTest
	@ValueSource(strings = {"재입찰", " 등록공고", "등록공고 ", "취소 공고", "취소", "등록", "CANCELLED", "변경공고(취소)"})
	void 공식_자료에_없거나_변형된_값은_정상으로_보지_않고_보류다(String kind) {
		CancellationJudgment judgment = NoticeCancellationJudge.judge(observed(kind));

		assertThat(judgment.kind()).isEqualTo(Kind.UNDETERMINED);
		assertThat(judgment.undeterminedReason()).contains(UndeterminedReason.KIND_UNKNOWN);
		assertThat(judgment.observedKind()).isEqualTo(kind);
	}

	@Test
	void 재확인_실패와_불일치는_보류이며_원문_값을_보존한다() {
		ObservedServiceNotice notice = observed("등록공고");

		CancellationJudgment failed = NoticeCancellationJudge.undetermined(notice, UndeterminedReason.RECHECK_FAILED);
		CancellationJudgment mismatch = NoticeCancellationJudge.undetermined(notice, UndeterminedReason.RECHECK_MISMATCH);

		assertThat(failed.kind()).isEqualTo(Kind.UNDETERMINED);
		assertThat(failed.undeterminedReason()).contains(UndeterminedReason.RECHECK_FAILED);
		assertThat(mismatch.undeterminedReason()).contains(UndeterminedReason.RECHECK_MISMATCH);
		assertThat(failed.observedKind()).isEqualTo("등록공고");
	}

	@Test
	void 실호출_고정_자료의_공고는_모두_등록공고라_정상으로_판정된다() throws Exception {
		List<String> kinds;
		try (InputStream in = getClass().getResourceAsStream("/procurement/notice/service-notice-list-multiple.json")) {
			kinds = MAPPER.readTree(in).findValues("ntceKindNm").stream().map(JsonNode::asText).toList();
		}
		assertThat(kinds).isNotEmpty().containsOnly("등록공고");

		for (String kind : kinds) {
			assertThat(NoticeCancellationJudge.judge(observed(kind)).kind()).isEqualTo(Kind.NORMAL);
		}
	}

	private static ObservedServiceNotice observed(String ntceKindNm) {
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("bidNtceNo", "R26BK01779921");
		fields.put("bidNtceOrd", "000");
		fields.put("bidNtceNm", "제목");
		fields.put("ntceKindNm", ntceKindNm);
		return ObservedServiceNotice.from(MAPPER.convertValue(fields, ServiceNoticeItem.class));
	}
}
