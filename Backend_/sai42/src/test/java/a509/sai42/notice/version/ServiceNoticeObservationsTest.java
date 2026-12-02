package a509.sai42.notice.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;
import tools.jackson.databind.json.JsonMapper;

class ServiceNoticeObservationsTest {

	private static final JsonMapper MAPPER = JsonMapper.builder().build();

	@Test
	void 공고번호를_식별_키와_표시_공고번호로_쓰고_차수는_원문_그대로_둔다() {
		ObservedServiceNotice observed = ObservedServiceNotice.from(item("R26BK01779921", "000", "제목"));

		NoticeIdentity identity = observed.identity();
		assertThat(identity.sourceSystem()).isEqualTo("G2B");
		assertThat(identity.sourceRecordKey()).isEqualTo("R26BK01779921");
		assertThat(identity.noticeNo()).isEqualTo("R26BK01779921");
		assertThat(identity.sourceUnitKey()).isEmpty();
		assertThat(identity.opportunityKind()).isEqualTo(NoticeIdentity.OpportunityKind.PROCUREMENT);
		assertThat(identity.unitType()).isEqualTo(NoticeIdentity.UnitType.ANNOUNCEMENT);
		assertThat(observed.sourceNoticeOrder()).isEqualTo("000");
	}

	@Test
	void 공고번호나_차수가_없거나_앞뒤_공백이_있으면_다듬지_않고_거절한다() {
		for (String[] values : new String[][] {{null, "000"}, {"", "000"}, {"R26BK01779921", null},
				{"R26BK01779921", " "}, {" R26BK01779921", "000"}, {"R26BK01779921", "000 "}}) {
			assertThatThrownBy(() -> ObservedServiceNotice.from(item(values[0], values[1], "제목")))
					.isInstanceOf(ObservedServiceNotice.InvalidSourceNoticeException.class);
		}
	}

