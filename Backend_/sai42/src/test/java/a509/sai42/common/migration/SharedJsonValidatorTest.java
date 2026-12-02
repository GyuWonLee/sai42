package a509.sai42.common.migration;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 공통 JSON 검증 함수 계약 v3의 통과·거절 예시를 고정한다. 함수를 바꾸면 이 테스트가 계약 변경을 드러낸다.
 */
@IntegrationTest
class SharedJsonValidatorTest {

	private static final String API_CALL_ID = "0197f6a2-1c3d-7e4f-8a9b-0c1d2e3f4a5b";

	@Autowired
	JdbcTemplate jdbc;

	// fn_check_source_ref_json

	@Test
	void 출처_위치는_필수_키와_JSON_Pointer_형식을_갖추면_통과한다() {
		assertThat(sourceRef(ref("/response/body/items/0", "/ntceInsttNm", ""))).isTrue();
		// XML 원천: 반복 요소는 1건이어도 /0, 속성은 /@이름
		assertThat(sourceRef(ref("/response/body/items/item/0", "/@code", ""))).isTrue();
		// RFC 6901 이스케이프(~0 = ~, ~1 = /)
		assertThat(sourceRef(ref("/items/0", "/a~1b/c~0d", ""))).isTrue();
		// RFC 6901 빈 이름 키: "/"는 루트의 "" 키, "/a//b"는 중간에 빈 키(V202610281800_00에서 허용)
		assertThat(sourceRef(ref("/", "/", ""))).isTrue();
		assertThat(sourceRef(ref("/a//b", "/b", ""))).isTrue();
		// 선택 키와 알 수 없는 추가 키 허용
		assertThat(sourceRef(ref("/response/body/items/3", "/hmpgAdrs",
			", \"source_system\":\"G2B\", \"operation_name\":\"getPrcrmntCorpBasicInfo02\", \"page_no\":1, "
				+ "\"item_index\":3, \"note\":\"extra\""))).isTrue();
	}

	@Test
	void 출처_위치의_필수_키가_없거나_형식이_틀리면_거절한다() {
		assertThat(sourceRef("{\"schema_version\":1,\"record_locator\":\"/a\",\"source_field_path\":\"/b\"}")).isFalse();
		assertThat(sourceRef(ref("/a", "/b", "").replace(API_CALL_ID, "abc"))).isFalse();
		assertThat(sourceRef(ref("/a", "/b", "").replace("\"schema_version\":1", "\"schema_version\":2"))).isFalse();
		assertThat(sourceRef(ref("/a", "/b", "").replace("\"schema_version\":1", "\"schema_version\":\"1\""))).isFalse();
		// JSON Pointer 위반: '/'로 시작하지 않음, 잘못된 이스케이프, 빈 문자열
		assertThat(sourceRef(ref("response/body", "/b", ""))).isFalse();
		assertThat(sourceRef(ref("/a", "/b~2", ""))).isFalse();
		assertThat(sourceRef(ref("", "/b", ""))).isFalse();
		assertThat(sourceRef(ref("/a", "ntceInsttNm", ""))).isFalse();
	}

	@Test
	void 출처_위치의_선택_키도_타입과_범위를_검사한다() {
		assertThat(sourceRef(ref("/a", "/b", ", \"page_no\":0"))).isFalse();
		assertThat(sourceRef(ref("/a", "/b", ", \"page_no\":\"1\""))).isFalse();
		assertThat(sourceRef(ref("/a", "/b", ", \"page_no\":1.5"))).isFalse();
		assertThat(sourceRef(ref("/a", "/b", ", \"item_index\":-1"))).isFalse();
		assertThat(sourceRef(ref("/a", "/b", ", \"item_index\":0"))).isTrue();
		// source_system·operation_name은 존재하면 문자열이기만 하면 된다(공백 허용, 계약 v3)
		assertThat(sourceRef(ref("/a", "/b", ", \"source_system\":\" \""))).isTrue();
		assertThat(sourceRef(ref("/a", "/b", ", \"operation_name\":\"\""))).isTrue();
		assertThat(sourceRef(ref("/a", "/b", ", \"source_system\":1"))).isFalse();
	}

