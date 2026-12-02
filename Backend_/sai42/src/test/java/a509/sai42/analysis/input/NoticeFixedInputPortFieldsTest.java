package a509.sai42.analysis.input;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import a509.sai42.analysis.input.NoticeFixedInputSource.Area;
import a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus;
import a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule;
import a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput;
import a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates;

/** 010 비교 칸·공고 날짜 4칸: 이전 형식은 그대로 받고, 새 칸은 원문 그대로 싣는다. */
class NoticeFixedInputPortFieldsTest {

	final JsonMapper json = new JsonMapper();
	final UUID rule = UUID.randomUUID();

	FixedInput input(List<EligibilityRule> rules, NoticeDates dates) {
		return new FixedInput(UUID.randomUUID(), 1, UUID.randomUUID(), 1, "hash", new Area(AreaStatus.READY_DATA, null), rules,
			new Area(AreaStatus.NOT_READY, null), List.of(), List.of(), new Area(AreaStatus.NOT_READY, null), List.of(), List.of(), null, dates);
	}

	@Test
	void 이전_형식은_비교_칸과_날짜가_없는_것으로_받는다() {
		var old = new EligibilityRule(rule, null, "CONDITION", null, true, "최근 3년 실적 2건 이상", "PARTICIPATING_COMPANY");
		assertThat(old.comparison()).isNull();
		assertThat(old.requiredValue()).isNull();
		assertThat(old.resultSchemaVersion()).isNull();
		assertThat(old.processorVersion()).isNull();
		var fixed = new FixedInput(UUID.randomUUID(), 1, UUID.randomUUID(), 1, "hash", new Area(AreaStatus.READY_DATA, null), List.of(old),
			new Area(AreaStatus.NOT_READY, null), List.of(), List.of(), new Area(AreaStatus.NOT_READY, null), List.of(), List.of());
		assertThat(fixed.dates()).isEqualTo(NoticeDates.UNKNOWN);
		// JSON에 새 칸이 없는 옛 포트 값도 읽힌다
		var node = (tools.jackson.databind.node.ObjectNode) json.valueToTree(fixed);
		node.remove("dates");
		((tools.jackson.databind.node.ObjectNode) node.get("eligibilityRules").get(0)).remove(List.of("comparison", "requiredValue",
			"resultSchemaVersion", "processorVersion"));
		var read = json.treeToValue(node, FixedInput.class);
		assertThat(read.dates()).isEqualTo(NoticeDates.UNKNOWN);
		assertThat(read.eligibilityRules().getFirst().comparison()).isNull();
	}

	@Test
	void 비교_칸은_원문_JSON_그대로_싣고_날짜는_판정_기준일을_고른다() {
		var comparison = json.readTree("{\"subject\":\"PERFORMANCE\",\"operator\":\"GTE\",\"unit\":\"COUNT\",\"referenceTime\":\"LAST_3_YEARS\",\"newField\":1}");
		var withComparison = new EligibilityRule(rule, null, "CONDITION", null, true, "최근 3년 실적 2건 이상", "PARTICIPATING_COMPANY",
			comparison, json.readTree("2"), "postprocess/v2", "profile-v4.2");
		var dates = new NoticeDates(Instant.parse("2026-11-09T06:47:00Z"), Instant.parse("2026-10-27T10:34:00Z"), null,
			Instant.parse("2026-11-20T01:00:00Z"));
		var read = json.readValue(json.writeValueAsString(input(List.of(withComparison), dates)), FixedInput.class);
		var stored = read.eligibilityRules().getFirst();
		assertThat(stored.comparison()).isEqualTo(comparison);
		assertThat(stored.comparison().path("newField").asInt()).as("모르는 칸도 원문 그대로").isEqualTo(1);
		assertThat(stored.requiredValue().asInt()).isEqualTo(2);
		assertThat(stored.resultSchemaVersion()).isEqualTo("postprocess/v2");
		assertThat(stored.processorVersion()).isEqualTo("profile-v4.2");
		assertThat(read.dates()).isEqualTo(dates);
		assertThat(dates.noticeDateBasis()).as("공고일 기준은 최초 게시일").isEqualTo(Instant.parse("2026-10-27T10:34:00Z"));
		assertThat(dates.eligibilityDeadline()).as("등록 마감이 없으면 입찰 마감").isEqualTo(Instant.parse("2026-11-20T01:00:00Z"));
		assertThat(new NoticeDates(null, null, Instant.parse("2026-11-18T01:00:00Z"), Instant.parse("2026-11-20T01:00:00Z")).eligibilityDeadline())
			.isEqualTo(Instant.parse("2026-11-18T01:00:00Z"));
	}

	@Test
	void 형식이_어긋난_값은_받지_않는다() {
		assertThatThrownBy(() -> new EligibilityRule(rule, null, "CONDITION", null, true, "x", "PARTICIPATING_COMPANY",
			json.readTree("[1]"), null, null, null)).hasMessageContaining("comparison");
		assertThat(new EligibilityRule(rule, null, "CONDITION", null, true, "x", "PARTICIPATING_COMPANY",
			json.readTree("null"), json.readTree("null"), null, null).comparison()).as("JSON null은 칸 없음").isNull();
		assertThatThrownBy(() -> new NoticeDates(Instant.parse("2026-10-27T00:00:00Z"), Instant.parse("2026-11-09T00:00:00Z"), null, null))
			.hasMessageContaining("originalNoticePublishedAt");
	}
}