	@Test
	void ANNOUNCEMENT는_단위_키가_빈_문자열이어야_한다() {
		assertThatThrownBy(() -> new NoticeIdentity("G2B", "R1", "U1", NoticeIdentity.OpportunityKind.PROCUREMENT,
				NoticeIdentity.UnitType.ANNOUNCEMENT, "R1")).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 한_응답의_같은_공고_같은_차수_같은_내용은_한_건으로_합친다() {
		var observations = ServiceNoticeObservations.of(List.of(
				item("R1", "000", "제목"), item("R1", "000", "제목"), item("R1", "001", "제목"), item("R2", "000", "다른")));

		assertThat(observations.unique()).extracting(o -> o.identity().sourceRecordKey() + "/" + o.sourceNoticeOrder())
				.containsExactly("R1/000", "R1/001", "R2/000");
		assertThat(observations.conflicts()).isEmpty();
		assertThat(observations.rejected()).isEmpty();
	}

	@Test
	void 같은_공고_같은_차수인데_내용이_다르면_고르지_않고_충돌로_돌려준다() {
		var observations = ServiceNoticeObservations.of(List.of(
				item("R1", "000", "제목A"), item("R1", "000", "제목B"), item("R2", "000", "제목")));

		assertThat(observations.unique()).extracting(o -> o.identity().sourceRecordKey()).containsExactly("R2");
		assertThat(observations.conflicts()).hasSize(1);
		assertThat(observations.conflicts().getFirst()).extracting(o -> o.item().bidNtceNm())
				.containsExactly("제목A", "제목B");
	}

	@Test
	void 식별_키를_읽을_수_없는_항목은_위치와_사유를_남긴다() {
		var observations = ServiceNoticeObservations.of(List.of(item("R1", "000", "제목"), item("", "000", "제목")));

		assertThat(observations.unique()).hasSize(1);
		assertThat(observations.rejected()).singleElement()
				.satisfies(r -> assertThat(r.index()).isEqualTo(1))
				.satisfies(r -> assertThat(r.reason()).contains("bidNtceNo"));
	}

	@Test
	void 차수_분류는_원문_문자열로_비교하고_정렬하지_않는다() {
		assertThat(NoticeOrderClassifier.classify("000", false, Set.of())).isEqualTo(NoticeOrderClassifier.Kind.NEW_NOTICE);
		assertThat(NoticeOrderClassifier.classify("001", true, Set.of("000")))
				.isEqualTo(NoticeOrderClassifier.Kind.NEW_ORDER);
		assertThat(NoticeOrderClassifier.classify("000", true, Set.of("000", "001")))
				.isEqualTo(NoticeOrderClassifier.Kind.KNOWN_ORDER);
		// "0"과 "000"은 다른 차수 문자열이다(숫자로 바꾸지 않음).
		assertThat(NoticeOrderClassifier.classify("0", true, Set.of("000")))
				.isEqualTo(NoticeOrderClassifier.Kind.NEW_ORDER);
		assertThatThrownBy(() -> NoticeOrderClassifier.classify("000", false, Set.of("000")))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 거절_중복_정리_충돌_뒤에도_응답_안_원래_위치를_보존한다() {
		var observations = ServiceNoticeObservations.of(List.of(
			item(" R0", "000", "거절"),       // 0: 앞뒤 공백 → 거절
			item("RA", "000", "A"),           // 1
			item("RB", "000", "B"),           // 2
			item("RA", "000", "A"),           // 3: 1과 같은 내용 → 합침
			item("RC", "000", "C1"),          // 4: 같은 키 다른 내용 → 충돌
			item("RC", "000", "C2"),          // 5
			item("RD", "001", "D")));         // 6

		assertThat(observations.located()).extracting(l -> l.notice().identity().noticeNo(),
			ServiceNoticeObservations.LocatedNotice::itemIndexes)
			.containsExactly(tuple("RA", List.of(1, 3)), tuple("RB", List.of(2)), tuple("RD", List.of(6)));
		assertThat(observations.located()).extracting(ServiceNoticeObservations.LocatedNotice::itemIndex)
			.containsExactly(1, 2, 6);
		// 기존 unique()와 같은 순서·같은 관측이다
		assertThat(observations.located()).extracting(ServiceNoticeObservations.LocatedNotice::notice)
			.containsExactlyElementsOf(observations.unique());
		assertThat(observations.locatedConflicts()).hasSize(1);
		assertThat(observations.locatedConflicts().getFirst())
			.extracting(ServiceNoticeObservations.LocatedNotice::itemIndex).containsExactly(4, 5);
		assertThat(observations.rejected()).extracting(ServiceNoticeObservations.Rejected::index).containsExactly(0);
	}

	@Test
	void 실호출_고정_자료의_항목_위치는_응답_items_순서와_같다() throws Exception {
		List<ServiceNoticeItem> items;
		try (var in = getClass().getResourceAsStream("/procurement/notice/service-notice-list-multiple.json")) {
			var root = MAPPER.readTree(in);
			items = new java.util.ArrayList<>();
			for (var node : root.at("/response/body/items")) {
				items.add(MAPPER.convertValue(node, ServiceNoticeItem.class));
			}
		}

		var located = ServiceNoticeObservations.of(items).located();

		assertThat(located).hasSize(items.size());
		for (int i = 0; i < located.size(); i++) {
			assertThat(located.get(i).itemIndex()).isEqualTo(i);
			assertThat(located.get(i).notice().item()).isEqualTo(items.get(i));
		}
	}

	@Test
	void 위치가_없거나_음수인_관측은_만들지_않는다() {
		ObservedServiceNotice notice = ObservedServiceNotice.from(item("R1", "000", "제목"));
		assertThatThrownBy(() -> new ServiceNoticeObservations.LocatedNotice(notice, List.of()))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new ServiceNoticeObservations.LocatedNotice(notice, List.of(-1)))
			.isInstanceOf(IllegalArgumentException.class);
	}

	private static ServiceNoticeItem item(String no, String ord, String title) {
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("bidNtceNo", no);
		fields.put("bidNtceOrd", ord);
		fields.put("bidNtceNm", title);
		return MAPPER.convertValue(fields, ServiceNoticeItem.class);
	}
}
