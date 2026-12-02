package a509.sai42.company.profile.collect;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.PublicDataCutoff;

/**
 * 이름으로만 찾을 수 있는 출처(국민연금·KIPRIS)의 기업명 대조. 가입 시 상호와 금융위·나라장터 기업명 관측을 후보 이름으로 쓴다.
 */
@Component
public class CompanyNames {

	private static final Pattern CORPORATE_FORM = Pattern.compile("주식회사|유한책임회사|유한회사");
	private static final Pattern PARENTHESIZED = Pattern.compile("\\([^)]*\\)");
	private static final Pattern SPACES = Pattern.compile("\\s+");

	private final NamedParameterJdbcTemplate jdbc;

	public CompanyNames(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 기업의 이름들. 비교용 이름 → 검색어(같은 비교용 이름은 처음 것 하나).
	 */
	public Map<String, String> of(UUID companyId) {
		List<String> raw = new ArrayList<>(jdbc.queryForList("""
			SELECT company_name_cache FROM companies WHERE id = :companyId AND company_name_cache IS NOT NULL
			""", new MapSqlParameterSource("companyId", companyId), String.class));
		raw.addAll(jdbc.queryForList("""
			SELECT DISTINCT value_json #>> '{}' FROM source_observations
			WHERE company_id = :companyId AND field_code = :field AND value_status = 'PRESENT' AND %s
			""".formatted(PublicDataCutoff.observationAfter("source_observations")), new MapSqlParameterSource("companyId", companyId).addValue("field", ProfileFields.COMPANY_NAME),
			String.class));
		Map<String, String> names = new LinkedHashMap<>();
		raw.forEach(name -> {
			String term = searchTerm(name);
			if (!term.isEmpty()) {
				names.putIfAbsent(normalize(name), term);
			}
		});
		return names;
	}

	/**
	 * 비교용 이름: 전각 → 반각(NFKC), 회사 형태(주식회사·(주)·㈜ 등)와 괄호 안 병기 제거, 공백 제거, 소문자.
	 * 예: "（주）이언컨설팅그룹" → "이언컨설팅그룹", "주식회사 아이택트(iTACT)" → "아이택트".
	 */
	public static String normalize(String name) {
		return searchTerm(name).toLowerCase(Locale.ROOT);
	}

	/**
	 * 검색어: 비교용 이름과 같되 대소문자는 그대로 둔다. 원천 검색은 이름 일부 일치다.
	 */
	public static String searchTerm(String name) {
		if (name == null) {
			return "";
		}
		String text = Normalizer.normalize(name, Normalizer.Form.NFKC);
		text = CORPORATE_FORM.matcher(text).replaceAll("");
		text = PARENTHESIZED.matcher(text).replaceAll("");
		return SPACES.matcher(text).replaceAll("");
	}
}
