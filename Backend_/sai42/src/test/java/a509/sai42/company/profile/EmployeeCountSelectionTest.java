package a509.sai42.company.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

import a509.sai42.company.profile.EmployeeCountSelection.Dated;
import a509.sai42.company.profile.EmployeeCountSelection.Option;
import a509.sai42.company.profile.EmployeeCountSelection.Source;

/**
 * 직원 수 대표값 규칙: 출처별 "지금 숫자가 처음 나온 날" 중 가장 늦은 값, 같은 날이면 회원 → 국민연금 → 나라장터.
 */
class EmployeeCountSelectionTest {

	@Test
	void 처음_나온_날이_가장_늦은_값을_고른다() {
		Option member = new Option(Source.MEMBER, 35, LocalDate.of(2026, 10, 15));
		Option nps = new Option(Source.NPS, 30, LocalDate.of(2026, 9, 30));
		Option g2b = new Option(Source.G2B, 33, LocalDate.of(2026, 8, 1));

		assertThat(EmployeeCountSelection.select(List.of(g2b, nps, member))).contains(member);
		// 국민연금 숫자가 실제로 바뀌면(11월 자료 32명) 바뀐 첫날이 최신이라 국민연금
		Option changed = new Option(Source.NPS, 32, LocalDate.of(2026, 11, 30));
		assertThat(EmployeeCountSelection.select(List.of(g2b, changed, member))).contains(changed);
	}

	@Test
	void 같은_날이면_회원_국민연금_나라장터_순이다() {
		LocalDate day = LocalDate.of(2026, 9, 30);
		Option member = new Option(Source.MEMBER, 35, day);
		Option nps = new Option(Source.NPS, 30, day);
		Option g2b = new Option(Source.G2B, 33, day);

		assertThat(EmployeeCountSelection.select(List.of(g2b, nps, member))).contains(member);
		assertThat(EmployeeCountSelection.select(List.of(g2b, nps))).contains(nps);
		assertThat(EmployeeCountSelection.select(List.of(g2b))).contains(g2b);
		assertThat(EmployeeCountSelection.select(List.of())).isEmpty();
	}

	@Test
	void 같은_숫자가_이어지면_처음_나온_날을_유지한다() {
		// 나라장터를 90일마다 다시 받아도 33명 그대로면(다른 항목만 바뀌어 변경일이 새로워도) 33명이 처음 나온 날
		assertThat(EmployeeCountSelection.since(List.of(
			new Dated(33, LocalDate.of(2026, 11, 1)),
			new Dated(33, LocalDate.of(2026, 8, 1)),
			new Dated(28, LocalDate.of(2026, 5, 1))))).isEqualTo(LocalDate.of(2026, 8, 1));
		// 숫자가 바뀌면 바뀐 쪽부터 다시 센다
		assertThat(EmployeeCountSelection.since(List.of(
			new Dated(32, LocalDate.of(2026, 11, 30)),
			new Dated(30, LocalDate.of(2026, 10, 31)),
			new Dated(30, LocalDate.of(2026, 9, 30))))).isEqualTo(LocalDate.of(2026, 11, 30));
		assertThat(EmployeeCountSelection.since(List.of())).isNull();
	}

	@Test
	void 숫자가_바뀐_것을_본_적이_있는지_확인한다() {
		// 관측 1건·같은 숫자만 반복이면 그 날짜가 숫자가 나온 날이라는 근거가 없다
		assertThat(EmployeeCountSelection.changeSeen(List.of(new Dated(65, LocalDate.of(2026, 10, 26))))).isFalse();
		assertThat(EmployeeCountSelection.changeSeen(List.of(
			new Dated(65, LocalDate.of(2026, 11, 1)),
			new Dated(65, LocalDate.of(2026, 10, 26))))).isFalse();
		assertThat(EmployeeCountSelection.changeSeen(List.of())).isFalse();
		assertThat(EmployeeCountSelection.changeSeen(List.of(
			new Dated(65, LocalDate.of(2026, 10, 26)),
			new Dated(60, LocalDate.of(2026, 8, 1))))).isTrue();
	}

	@Test
	void 날짜_근거가_없는_값은_가장_오래된_것으로_비교한다() {
		// 나라장터 첫 관측(10-26, 변경일 미확인)은 국민연금 9월 자료(9/30)보다 날짜가 늦어도 뒤로 간다
		Option g2b = new Option(Source.G2B, 65, LocalDate.of(2026, 10, 26), false);
		Option nps = new Option(Source.NPS, 51, LocalDate.of(2026, 9, 30));
		Option member = new Option(Source.MEMBER, 40, LocalDate.of(2025, 1, 1));

		assertThat(EmployeeCountSelection.select(List.of(g2b, nps))).contains(nps);
		assertThat(EmployeeCountSelection.select(List.of(g2b, member))).contains(member);
		// 비교할 다른 값이 없으면 그대로 고른다
		assertThat(EmployeeCountSelection.select(List.of(g2b))).contains(g2b);
	}
}