	@Test
	void 객체가_아닌_입력은_false_SQL_NULL은_NULL이다() {
		assertThat(sourceRef("null")).isFalse();
		assertThat(sourceRef("[]")).isFalse();
		assertThat(sourceRef("{}")).isFalse();
		assertThat(jdbc.queryForObject("SELECT fn_check_source_ref_json(NULL)", Boolean.class)).isNull();
		assertThat(jdbc.queryForObject("SELECT fn_check_raw_values_json(NULL)", Boolean.class)).isNull();
	}

	// fn_check_raw_values_json

	@Test
	void 원천_값은_해석_상태별_규칙을_따른다() {
		assertThat(rawValues("{\"schema_version\":1,\"parse_status\":\"SUCCEEDED\","
			+ "\"values\":{\"bzno\":\"1234567890\",\"empty\":\"\",\"missing\":null}}")).isTrue();
		assertThat(rawValues("{\"schema_version\":1,\"parse_status\":\"FAILED\",\"values\":{},"
			+ "\"error_code\":\"INVALID_DATE\",\"error_message\":\"opbizDt 해석 실패\",\"source_format\":\"json\"}"))
			.isTrue();
		assertThat(rawValues("{\"schema_version\":1,\"parse_status\":\"NOT_COLLECTED\",\"values\":{}}")).isTrue();

		// FAILED인데 error_code 없음·빈 문자열. 공백만 있는 값은 비어 있지 않은 문자열이라 허용(계약 v3)
		assertThat(rawValues("{\"schema_version\":1,\"parse_status\":\"FAILED\",\"values\":{}}")).isFalse();
		assertThat(rawValues("{\"schema_version\":1,\"parse_status\":\"FAILED\",\"values\":{},\"error_code\":\"\"}"))
			.isFalse();
		assertThat(rawValues("{\"schema_version\":1,\"parse_status\":\"FAILED\",\"values\":{},\"error_code\":\" \"}"))
			.isTrue();
		// 수집하지 않았는데 값이 있음
		assertThat(rawValues("{\"schema_version\":1,\"parse_status\":\"NOT_APPLICABLE\",\"values\":{\"a\":1}}"))
			.isFalse();
		// 허용되지 않은 상태·values가 객체가 아님·선택 키 타입 오류
		assertThat(rawValues("{\"schema_version\":1,\"parse_status\":\"PARSED\",\"values\":{}}")).isFalse();
		assertThat(rawValues("{\"schema_version\":1,\"parse_status\":\"SUCCEEDED\",\"values\":[]}")).isFalse();
		assertThat(rawValues("{\"schema_version\":1,\"parse_status\":\"SUCCEEDED\",\"values\":{},\"error_message\":1}"))
			.isFalse();
	}

	@Test
	void 원천_값_안의_인증키는_깊이와_표기에_관계없이_거절한다() {
		for (String key : new String[] {"serviceKey", "ServiceKey", "crtfc_key", "CRTFC-KEY", "crtfcKey", "access_key",
			"apprv_key", "Authorization", "api-key", "token"}) {
			assertThat(rawValues(succeeded("{\"" + key + "\":\"secret\"}"))).as(key).isFalse();
		}
		// 중첩 객체·배열 안
		assertThat(rawValues(succeeded("{\"request\":{\"params\":{\"serviceKey\":\"x\"}}}"))).isFalse();
		assertThat(rawValues(succeeded("{\"items\":[{\"bzno\":\"1\"},{\"apiKey\":\"x\"}]}"))).isFalse();
		// 이름이 비슷한 일반 필드는 허용
		assertThat(rawValues(succeeded("{\"serviceKeyword\":\"x\",\"tokenizer\":\"y\",\"accessKeyword\":\"z\"}")))
			.isTrue();
	}

	private Boolean sourceRef(String json) {
		return jdbc.queryForObject("SELECT fn_check_source_ref_json(?::jsonb)", Boolean.class, json);
	}

	private Boolean rawValues(String json) {
		return jdbc.queryForObject("SELECT fn_check_raw_values_json(?::jsonb)", Boolean.class, json);
	}

	private static String ref(String recordLocator, String sourceFieldPath, String extra) {
		return "{\"schema_version\":1,\"api_call_id\":\"" + API_CALL_ID + "\",\"record_locator\":\"" + recordLocator
			+ "\",\"source_field_path\":\"" + sourceFieldPath + "\"" + extra + "}";
	}

	private static String succeeded(String values) {
		return "{\"schema_version\":1,\"parse_status\":\"SUCCEEDED\",\"values\":" + values + "}";
	}
}
