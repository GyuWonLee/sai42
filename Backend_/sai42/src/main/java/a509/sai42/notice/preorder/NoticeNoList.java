package a509.sai42.notice.preorder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 원천 {@code bidNtceNoList}(사전규격·발주계획이 이어진 본공고 번호 목록) 해석.
 *
 * <p>2026-11-06 실호출 확인 형식(쉼표 구분, 공백 없음):</p>
 * <ul>
 *   <li>사전규격: 공고번호만 — {@code R26BK01777939,R26BK01759892} (10/1~7 등록 1,134건·1,466칸 전부)</li>
 *   <li>발주계획: 공고번호 + 차수 3자리를 붙여서 — {@code R26BK01813378000} (09~10월 142건·145칸 전부, 차수 000·001)</li>
 * </ul>
 * <p>표준 공고번호 모양({@code R##XX########}) 뒤 3자리 숫자는 차수로 떼어 낸다. 하이픈 차수({@code -000})도 받는다. 그 밖의 모양은
 * 해석 실패로 남기고 추정해서 고치지 않는다(NTC-009: 연결 기준이 불명확하면 자동 연결하지 않음).</p>
 */
final class NoticeNoList {

	private static final Pattern SEPARATOR = Pattern.compile("[,;\\s]+");
	/** 표준 공고번호(예: R26BK01777939) + 선택적 차수 3자리(붙여 쓰거나 하이픈). */
	private static final Pattern STANDARD = Pattern.compile("^(R\\d{2}[A-Z]{2}\\d{8})(?:-?(\\d{3}))?$");

	private NoticeNoList() {
	}

	static List<Entry> parse(String raw) {
		List<Entry> entries = new ArrayList<>();
		if (raw == null || raw.isBlank()) {
			return entries;
		}
		int index = 0;
		for (String token : SEPARATOR.split(raw.strip())) {
			if (token.isEmpty()) {
				continue;
			}
			Matcher m = STANDARD.matcher(token.toUpperCase(Locale.ROOT));
			entries.add(m.matches() ? new Entry(index++, token, m.group(1), m.group(2))
				: new Entry(index++, token, null, null));
		}
		return entries;
	}

	/**
	 * @param index       목록 안 위치(0부터)
	 * @param token       원천 칸 그대로
	 * @param noticeNo    해석한 공고번호. 모양이 맞지 않으면 null
	 * @param noticeOrder 원천이 함께 준 차수(예: "000"). 없으면 null. 연결은 공고(002) 단위라 차수는 근거로만 남긴다
	 */
	record Entry(int index, String token, String noticeNo, String noticeOrder) {

		boolean parsed() {
			return noticeNo != null;
		}
	}
}
