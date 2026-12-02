package a509.sai42.notice.query;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

import a509.sai42.notice.attachment.NoticeAttachmentInventory;

/**
 * 상세 7.2 {@code jointContract} — 공동수급 원천 값을 그대로 보여 준다(NTC-003, BE3 11-06: 원천 코드·명칭 보존 노출부터).
 *
 * <ul>
 *   <li>출처: 그 버전이 봉인한 목록 항목 원문(041, 해시 대조). canonical·분석 입력에는 넣지 않으므로 재분석과 무관하다.</li>
 *   <li>값은 원천 문자열 그대로(정규화·코드 변환 없음, 027 값 목록 미정). 빈 문자열·없는 필드는 null.
 *       다만 공동수급 방식 이름 맨 앞의 "(없음)"(코드가 빈 공고에 원천이 붙여 오는 표기, 예: "(없음)공동수급불허")은 화면에 그대로
 *       붙어 보이므로 떼고 준다. 코드 값은 원천 그대로다.</li>
 *   <li>원문이 없으면(보관 기한 지남 등) {@code available: false}만 준다. 단독 참여 판정·공동수급 허용 안내 같은 구조화 조건은
 *       canonical v3 합의 뒤 별도.</li>
 * </ul>
 */
@Component
public class NoticeJointContractReader {

	private final NoticeAttachmentInventory inventory;

	public NoticeJointContractReader(NoticeAttachmentInventory inventory) {
		this.inventory = inventory;
	}

	public Map<String, Object> read(UUID revisionId) {
		Optional<NoticeAttachmentInventory.SourceItem> source = inventory.listItem(revisionId);
		Map<String, Object> joint = new LinkedHashMap<>();
		if (source.isEmpty()) {
			joint.put("available", false);
			return joint;
		}
		Map<String, Object> item = source.get().item();
		joint.put("available", true);
		joint.put("methodCode", text(item, "cmmnSpldmdMethdCd"));
		joint.put("methodName", methodName(text(item, "cmmnSpldmdMethdNm")));
		joint.put("agreementCloseAt", text(item, "cmmnSpldmdAgrmntClseDt"));
		joint.put("agreementReceiptMethod", text(item, "cmmnSpldmdAgrmntRcptdocMethd"));
		joint.put("memberCount", text(item, "cmmnSpldmdCnum"));
		joint.put("memberRegionLimited", text(item, "cmmnSpldmdCorpRgnLmtYn"));
		List<String> regions = new ArrayList<>();
		for (String key : List.of("jntcontrctDutyRgnNm1", "jntcontrctDutyRgnNm2", "jntcontrctDutyRgnNm3")) {
			String region = text(item, key);
			if (region != null) {
				regions.add(region);
			}
		}
		joint.put("dutyRegions", regions);
		joint.put("regionDutyRate", text(item, "rgnDutyJntcontrctRt"));
		return joint;
	}

	/** 맨 앞 "(없음)"만 뗀다. 떼고 남는 글이 없으면 원래 값을 준다. */
	static String methodName(String value) {
		if (value == null) {
			return null;
		}
		String trimmed = value.strip();
		if (!trimmed.startsWith("(없음)")) {
			return value;
		}
		String rest = trimmed.substring("(없음)".length()).strip();
		return rest.isEmpty() ? value : rest;
	}

	private static String text(Map<String, Object> item, String key) {
		return item.get(key) instanceof String value && !value.isBlank() ? value : null;
	}
}
