package a509.sai42.company.profile;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * 직원 수(employeeCount) 대표값 규칙. 회원 입력·국민연금 가입자 수·나라장터 직원 수 중
 * "지금 숫자가 그 출처에서 처음 나온 날"이 가장 늦은 값을 고른다(일 단위). 같은 날이면 회원 → 국민연금 → 나라장터.
 * 같은 숫자로 다시 조회되거나 다른 항목만 바뀌어도 날짜가 밀리지 않고, 숫자가 실제로 바뀌면 바뀐 첫날이 최신이 된다.
 * 나라장터 날짜(업체 정보 변경일)는 숫자가 바뀐 것을 본 적이 있을 때만 비교에 쓴다. 같은 숫자만
 * 봤다면 그 날짜는 다른 항목의 변경일일 수 있어 "모름"으로 두고 가장 오래된 것으로 비교한다({@link Option#dateKnown()}).
 * DB 없이 동작한다(이력은 호출자가 넘긴다).
 */
final class EmployeeCountSelection {

	private EmployeeCountSelection() {
	}

	/**
	 * 출처. 선언 순서가 같은 날의 우선순위다.
	 */
	enum Source {
		MEMBER("SELF_REPORTED"),
		NPS("NPS_SUBSCRIBER"),
		G2B("G2B_REGISTERED");

		private final String basis;

		Source(String basis) {
			this.basis = basis;
		}

		/**
		 * employeeCount 값의 basis.
		 */
		String basis() {
			return basis;
		}
	}

	/**
	 * @param since     지금 숫자가 이 출처에서 처음 나온 날(저장 기준일로도 쓴다)
	 * @param dateKnown since가 숫자가 나온 날이라는 근거가 있으면 true. false면 비교에서 가장 오래된 것으로 본다
	 */
	record Option(Source source, long count, LocalDate since, boolean dateKnown) {

		Option(Source source, long count, LocalDate since) {
			this(source, count, since, true);
		}

		private LocalDate comparedDate() {
			return dateKnown ? since : LocalDate.MIN;
		}
	}

	/**
	 * 출처 이력의 한 점(최신부터 넘긴다).
	 */
	record Dated(long count, LocalDate date) {
	}

	static Optional<Option> select(List<Option> options) {
		return options.stream().max(Comparator.comparing(Option::comparedDate)
			.thenComparing(Option::source, Comparator.reverseOrder()));
	}

	/**
	 * 출처 이력으로 비교 후보를 만든다. 이력이 비면 없음. 나라장터는 숫자가 바뀐 것을 본 적이 없으면 날짜 근거 없음이다.
	 */
	static Optional<Option> option(Source source, long count, List<Dated> newestFirst) {
		LocalDate since = since(newestFirst);
		return since == null ? Optional.empty()
			: Optional.of(new Option(source, count, since, source != Source.G2B || changeSeen(newestFirst)));
	}

	/**
	 * 이력에 서로 다른 숫자가 있으면 true(숫자가 바뀐 것을 본 적 있음).
	 */
	static boolean changeSeen(List<Dated> newestFirst) {
		return newestFirst.stream().map(Dated::count).distinct().count() > 1;
	}

	/**
	 * 최신부터 정렬된 이력에서 맨 앞 값과 같은 숫자가 이어진 구간의 가장 이른 날짜. 이력이 비면 null.
	 */
	static LocalDate since(List<Dated> newestFirst) {
		if (newestFirst.isEmpty()) {
			return null;
		}
		long current = newestFirst.getFirst().count();
		LocalDate earliest = newestFirst.getFirst().date();
		for (Dated point : newestFirst) {
			if (point.count() != current) {
				break;
			}
			if (point.date().isBefore(earliest)) {
				earliest = point.date();
			}
		}
		return earliest;
	}
}
