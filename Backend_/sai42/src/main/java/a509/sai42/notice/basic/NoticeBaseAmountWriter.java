package a509.sai42.notice.basic;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.common.entity.IdGenerator;
import tools.jackson.databind.json.JsonMapper;

/**
 * 기초금액 조건 조회({@code getBidPblancListInfoServcBsisAmount}) 결과를 017 {@code notice_base_amount}에 저장한다(2026-11-05).
 * 호출은 {@link NoticeRestrictionWriter}가 같은 TX에서 한다(DRAFT 쓰기·확정 버전 채우기 규칙도 그쪽을 따른다).
 *
 * <ul>
 *   <li>입찰 분류 번호({@code bidClsfcNo})마다 1행, {@code canonical_item_id = base_amount/{bidClsfcNo}}(없으면 순서).</li>
 *   <li>기초금액 {@code bssamt}: 원문은 {@code base_amount_raw}, 숫자로 읽히면 {@code base_amount}. 공개 시각 {@code bssamtOpenDt}.</li>
 *   <li>예비가격 범위 {@code rsrvtnPrceRngBgnRate}·{@code EndRate}(예: -3·+3, % 단위 원문 값), 평가기준금액 {@code evlBssAmt},
 *       A값 {@code usefulAmt}. 원천의 0은 그대로 0으로 둔다(해당 없음인지 0원인지 원천이 구분하지 않음 — 응답에는 내보내지 않는다).</li>
 *   <li>보험료·기준율·안전관리비 등 부속 금액은 값이 있는 원천 필드만 원문 문자열로 {@code *_json}에 둔다.</li>
 *   <li>통화는 원천이 주지 않아 NULL(025와 같은 정책 — KRW로 채우지 않음).</li>
 * </ul>
 */
@Component
public class NoticeBaseAmountWriter {

	public static final String OPERATION = "getBidPblancListInfoServcBsisAmount";
	private static final List<String> INSURANCE = List.of("mrfnHealthInsrprm", "npnInsrprm", "odsnLngtrmrcprInsrprm",
		"rtrfundNon");
	private static final List<String> STANDARD_RATES = List.of("etcGnrlexpnsBssRate", "gnrlMngcstBssRate", "prftBssRate",
		"lbrcstBssRate", "dfcltydgrCfcnt");
	private static final List<String> SAFETY = List.of("sftyMngcst", "sftyChckMngcst", "envCnsrvcst",
		"scontrctPayprcePayGrntyFee");

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;

	public NoticeBaseAmountWriter(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	/** 같은 키는 값만 갱신하고 이번 조회에 없는 키는 지운다. 호출자가 DRAFT·TX를 보장한다. @return 저장한 행 수 */
	int write(UUID revisionId, List<Map<String, String>> items) {
		Set<String> kept = new LinkedHashSet<>();
		int order = 0;
		for (Map<String, String> item : items) {
			String classification = blankToNull(item.get("bidClsfcNo"));
			String itemId = "base_amount/" + (classification == null ? "order-" + order : classification);
			order++;
			if (!kept.add(itemId)) {
				continue; // 같은 분류 번호가 두 번 오면 첫 행만(원천 중복)
			}
			String raw = blankToNull(item.get("bssamt"));
			Instant opened = NoticeBasicDataWriter.parseG2bDateTime(blankToEmpty(item.get("bssamtOpenDt"))).orElse(null);
			jdbc.update("""
				INSERT INTO notice_base_amount (id, opportunity_revision_id, bid_classification_no, base_amount, base_amount_raw,
				    opened_at, evaluation_base_amount, available_amount, reserve_rate_min, reserve_rate_max, currency,
				    insurance_json, standard_rates_json, safety_cost_json, canonical_item_id)
				VALUES (:id, :rev, :classification, :amount, :raw, :opened, :evaluation, :available, :rateMin, :rateMax, NULL,
				        CAST(:insurance AS jsonb), CAST(:rates AS jsonb), CAST(:safety AS jsonb), :itemId)
				ON CONFLICT (opportunity_revision_id, canonical_item_id) DO UPDATE SET
				    bid_classification_no = EXCLUDED.bid_classification_no, base_amount = EXCLUDED.base_amount,
				    base_amount_raw = EXCLUDED.base_amount_raw, opened_at = EXCLUDED.opened_at,
				    evaluation_base_amount = EXCLUDED.evaluation_base_amount, available_amount = EXCLUDED.available_amount,
				    reserve_rate_min = EXCLUDED.reserve_rate_min, reserve_rate_max = EXCLUDED.reserve_rate_max,
				    insurance_json = EXCLUDED.insurance_json, standard_rates_json = EXCLUDED.standard_rates_json,
				    safety_cost_json = EXCLUDED.safety_cost_json
				""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("rev", revisionId)
				.addValue("classification", classification).addValue("amount", nonNegative(raw)).addValue("raw", raw)
				.addValue("opened", opened == null ? null : Timestamp.from(opened))
				.addValue("evaluation", nonNegative(item.get("evlBssAmt")))
				.addValue("available", nonNegative(item.get("usefulAmt")))
				.addValue("rateMin", rates(item)[0]).addValue("rateMax", rates(item)[1])
				.addValue("insurance", json(item, INSURANCE)).addValue("rates", json(item, STANDARD_RATES))
				.addValue("safety", json(item, SAFETY)).addValue("itemId", itemId));
		}
		jdbc.update("DELETE FROM notice_base_amount WHERE opportunity_revision_id = :rev"
				+ " AND NOT (canonical_item_id = ANY (CAST(:kept AS text[])))",
			new MapSqlParameterSource("rev", revisionId).addValue("kept", kept.toArray(String[]::new)));
		return kept.size();
	}

	boolean exists(UUID revisionId) {
		return Boolean.TRUE.equals(jdbc.queryForObject(
			"SELECT EXISTS (SELECT 1 FROM notice_base_amount WHERE opportunity_revision_id = :rev)",
			new MapSqlParameterSource("rev", revisionId), Boolean.class));
	}

	/** [min, max]. 둘 다 읽히고 min > max면(원천 순서 뒤바뀜) 둘 다 null로 둔다(CHECK 위반 방지, 원문은 응답 raw로 확인). */
	private static BigDecimal[] rates(Map<String, String> item) {
		BigDecimal min = number(item.get("rsrvtnPrceRngBgnRate"));
		BigDecimal max = number(item.get("rsrvtnPrceRngEndRate"));
		if (min != null && max != null && min.compareTo(max) > 0) {
			return new BigDecimal[] {null, null};
		}
		return new BigDecimal[] {min, max};
	}

	private String json(Map<String, String> item, List<String> fields) {
		Map<String, String> values = new LinkedHashMap<>();
		for (String field : fields) {
			String value = blankToNull(item.get(field));
			if (value != null) {
				values.put(field, value);
			}
		}
		return values.isEmpty() ? null : jsonMapper.writeValueAsString(values);
	}

	private static BigDecimal nonNegative(String raw) {
		BigDecimal value = number(raw);
		return value == null || value.signum() < 0 ? null : value;
	}

	static BigDecimal number(String raw) {
		String text = blankToNull(raw);
		if (text == null) {
			return null;
		}
		try {
			return new BigDecimal(text.replace(",", ""));
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private static String blankToNull(String value) {
		return value == null || value.isBlank() ? null : value.strip();
	}

	private static String blankToEmpty(String value) {
		return value == null ? "" : value.strip();
	}
}
