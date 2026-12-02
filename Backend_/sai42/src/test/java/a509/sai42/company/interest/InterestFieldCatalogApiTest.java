package a509.sai42.company.interest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.support.IntegrationTest;

/**
 * 관심 분야 코드 목록 API와 선택 가능 코드 검사. 테스트 코드는 testmigration seed(그룹 TEST_AI·TEST_DATA·TEST_INDUSTRY,
 * TEST_AI 아래 세부 TEST_AI_VISION, 비활성 TEST_INACTIVE)를 쓴다. 코드표 v1(db/migration)도 함께 나오므로 코드로 골라 확인한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class InterestFieldCatalogApiTest {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	InterestFieldCatalog catalog;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 로그인_없이_그룹_아래_세부를_넣은_목록을_받는다() throws Exception {
		mockMvc.perform(get("/api/v1/interest-fields"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.success").value(true))
			.andExpect(jsonPath("$.data.items[?(@.code =~ /TEST_.*/)].code")
				.value(contains("TEST_AI", "TEST_DATA", "TEST_INDUSTRY")))
			.andExpect(jsonPath("$.data.items[?(@.code == 'TEST_AI')].name").value(contains("테스트 AI")))
			.andExpect(jsonPath("$.data.items[?(@.code == 'TEST_AI')].kind").value(contains("TECH")))
			.andExpect(jsonPath("$.data.items[?(@.code == 'TEST_AI')].children[*].code").value(contains("TEST_AI_VISION")))
			.andExpect(jsonPath("$.data.items[?(@.code == 'TEST_DATA')].children[*]").isEmpty())
			.andExpect(jsonPath("$.data.items[?(@.code == 'TEST_INDUSTRY')].kind").value(contains("INDUSTRY")))
			.andExpect(jsonPath("$.data.nextCursor").doesNotExist())
			.andExpect(jsonPath("$.data.hasNext").value(false));
	}

	@Test
	void 코드표_v1은_기술_그룹_4개_세부_19개와_산업_그룹_5개다() throws Exception {
		// 코드 키는 `notice`·AI 서비스와 맞춘 값이라 바뀌면 안 된다. 그래서 키 목록을 그대로 고정해 확인한다
		mockMvc.perform(get("/api/v1/interest-fields"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items[?(@.code =~ /^(?!TEST_).*/ && @.kind == 'TECH')].code")
				.value(contains("AI", "DATA", "SW_SYSTEM", "INFRA")))
			.andExpect(jsonPath("$.data.items[?(@.code =~ /^(?!TEST_).*/ && @.kind == 'INDUSTRY')].code")
				.value(contains("IND_SMART_CITY", "IND_EDUCATION", "IND_HEALTHCARE", "IND_MANUFACTURING",
					"IND_PUBLIC_ADMIN")))
			.andExpect(jsonPath("$.data.items[?(@.code =~ /IND_.*/)].children[*]").isEmpty())
			.andExpect(jsonPath("$.data.items[?(@.code == 'AI')].children[*].code").value(contains("AI_CHATBOT",
				"AI_GENERATIVE", "AI_DOCUMENT", "AI_SPEECH_TRANSLATION", "AI_VISION", "AI_PREDICTION")))
			.andExpect(jsonPath("$.data.items[?(@.code == 'DATA')].children[*].code")
				.value(contains("DATA_BUILD", "DATA_ANALYTICS", "DATA_OPEN", "DATA_GIS_TWIN")))
			.andExpect(jsonPath("$.data.items[?(@.code == 'SW_SYSTEM')].children[*].code")
				.value(contains("SW_SI", "SW_MAINTENANCE", "SW_UPGRADE", "SW_WEB_MOBILE", "SW_RPA")))
			.andExpect(jsonPath("$.data.items[?(@.code == 'INFRA')].children[*].code")
				.value(contains("INFRA_CLOUD", "INFRA_SECURITY_OPS", "INFRA_NETWORK", "INFRA_IOT")));
	}

	@Test
	void 비활성_코드와_비활성_그룹_아래_세부는_목록에_없고_고를_수_없다() throws Exception {
		UUID inactiveGroup = insertField(null, false);
		UUID orphan = insertField(inactiveGroup, true);
		String orphanCode = code(orphan);

		mockMvc.perform(get("/api/v1/interest-fields"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items[*].code").value(not(hasItem(code(inactiveGroup)))))
			.andExpect(jsonPath("$.data.items[*].code").value(not(hasItem("TEST_INACTIVE"))))
			.andExpect(jsonPath("$.data.items[*].children[*].code").value(not(hasItem(orphanCode))));

		for (String invalid : List.of(orphanCode, "TEST_INACTIVE", "NOT_EXISTS")) {
			assertThatThrownBy(() -> catalog.requireSelectable(List.of("TEST_AI", invalid)))
				.isInstanceOf(BusinessException.class);
		}
	}

	@Test
	void 그룹과_그_아래_세부를_함께_고를_수_있고_중복_코드는_한_번만_센다() {
		assertThat(catalog.requireSelectable(List.of("TEST_AI", "TEST_AI_VISION", "TEST_AI"))).containsExactly(
			UUID.fromString("00000000-0000-4000-8000-0000000000f1"), UUID.fromString("00000000-0000-4000-8000-0000000000f4"));
	}

	@Test
	void 기술_분야가_없으면_고를_수_없다() {
		assertThatThrownBy(() -> catalog.requireSelectable(List.of("TEST_INDUSTRY")))
			.isInstanceOf(BusinessException.class)
			.hasMessageContaining("입력값");
	}

	private UUID insertField(UUID parentId, boolean active) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO business_fields (id, field_code, field_name, is_active, display_order, parent_field_id,
				                             field_kind)
				VALUES (?, ?, '테스트 분야', ?, 0, CAST(? AS uuid), 'TECH')
				""", id, "FIELD_" + id, active, parentId);
		return id;
	}

	private static String code(UUID id) {
		return "FIELD_" + id;
	}
}
