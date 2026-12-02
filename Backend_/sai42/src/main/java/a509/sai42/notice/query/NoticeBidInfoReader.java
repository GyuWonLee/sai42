package a509.sai42.notice.query;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

import a509.sai42.notice.attachment.NoticeAttachmentInventory;

/**
 * 상세 7.2 {@code bidInfo} — 공고 게시일과 계약·낙찰·입찰 방법을 나라장터 원천 값 그대로 보여 준다(FE 11-10 요청 8·9번).
 *
 * <ul>
 *   <li>출처: 그 버전이 봉인한 목록 항목 원문(041, 해시 대조). {@link NoticeJointContractReader}와 같은 방식이고, canonical·분석 입력에는
 *       넣지 않으므로 재분석과 무관하다.</li>
 *   <li>{@code publishedAt}: 원천 {@code bidNtceDt}(입찰공고일시)를 서울 시각으로 읽은 시각. 형식이 맞지 않으면 null이고 원문은
 *       {@code publishedAtRaw}에 그대로 둔다. 003 {@code notice_published_at}은 원천 매핑이 확정되지 않아 비어 있으므로 쓰지 않는다.</li>
 *   <li>방법 이름은 원천 문자열 그대로(정규화·코드 변환 없음): 계약 방법 {@code cntrctCnclsMthdNm}, 낙찰자 결정 방법
 *       {@code sucsfbidMthdNm}, 입찰 방식 {@code bidMethdNm}. 빈 문자열·없는 필드는 null.</li>
 *   <li>원문이 없으면(보관 기한 지남 등) {@code available: false}만 준다.</li>
 * </ul>
 */
@Component
public class NoticeBidInfoReader {

	private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
	private static final List<DateTimeFormatter> FORMATS = List.of(
		DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"), DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));

	private final NoticeAttachmentInventory inventory;

	public NoticeBidInfoReader(NoticeAttachmentInventory inventory) {
		this.inventory = inventory;
	}

	public Map<String, Object> read(UUID revisionId) {
		Optional<NoticeAttachmentInventory.SourceItem> source = inventory.listItem(revisionId);
		if (source.isEmpty()) {
			Map<String, Object> none = new LinkedHashMap<>();
			none.put("available", false);
			return none;
		}
		return from(source.get().item());
	}

	/** 목록 항목 원문 → bidInfo. */
	static Map<String, Object> from(Map<String, Object> item) {
		Map<String, Object> info = new LinkedHashMap<>();
		String published = text(item, "bidNtceDt");
		info.put("available", true);
		info.put("publishedAt", seoulInstant(published));
		info.put("publishedAtRaw", published);
		info.put("contractMethodName", text(item, "cntrctCnclsMthdNm"));
		info.put("awardMethodName", text(item, "sucsfbidMthdNm"));
		info.put("bidMethodName", text(item, "bidMethdNm"));
		return info;
	}

	public static Instant seoulInstant(String raw) {
		if (raw == null) {
			return null;
		}
		for (DateTimeFormatter format : FORMATS) {
			try {
				return LocalDateTime.parse(raw.trim(), format).atZone(SEOUL).toInstant();
			} catch (DateTimeParseException ignored) {
				// 다음 형식
			}
		}
		return null;
	}

	private static String text(Map<String, Object> item, String key) {
		return item.get(key) instanceof String value && !value.isBlank() ? value : null;
	}
}
