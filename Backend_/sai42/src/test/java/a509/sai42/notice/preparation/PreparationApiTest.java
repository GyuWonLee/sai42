package a509.sai42.notice.preparation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 준비·체크리스트 API(PRE-001~008)를 실제 마이그레이션(106·107·108·109·143·150)으로 검증한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class PreparationApiTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final Instant T = Instant.parse("2026-11-06T01:00:00Z");

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	PreparationRevisionSync revisionSync;

	@Autowired
	a509.sai42.notice.structuring.NoticeResultSetStore resultSets;

	@Autowired
	a509.sai42.notice.structuring.NoticeAdoptionService adoption;

	UUID member;
	UUID colleague;
	UUID company;
	String base;

	@BeforeEach
	void setUp() {
		member = user();
		colleague = user();
		company = company();
		membership(member, company, "MEMBER", "CONNECTED");
		membership(colleague, company, "MEMBER", "CONNECTED");
		base = "/api/v1/companies/" + company + "/preparations";
	}

	@Test
	void 준비를_시작하면_제출_서류_요구를_항목으로_만들고_자동_저장하며_다시_시작하면_같은_준비를_돌려준다() throws Exception {
		Notice notice = notice("ACTIVE");
		requirement(notice.revision(), "doc-1", "사업자등록증", true);
		requirement(notice.revision(), "doc-2", "참고 자료", false);
		jdbc.update("UPDATE submission_requirements SET requiredness = 'CONDITIONAL', required_condition = '공동수급 시'"
			+ " WHERE opportunity_revision_id = ? AND item_id = 'doc-1'", notice.revision());
		jdbc.update("UPDATE submission_requirements SET requiredness = 'UNKNOWN' WHERE opportunity_revision_id = ?"
			+ " AND item_id = 'doc-2'", notice.revision());

		as(member, post(base), body("noticeId", notice.id())).andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.created").value(true)).andExpect(jsonPath("$.data.status").value("IN_PROGRESS"))
			.andExpect(jsonPath("$.data.checklistVerificationStatus").value("NOT_VERIFIED"))
			.andExpect(jsonPath("$.data.requiredCount").value(1)).andExpect(jsonPath("$.data.completedRequiredCount").value(0))
			.andExpect(jsonPath("$.data.noticeId").value(notice.id().toString()))
			.andExpect(jsonPath("$.data.announcementId").value(notice.id().toString()));
		as(colleague, post(base), body("noticeId", notice.id())).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.created").value(false))
			.andExpect(jsonPath("$.data.announcementId").value(notice.id().toString()));

		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM saved_opportunities WHERE saved_by_user_id = ? AND opportunity_id = ? AND is_active
			""", Integer.class, member, notice.id())).isEqualTo(1);
		JsonNode list = read(as(member, get(base)).andExpect(status().isOk()));
		assertThat(list.at("/data").size()).isEqualTo(1);
		JsonNode detail = detail(list.at("/data/0/preparationId").asText());
		assertThat(detail.at("/data/items").size()).isEqualTo(2);
		assertThat(detail.at("/data/items/0/creationSource").asText()).isEqualTo("NOTICE");
		for (JsonNode item : detail.at("/data/items")) {
			assertThat(item.get("requiredCondition").isNull() ? null : item.get("requiredCondition").asText())
				.isEqualTo("사업자등록증".equals(item.get("title").asText()) ? "공동수급 시" : null);
			boolean conditional = "사업자등록증".equals(item.get("title").asText());
			assertThat(item.get("requiredness").asText()).isEqualTo(conditional ? "CONDITIONAL" : "UNKNOWN");
			assertThat(item.get("required").asBoolean()).isEqualTo(conditional);
			assertThat(item.get("requirednessUnconfirmed").asBoolean()).isEqualTo(!conditional);
		}
		assertThat(detail.at("/data/preparation/currentNoticeVersionId").asText()).isEqualTo(notice.revision().toString());
	}

	@Test
	void 준비_목록과_상세는_공고_목록과_같은_규칙으로_공고_상태와_유효_마감일을_주고_신청_단위는_부모_공고_마감을_따른다() throws Exception {
		Instant deadline = Instant.now().plus(java.time.Duration.ofDays(10)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
		Notice open = notice("ACTIVE");
		deadline(open.revision(), deadline);
		Notice unknown = notice("ACTIVE");
		Notice parent = notice("ACTIVE");
		deadline(parent.revision(), deadline);
		UUID unitOfParent = unit(parent, "1");
		String openPrep = start(open.id());
		String unknownPrep = start(unknown.id());
		String unitPrep = start(unitOfParent);
		// 숨김(149): 조회하는 회원이 unknown 공고만 숨겼다
		jdbc.update("INSERT INTO user_notice_states (user_id, company_id, opportunity_id, is_hidden, hidden_at) VALUES (?, ?, ?, true, now())",
			member, company, unknown.id());

		Map<String, JsonNode> byId = new java.util.HashMap<>();
		read(as(member, get(base)).andExpect(status().isOk())).at("/data")
			.forEach(p -> byId.put(p.get("preparationId").asText(), p));
		assertThat(byId.get(openPrep).get("noticeStatus").asText()).isEqualTo("OPEN");
		assertThat(Instant.parse(byId.get(openPrep).at("/representativeDeadline/at").asText())).isEqualTo(deadline);
		assertThat(byId.get(openPrep).at("/representativeDeadline/type").asText()).isEqualTo("BID_CLOSE");
		assertThat(byId.get(openPrep).at("/representativeDeadline/provisional").asBoolean()).isFalse();
		assertThat(byId.get(openPrep).get("corrected").asBoolean()).isFalse();
		assertThat(byId.get(unknownPrep).get("noticeStatus").asText()).isEqualTo("UNKNOWN");
		assertThat(byId.get(unknownPrep).get("representativeDeadline").isNull()).isTrue();
		// 신청 단위 준비는 부모 공고(ANNOUNCEMENT)의 상태·마감
		assertThat(byId.get(unitPrep).get("announcementId").asText()).isEqualTo(parent.id().toString());
		assertThat(byId.get(unitPrep).get("noticeStatus").asText()).isEqualTo("OPEN");
		assertThat(Instant.parse(byId.get(unitPrep).at("/representativeDeadline/at").asText())).isEqualTo(deadline);
		// 목록은 숨김 여부와 현재 버전 차수·확정 시각을 준다. 상세는 숨김을 계산하지 않는다(null)
		assertThat(byId.get(unknownPrep).get("hidden").asBoolean()).isTrue();
		assertThat(byId.get(openPrep).get("hidden").asBoolean()).isFalse();
		assertThat(byId.get(openPrep).get("currentOrder").isNull()).isFalse();
		assertThat(Instant.parse(byId.get(openPrep).get("currentVersionFinalizedAt").asText())).isEqualTo(jdbc.queryForObject(
			"SELECT finalized_at FROM opportunity_revision WHERE id = ?", java.sql.Timestamp.class, open.revision()).toInstant());

		JsonNode detail = detail(openPrep);
		assertThat(detail.at("/data/preparation/noticeStatus").asText()).isEqualTo("OPEN");
		assertThat(detail.at("/data/preparation/hidden").isNull()).isTrue();
		assertThat(Instant.parse(detail.at("/data/preparation/representativeDeadline/at").asText())).isEqualTo(deadline);
	}

	@Test
	void 채택이_있으면_채택된_결과_세트의_제출_서류만_항목이_되고_출처_상태를_준다() throws Exception {
		Notice notice = notice("ACTIVE");
		requirement(notice.revision(), "legacy-1", "옛 행", true);
		UUID adopted = submissionSet(notice.revision(), "SUCCEEDED", "doc-1", "사업자등록증");
		submissionSet(notice.revision(), "SUCCEEDED", "doc-x", "채택 안 된 세트의 서류");
		adopt(notice.revision(), adopted);

		JsonNode d = detail(start(notice.id()));

		assertThat(d.at("/data/items").size()).isEqualTo(1);
		assertThat(d.at("/data/items/0/title").asText()).isEqualTo("사업자등록증");
		assertThat(d.at("/data/requirementSource").asText()).isEqualTo("EXTRACTED");
	}

	@Test
	void 채택된_제출_영역이_0건이면_NONE_FOUND_추출_결과가_없으면_NOT_EXTRACTED다() throws Exception {
		Notice empty = notice("ACTIVE");
		adopt(empty.revision(), submissionSet(empty.revision(), "NOT_FOUND_IN_PROCESSED_INPUT", null, null));
		assertThat(detail(start(empty.id())).at("/data/requirementSource").asText()).isEqualTo("NONE_FOUND");

		Notice none = notice("ACTIVE");
		assertThat(detail(start(none.id())).at("/data/requirementSource").asText()).isEqualTo("NOT_EXTRACTED");
	}

	@Test
	void 제출_서류를_추출하지_못한_공고는_화면과_같은_기본_제출_서류_4개를_필수로_넣고_처리_결과_0건이면_넣지_않는다() throws Exception {
		// PRE-002 추출 결과 없음(NOT_EXTRACTED) → 기본 항목
		Notice none = notice("ACTIVE");
		JsonNode d = detail(start(none.id()));
		JsonNode items = d.at("/data/items");
		assertThat(items.size()).isEqualTo(4);
		List<String> titles = new java.util.ArrayList<>();
		items.forEach(i -> {
			titles.add(i.get("title").asText());
			assertThat(i.get("itemKey").asText()).startsWith("default:");
			assertThat(i.get("defaultItem").asBoolean()).isTrue();
			assertThat(i.get("required").asBoolean()).isTrue();
			assertThat(i.get("creationSource").asText()).isEqualTo("NOTICE");
			assertThat(i.get("description").asText()).contains("원문과 대조");
		});
		assertThat(titles).containsExactly("제안서와 요약서", "가격 입찰서", "경쟁입찰참가자격 등록증", "보안 서약서");
		assertThat(d.at("/data/preparation/requiredCount").asInt()).isEqualTo(4);

		// 처리했으나 0건(NONE_FOUND) → 기본 항목 없음("필수 제출 항목 없음" 확인 흐름)
		Notice empty = notice("ACTIVE");
		adopt(empty.revision(), submissionSet(empty.revision(), "NOT_FOUND_IN_PROCESSED_INPUT", null, null));
		assertThat(detail(start(empty.id())).at("/data/items").size()).isZero();

		// 추출된 서류가 있으면 → 기본 항목 없음
		Notice extracted = notice("ACTIVE");
		requirement(extracted.revision(), "doc-1", "사업자등록증", true);
		JsonNode e = detail(start(extracted.id())).at("/data/items");
		assertThat(e.size()).isEqualTo(1);
		assertThat(e.get(0).get("defaultItem").asBoolean()).isFalse();
	}

	@Test
	void 기본_항목은_해당_없음으로_표시하면_필수_개수와_완료_판단에서_빠지고_해제하면_다시_확인을_받는다() throws Exception {
		Notice notice = notice("ACTIVE");
		String prep = start(notice.id());
		JsonNode items = detail(prep).at("/data/items");
		String na = items.get(0).at("/itemId").asText();

		// 해당 없음 → 필수 4 → 3, 항목은 체크 전 상태 + notApplicable
		as(member, patch(base + "/" + prep + "/items/" + na), json("{\"notApplicable\":true,\"version\":0}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.item.notApplicable").value(true))
			.andExpect(jsonPath("$.data.item.status").value("UNCHECKED"))
			.andExpect(jsonPath("$.data.item.required").value(true))
			.andExpect(jsonPath("$.data.preparation.requiredCount").value(3));
		// 나머지 셋 체크 + 제출 확인 → 완료
		for (int i = 1; i < 4; i++) {
			as(member, patch(base + "/" + prep + "/items/" + items.get(i).at("/itemId").asText()),
				json("{\"checked\":true,\"version\":0}")).andExpect(status().isOk());
		}
		long version = detail(prep).at("/data/preparation/version").asLong();
		as(member, post(base + "/" + prep + "/submission-verifications"),
			json("{\"noticeVersionId\":\"" + notice.revision() + "\",\"version\":" + version + "}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.verification.requiredItemCount").value(3))
			.andExpect(jsonPath("$.data.preparation.status").value("COMPLETED"));

		// 해제하면 필수 4로 돌아가 확인이 무효, 진행 중
		as(member, patch(base + "/" + prep + "/items/" + na), json("{\"notApplicable\":false,\"version\":1}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.item.notApplicable").value(false))
			.andExpect(jsonPath("$.data.preparation.requiredCount").value(4))
			.andExpect(jsonPath("$.data.preparation.status").value("IN_PROGRESS"))
			.andExpect(jsonPath("$.data.preparation.checklistVerificationStatus").value("RECONFIRMATION_REQUIRED"));

		// 체크와 함께 보내면 422, 기본 항목이 아니면 409
		as(member, patch(base + "/" + prep + "/items/" + na), json("{\"notApplicable\":true,\"checked\":true,\"version\":2}"))
			.andExpect(status().isUnprocessableContent());
		Notice extracted = notice("ACTIVE");
		requirement(extracted.revision(), "doc-1", "사업자등록증", true);
		String prep2 = start(extracted.id());
		String noticeItem = detail(prep2).at("/data/items/0/itemId").asText();
		as(member, patch(base + "/" + prep2 + "/items/" + noticeItem), json("{\"notApplicable\":true,\"version\":0}"))
			.andExpect(status().isConflict());
	}

	@Test
	void 정정으로_실제_제출_서류가_생기면_기본_항목은_지우지_않고_재확인_대기가_된다() throws Exception {
		Notice notice = notice("ACTIVE");
		String prep = start(notice.id());
		JsonNode first = detail(prep).at("/data/items").get(0);
		as(member, patch(base + "/" + prep + "/items/" + first.at("/itemId").asText()), json("{\"checked\":true,\"version\":0}"));

		UUID corrected = correctedRevision(notice);
		requirement(corrected, "doc-1", "가격 입찰서", true);
		tx.execute(status -> revisionSync.syncActive(List.of(notice.id()), T.plusSeconds(3600)));

		Map<String, JsonNode> byKey = new java.util.HashMap<>();
		detail(prep).at("/data/items").forEach(i -> byKey.put(i.at("/itemKey").asText(), i));
		assertThat(byKey).containsKeys("default:proposal", "default:price", "default:registration", "default:security",
			"notice:doc-1");
		assertThat(byKey.get("default:proposal").at("/status").asText()).isEqualTo("RECONFIRMATION_REQUIRED");
		assertThat(byKey.get("default:price").at("/status").asText()).isEqualTo("RECONFIRMATION_REQUIRED");
		assertThat(byKey.get("notice:doc-1").at("/status").asText()).isEqualTo("UNCHECKED");
	}

	@Test
	void 취소_공고나_공개_버전_없는_공고는_새로_준비할_수_없고_다른_기업은_접근할_수_없다() throws Exception {
		as(member, post(base), body("noticeId", notice("CANCELLED").id())).andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
		UUID draftOnly = opportunity("ANNOUNCEMENT", "", "ACTIVE");
		as(member, post(base), body("noticeId", draftOnly)).andExpect(status().isConflict());

		UUID outsider = user();
		membership(outsider, company(), "MEMBER", "CONNECTED");
		as(outsider, post(base), body("noticeId", notice("ACTIVE").id())).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
	}

	@Test
	void 제출_확인과_필수_항목_완료가_모두_있어야_완료이고_체크만_해제했다_다시_하면_확인을_다시_받지_않는다() throws Exception {
		Notice notice = notice("ACTIVE");
		requirement(notice.revision(), "doc-1", "사업자등록증", true);
		String prep = start(notice.id());
		JsonNode d = detail(prep);
		String item = d.at("/data/items/0/itemId").asText();
		String itemPath = base + "/" + prep + "/items/" + item;

		// 체크만 해서는 완료가 아니다(확인 전)
		as(member, patch(itemPath), json("{\"checked\":true,\"version\":0}")).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.item.status").value("CHECKED"))
			.andExpect(jsonPath("$.data.preparation.status").value("IN_PROGRESS"))
			.andExpect(jsonPath("$.data.preparation.completedRequiredCount").value(1));

		// 공고 버전·준비 version 불일치
		d = detail(prep);
		long version = d.at("/data/preparation/version").asLong();
		as(member, post(base + "/" + prep + "/submission-verifications"),
			json("{\"noticeVersionId\":\"" + UUID.randomUUID() + "\",\"version\":" + version + "}"))
			.andExpect(status().isPreconditionFailed()).andExpect(jsonPath("$.error.code").value("NOTICE_VERSION_CHANGED"));
		as(member, post(base + "/" + prep + "/submission-verifications"),
			json("{\"noticeVersionId\":\"" + notice.revision() + "\",\"version\":" + (version + 9) + "}"))
			.andExpect(status().isPreconditionFailed()).andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));

		as(member, post(base + "/" + prep + "/submission-verifications"),
			json("{\"noticeVersionId\":\"" + notice.revision() + "\",\"version\":" + version + "}"))
			.andExpect(status().isOk()).andExpect(jsonPath("$.data.reused").value(false))
			.andExpect(jsonPath("$.data.verification.hashSchemaVersion").value("acl-item-set-v1"))
			.andExpect(jsonPath("$.data.preparation.status").value("COMPLETED"))
			.andExpect(jsonPath("$.data.preparation.checklistVerificationStatus").value("VERIFIED"));

		// 해제하면 다시 진행 중, 다시 체크하면 기존 확인으로 완료
		as(member, patch(itemPath), json("{\"checked\":false,\"version\":1}"))
			.andExpect(jsonPath("$.data.preparation.status").value("IN_PROGRESS"))
			.andExpect(jsonPath("$.data.preparation.checklistVerificationStatus").value("VERIFIED"));
		as(member, patch(itemPath), json("{\"checked\":true,\"version\":2}"))
			.andExpect(jsonPath("$.data.preparation.status").value("COMPLETED"));

		// 필수 항목을 추가하면 확인이 무효(RECONFIRMATION_REQUIRED)이고 진행 중
		as(member, post(base + "/" + prep + "/items"), json("{\"title\":\"직접 준비할 서류\",\"required\":true}"))
			.andExpect(status().isCreated()).andExpect(jsonPath("$.data.item.creationSource").value("USER"))
			.andExpect(jsonPath("$.data.preparation.status").value("IN_PROGRESS"))
			.andExpect(jsonPath("$.data.preparation.checklistVerificationStatus").value("RECONFIRMATION_REQUIRED"));
		assertThat(jdbc.queryForList("""
			SELECT event_type FROM preparation_status_events e JOIN application_checklists c ON c.id = e.application_checklist_id
			WHERE c.id = ?::uuid ORDER BY event_sequence
			""", String.class, prep)).containsExactly("START", "COMPLETE", "REOPEN", "COMPLETE", "REOPEN");
		// 오래된 항목 version
		as(member, patch(itemPath), json("{\"checked\":false,\"version\":0}")).andExpect(status().isPreconditionFailed());
	}

	@Test
	void 직접_추가한_항목만_수정_삭제할_수_있고_필수_항목이_없으면_필수_없음으로_확인한다() throws Exception {
		Notice notice = notice("ACTIVE");
		requirement(notice.revision(), "doc-1", "공고 서류", false);
		String prep = start(notice.id());
		String noticeItem = detail(prep).at("/data/items/0/itemId").asText();

		as(member, delete(base + "/" + prep + "/items/" + noticeItem)).andExpect(status().isConflict());
		as(member, patch(base + "/" + prep + "/items/" + noticeItem), json("{\"title\":\"바꾸기\",\"version\":0}"))
			.andExpect(status().isConflict());

		JsonNode added = read(as(member, post(base + "/" + prep + "/items"), json("{\"title\":\"메모\",\"required\":false}"))
			.andExpect(status().isCreated()));
		String userItem = added.at("/data/item/itemId").asText();
		as(member, patch(base + "/" + prep + "/items/" + userItem), json("{\"title\":\"바꾼 메모\",\"version\":0}"))
			.andExpect(jsonPath("$.data.item.title").value("바꾼 메모"));
		as(member, delete(base + "/" + prep + "/items/" + userItem)).andExpect(status().isOk());
		assertThat(detail(prep).at("/data/items").size()).isEqualTo(1);

		long version = detail(prep).at("/data/preparation/version").asLong();
		as(member, post(base + "/" + prep + "/submission-verifications"),
			json("{\"noticeVersionId\":\"" + notice.revision() + "\",\"version\":" + version + "}"))
			.andExpect(status().isUnprocessableContent());
		as(member, post(base + "/" + prep + "/submission-verifications"),
			json("{\"noticeVersionId\":\"" + notice.revision() + "\",\"noRequiredItemsConfirmed\":true,\"version\":" + version
				+ "}")).andExpect(jsonPath("$.data.preparation.status").value("COMPLETED"));
	}

	@Test
	void 정정_재확인_대기_항목은_체크돼도_완료가_아니고_재확인하면_완료로_센다() throws Exception {
		Notice notice = notice("ACTIVE");
		requirement(notice.revision(), "doc-1", "가격 입찰서", true);
		String prep = start(notice.id());
		String item = detail(prep).at("/data/items/0/itemId").asText();
		as(member, patch(base + "/" + prep + "/items/" + item), json("{\"checked\":true,\"version\":0}"));
		jdbc.update("UPDATE application_checklist_items SET review_required = true WHERE id = ?::uuid", item);

		JsonNode d = detail(prep);
		assertThat(d.at("/data/items/0/status").asText()).isEqualTo("RECONFIRMATION_REQUIRED");
		assertThat(d.at("/data/preparation/completedRequiredCount").asInt()).isZero();
		assertThat(d.at("/data/preparation/reconfirmationCount").asInt()).isEqualTo(1);

		as(member, post(base + "/" + prep + "/items/" + item + "/reconfirmation"),
			json("{\"noticeVersionId\":\"" + notice.revision() + "\",\"checked\":true,\"version\":1}"))
			.andExpect(status().isOk()).andExpect(jsonPath("$.data.item.status").value("CHECKED"))
			.andExpect(jsonPath("$.data.preparation.completedRequiredCount").value(1));
		as(member, post(base + "/" + prep + "/items/" + item + "/reconfirmation"),
			json("{\"noticeVersionId\":\"" + notice.revision() + "\",\"checked\":true,\"version\":2}"))
			.andExpect(status().isConflict());
	}

	@Test
	void 중단은_시작한_사람이나_관리자만_하고_중단된_준비는_바꿀_수_없으며_재개하면_진행_중이다() throws Exception {
		Notice notice = notice("ACTIVE");
		requirement(notice.revision(), "doc-1", "서류", true);
		String prep = start(notice.id());
		String item = detail(prep).at("/data/items/0/itemId").asText();

		as(colleague, post(base + "/" + prep + "/stop")).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("ROLE_NOT_ALLOWED"));
		as(member, post(base + "/" + prep + "/stop")).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("STOPPED"));
		as(member, patch(base + "/" + prep + "/items/" + item), json("{\"checked\":true,\"version\":0}"))
			.andExpect(status().isConflict());
		// 다시 시작해도 자동 재개하지 않는다
		as(member, post(base), body("noticeId", notice.id())).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("STOPPED"));
		as(colleague, post(base + "/" + prep + "/resume")).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("IN_PROGRESS"));
		as(member, get(base).param("status", "STOPPED")).andExpect(jsonPath("$.data.length()").value(0));
	}

	@Test
	void 삭제는_시작한_사람이나_관리자만_하고_하위_기록까지_지운_뒤_같은_공고로_다시_시작할_수_있다() throws Exception {
		Notice notice = notice("ACTIVE");
		requirement(notice.revision(), "doc-1", "서류", true);
		String prep = start(notice.id());
		String item = detail(prep).at("/data/items/0/itemId").asText();
		as(member, patch(base + "/" + prep + "/items/" + item), json("{\"checked\":true,\"version\":0}"))
			.andExpect(status().isOk());
		as(member, post(base + "/" + prep + "/stop")).andExpect(status().isOk());

		as(colleague, delete(base + "/" + prep)).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("ROLE_NOT_ALLOWED"));
		as(member, delete(base + "/" + prep)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.preparationId").value(prep))
			.andExpect(jsonPath("$.data.noticeId").value(notice.id().toString()));

		as(member, get(base + "/" + prep)).andExpect(status().isNotFound());
		as(member, delete(base + "/" + prep)).andExpect(status().isNotFound());
		UUID id = UUID.fromString(prep);
		for (String sql : List.of("SELECT count(*) FROM application_checklists WHERE id = ?",
			"SELECT count(*) FROM application_checklist_items WHERE application_checklist_id = ?",
			"SELECT count(*) FROM preparation_status_events WHERE application_checklist_id = ?",
			"SELECT count(*) FROM checklist_item_status_events e JOIN application_checklist_items i ON i.id = e.application_checklist_item_id WHERE i.application_checklist_id = ?")) {
			assertThat(jdbc.queryForObject(sql, Integer.class, id)).as(sql).isZero();
		}
		// 저장 공고는 남기고, 같은 공고로 다시 시작하면 새 준비가 열린다
		assertThat(jdbc.queryForObject("SELECT count(*) FROM saved_opportunities WHERE opportunity_id = ? AND is_active",
			Integer.class, notice.id())).isEqualTo(1);
		String again = start(notice.id());
		assertThat(again).isNotEqualTo(prep);
		as(member, get(base + "/" + again)).andExpect(jsonPath("$.data.preparation.status").value("IN_PROGRESS"));
	}

	@Test
	void 신청_단위가_여럿이면_단위로_시작해야_하고_단위로_시작하면_부모_공고를_저장한다() throws Exception {
		Notice notice = notice("ACTIVE");
		UUID unitA = unit(notice, "CLS:1");
		unit(notice, "CLS:2");

		as(member, post(base), body("noticeId", notice.id())).andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.details.applicationUnitIds.length()").value(2));
		as(member, post(base), body("noticeId", unitA)).andExpect(status().isCreated());
		JsonNode summary = read(as(member, get(base))).at("/data/0");
		assertThat(summary.at("/noticeId").asText()).isEqualTo(unitA.toString());
		assertThat(summary.at("/announcementId").asText()).isEqualTo(notice.id().toString());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM saved_opportunities WHERE opportunity_id = ? AND is_active",
			Integer.class, notice.id())).isEqualTo(1);
	}

	@Test
	void 같은_기업_회원을_담당자로_지정하면_내_담당_항목에_나오고_다른_기업_사람은_지정할_수_없다() throws Exception {
		Notice notice = notice("ACTIVE");
		requirement(notice.revision(), "doc-1", "사업자등록증", true);
		String prep = start(notice.id());
		String item = detail(prep).at("/data/items/0/itemId").asText();
		String itemPath = base + "/" + prep + "/items/" + item;
		UUID outsider = user();
		membership(outsider, company(), "MEMBER", "CONNECTED");

		as(member, patch(itemPath), json("{\"assigneeUserId\":\"" + outsider + "\",\"version\":0}"))
			.andExpect(status().isUnprocessableContent());
		as(member, patch(itemPath), json("{\"assigneeUserId\":\"" + colleague + "\",\"version\":0}"))
			.andExpect(status().isOk()).andExpect(jsonPath("$.data.item.assigneeUserId").value(colleague.toString()));
		as(colleague, get(base + "/assigned-items")).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.length()").value(1))
			.andExpect(jsonPath("$.data[0].item.itemId").value(item))
			.andExpect(jsonPath("$.data[0].preparationId").value(prep));
		as(member, get(base + "/assigned-items")).andExpect(jsonPath("$.data.length()").value(0));
		as(member, patch(itemPath), json("{\"unassign\":true,\"version\":1}"))
			.andExpect(jsonPath("$.data.item.assigneeUserId").doesNotExist());
		as(colleague, get(base + "/assigned-items")).andExpect(jsonPath("$.data.length()").value(0));
	}

	@Test
	void 담당자가_기업을_떠나면_담당자는_이력으로_남기고_assigneeConnected_false로_보이며_다시_지정할_수_있다() throws Exception {
		Notice notice = notice("ACTIVE");
		requirement(notice.revision(), "doc-1", "사업자등록증", true);
		requirement(notice.revision(), "doc-2", "법인등기부등본", true);
		String prep = start(notice.id());
		JsonNode items = detail(prep).at("/data/items");
		String first = items.get(0).at("/itemId").asText();
		String second = items.get(1).at("/itemId").asText();
		UUID leaver = user();
		membership(leaver, company, "MEMBER", "CONNECTED");
		as(member, patch(base + "/" + prep + "/items/" + first), json("{\"assigneeUserId\":\"" + leaver + "\",\"version\":0}"))
			.andExpect(status().isOk()).andExpect(jsonPath("$.data.item.assigneeConnected").value(true))
			.andExpect(jsonPath("$.data.item.assigneeName").value("회원"));
		assertThat(detail(prep).at("/data/items/1/assigneeConnected").isNull()).isTrue(); // 담당자 없음 → null
		assertThat(detail(prep).at("/data/items/1/assigneeName").isNull()).isTrue(); // 담당자 없음 → 이름도 null(BE1 11-12)

		// 기업 연결 종료(일반 회원 제외·탈퇴·이의제기 연결 종료와 같은 결과)
		jdbc.update("UPDATE company_members SET ended_at = created_at, end_reason = 'MEMBER_REMOVED' WHERE user_id = ?", leaver);

		JsonNode left = detail(prep).at("/data/items/0");
		assertThat(left.at("/assigneeUserId").asText()).isEqualTo(leaver.toString());
		assertThat(left.at("/assigneeConnected").asBoolean()).isFalse();
		assertThat(left.at("/assigneeName").asText()).isEqualTo("회원"); // 기업을 떠나도 이름은 그대로
		// 다른 항목을 바꾸는 쓰기 요청도 정상(판정이 트랜잭션을 롤백 표시하지 않음)
		as(member, patch(base + "/" + prep + "/items/" + second), json("{\"checked\":true,\"version\":0}"))
			.andExpect(status().isOk());
		as(member, patch(base + "/" + prep + "/items/" + first), json("{\"checked\":true,\"version\":1}"))
			.andExpect(status().isOk()).andExpect(jsonPath("$.data.item.assigneeConnected").value(false));
		// 탈퇴한 회원은 BE1 공용 표기 "탈퇴한 회원"
		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", leaver);
		assertThat(detail(prep).at("/data/items/0/assigneeName").asText()).isEqualTo(a509.sai42.user.UserDisplayNames.WITHDRAWN_NAME);
		// 다시 지정하면 연결 회원으로 보인다
		as(member, patch(base + "/" + prep + "/items/" + first), json("{\"assigneeUserId\":\"" + colleague + "\",\"version\":2}"))
			.andExpect(status().isOk()).andExpect(jsonPath("$.data.item.assigneeConnected").value(true));
	}

	@Test
	void 재개할_때_더_새_공고_버전이_있으면_옮기고_공고_항목은_재확인_대기가_되며_확인을_다시_받아야_한다() throws Exception {
		Notice notice = notice("ACTIVE");
		requirement(notice.revision(), "doc-1", "사업자등록증", true);
		String prep = start(notice.id());
		String item = detail(prep).at("/data/items/0/itemId").asText();
		as(member, patch(base + "/" + prep + "/items/" + item), json("{\"checked\":true,\"version\":0}"));
		long version = detail(prep).at("/data/preparation/version").asLong();
		as(member, post(base + "/" + prep + "/submission-verifications"),
			json("{\"noticeVersionId\":\"" + notice.revision() + "\",\"version\":" + version + "}"))
			.andExpect(jsonPath("$.data.preparation.status").value("COMPLETED"));
		as(member, post(base + "/" + prep + "/stop")).andExpect(jsonPath("$.data.status").value("STOPPED"));
		UUID corrected = correctedRevision(notice);

		as(member, post(base + "/" + prep + "/resume")).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("IN_PROGRESS"))
			.andExpect(jsonPath("$.data.currentNoticeVersionId").value(corrected.toString()))
			.andExpect(jsonPath("$.data.checklistVerificationStatus").value("RECONFIRMATION_REQUIRED"))
			.andExpect(jsonPath("$.data.reconfirmationCount").value(1))
			.andExpect(jsonPath("$.data.completedRequiredCount").value(0));
		assertThat(jdbc.queryForObject("""
			SELECT change_reason FROM checklist_item_status_events WHERE application_checklist_item_id = ?::uuid
			  AND actor_type = 'SYSTEM'
			""", String.class, item)).isEqualTo("NOTICE_VERSION_CHANGED");
		// 옛 버전으로 재확인하면 412, 새 버전으로 재확인하면 완료로 센다
		as(member, post(base + "/" + prep + "/items/" + item + "/reconfirmation"),
			json("{\"noticeVersionId\":\"" + notice.revision() + "\",\"checked\":true,\"version\":2}"))
			.andExpect(status().isPreconditionFailed())
			.andExpect(jsonPath("$.error.details.currentNoticeVersionId").value(corrected.toString()));
		as(member, post(base + "/" + prep + "/items/" + item + "/reconfirmation"),
			json("{\"noticeVersionId\":\"" + corrected + "\",\"checked\":true,\"version\":2}"))
			.andExpect(jsonPath("$.data.preparation.completedRequiredCount").value(1))
			.andExpect(jsonPath("$.data.preparation.status").value("IN_PROGRESS"));
	}

	@Test
	void 공고_정정이_최종화되면_바뀐_항목만_재확인_대기가_되고_같은_항목은_체크를_유지하며_완료는_진행_중으로_돌아간다() throws Exception {
		Notice notice = notice("ACTIVE");
		requirement(notice.revision(), "doc-1", "가격 입찰서", true);
		requirement(notice.revision(), "doc-2", "사업자등록증", true);
		requirement(notice.revision(), "doc-4", "옛 서류", false);
		String prep = start(notice.id());
		JsonNode items = detail(prep).at("/data/items");
		for (JsonNode item : items) {
			if (item.at("/required").asBoolean()) {
				as(member, patch(base + "/" + prep + "/items/" + item.at("/itemId").asText()),
					json("{\"checked\":true,\"version\":0}"));
			}
		}
		long version = detail(prep).at("/data/preparation/version").asLong();
		as(member, post(base + "/" + prep + "/submission-verifications"),
			json("{\"noticeVersionId\":\"" + notice.revision() + "\",\"version\":" + version + "}"))
			.andExpect(jsonPath("$.data.preparation.status").value("COMPLETED"));

		UUID corrected = correctedRevision(notice);
		requirement(corrected, "doc-1", "가격 입찰서(정정)", true);
		requirement(corrected, "doc-2", "사업자등록증", true);
		requirement(corrected, "doc-3", "새 서류", true);
		Integer synced = tx.execute(status -> revisionSync.syncActive(List.of(notice.id()), T.plusSeconds(3600)));
		assertThat(synced).isEqualTo(1);

		JsonNode d = detail(prep);
		assertThat(d.at("/data/preparation/currentNoticeVersionId").asText()).isEqualTo(corrected.toString());
		assertThat(d.at("/data/preparation/status").asText()).isEqualTo("IN_PROGRESS");
		assertThat(d.at("/data/preparation/checklistVerificationStatus").asText()).isEqualTo("RECONFIRMATION_REQUIRED");
		Map<String, JsonNode> byKey = new java.util.HashMap<>();
		d.at("/data/items").forEach(i -> byKey.put(i.at("/itemKey").asText(), i));
		assertThat(byKey.get("notice:doc-1").at("/status").asText()).isEqualTo("RECONFIRMATION_REQUIRED");
		assertThat(byKey.get("notice:doc-1").at("/title").asText()).isEqualTo("가격 입찰서(정정)");
		assertThat(byKey.get("notice:doc-2").at("/status").asText()).isEqualTo("CHECKED");
		assertThat(byKey.get("notice:doc-3").at("/status").asText()).isEqualTo("UNCHECKED");
		assertThat(byKey.get("notice:doc-4").at("/status").asText()).isEqualTo("RECONFIRMATION_REQUIRED");
		assertThat(jdbc.queryForList("""
			SELECT event_type FROM preparation_status_events WHERE application_checklist_id = ?::uuid ORDER BY event_sequence
			""", String.class, prep)).containsExactly("START", "COMPLETE", "REOPEN");
		// 같은 버전이면 다시 불러도 바뀌지 않는다
		Integer again = tx.execute(status -> revisionSync.syncActive(List.of(notice.id()), T.plusSeconds(7200)));
		assertThat(again).isZero();
	}

	@Test
	void 보관_자료를_항목에_연결하고_해제한다() throws Exception {
		Notice notice = notice("ACTIVE");
		requirement(notice.revision(), "doc-1", "인증서", true);
		String prep = start(notice.id());
		String item = detail(prep).at("/data/items/0/itemId").asText();
		UUID document = companyDocument();
		String path = base + "/" + prep + "/items/" + item + "/documents/" + document;

		as(member, put(path)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.item.documents[0].documentId").value(document.toString()))
			.andExpect(jsonPath("$.data.item.documents[0].linkStatus").value("CONFIRMED"));
		as(member, put(path)).andExpect(status().isOk()).andExpect(jsonPath("$.data.item.documents.length()").value(1));
		as(member, delete(path)).andExpect(status().isOk()).andExpect(jsonPath("$.data.item.documents.length()").value(0));
		as(member, put(base + "/" + prep + "/items/" + item + "/documents/" + UUID.randomUUID()))
			.andExpect(status().isNotFound());
	}

	@Test
	void 보관_자료_자동_연결은_제안만_하고_확정은_사용자가_하며_거절한_문서는_다시_제안하지_않는다() throws Exception {
		Notice notice = notice("ACTIVE");
		requirement(notice.revision(), "doc-1", "사업자등록증 사본 1부", true);
		requirement(notice.revision(), "doc-2", "최근 3년 사업수행 실적증명서", true);
		String prep = start(notice.id());
		UUID registration = companyDocument("CERTIFICATE", "사업자등록증.pdf");
		UUID performance = companyDocument("PROJECT_EVIDENCE", "A사_납품확인.pdf");
		companyDocument("PORTFOLIO", "회사소개서.pdf");
		java.util.Map<String, String> itemByTitle = new java.util.HashMap<>();
		for (JsonNode item : detail(prep).at("/data/items")) {
			itemByTitle.put(item.get("title").asText(), item.get("itemId").asText());
		}
		String regItem = itemByTitle.get("사업자등록증 사본 1부");
		String perfItem = itemByTitle.get("최근 3년 사업수행 실적증명서");

		JsonNode created = read(as(member, post(base + "/" + prep + "/document-suggestions")).andExpect(status().isOk()))
			.at("/data");
		java.util.Map<String, JsonNode> byItem = new java.util.HashMap<>();
		created.forEach(s -> byItem.put(s.get("itemId").asText() + ":" + s.get("documentId").asText(), s));
		JsonNode reg = byItem.get(regItem + ":" + registration);
		assertThat(reg).isNotNull();
		assertThat(reg.get("score").asDouble()).isEqualTo(1.0);
		assertThat(reg.get("reasons").toString()).contains("NAME_EXACT").contains("TYPE");
		assertThat(byItem.get(perfItem + ":" + performance).get("reasons").toString()).contains("TYPE");
		// PRE-003B 2차: 회원이 확인한 인증 값이 없는 문서는 UNKNOWN(추천에서 빼지 않음)
		assertThat(reg.get("validity").asText()).isEqualTo("UNKNOWN");
		assertThat(reg.get("validUntil").isNull()).isTrue();
		assertThat(reg.get("rulesVersion").asText()).isEqualTo("pre003b-name-type-validity/v2");
		// 제안은 PROPOSED로만 보이고 확정·체크하지 않는다
		JsonNode items = detail(prep).at("/data/items");
		for (JsonNode item : items) {
			item.get("documents").forEach(d -> assertThat(d.get("linkStatus").asText()).isEqualTo("PROPOSED"));
			item.get("documents").forEach(d -> assertThat(d.get("validity").asText()).isEqualTo("UNKNOWN"));
			assertThat(item.get("checked").asBoolean()).isFalse();
		}
		// 다시 불러도 같은 제안을 또 만들지 않는다
		assertThat(read(as(member, post(base + "/" + prep + "/document-suggestions")).andExpect(status().isOk()))
			.at("/data").size()).isZero();

		// 확정: 기존 연결 API가 PROPOSED → CONFIRMED
		as(member, put(base + "/" + prep + "/items/" + regItem + "/documents/" + registration)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.item.documents[0].linkStatus").value("CONFIRMED"));
		// 거절: 해제 API가 PROPOSED → REJECTED, 다시 제안하지 않는다
		as(member, delete(base + "/" + prep + "/items/" + perfItem + "/documents/" + performance))
			.andExpect(status().isOk());
		assertThat(jdbc.queryForObject("""
			SELECT link_status FROM checklist_document_links
			WHERE application_checklist_item_id = CAST(? AS uuid) AND company_document_id = ?
			""", String.class, perfItem, performance)).isEqualTo("REJECTED");
		assertThat(read(as(member, post(base + "/" + prep + "/document-suggestions")).andExpect(status().isOk()))
			.at("/data").size()).isZero();
	}

	// ---- 도우미 ----

	private record Notice(UUID id, UUID revision) {
	}

	private String start(UUID noticeId) throws Exception {
		return read(as(member, post(base), body("noticeId", noticeId)).andExpect(status().isCreated()))
			.at("/data/preparationId").asText();
	}

	private JsonNode detail(String preparationId) throws Exception {
		return read(as(member, get(base + "/" + preparationId)).andExpect(status().isOk()));
	}

	private static JsonNode read(ResultActions result) throws Exception {
		return JSON.readTree(result.andReturn().getResponse().getContentAsString());
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request, String json) throws Exception {
		return as(userId, request.contentType(MediaType.APPLICATION_JSON).content(json));
	}

	private static String body(String field, UUID value) {
		return "{\"" + field + "\":\"" + value + "\"}";
	}

	private static String json(String value) {
		return value;
	}

	private UUID user() {
		return users.save(User.signUp("prep-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private UUID company() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		tx.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}

	private void membership(UUID userId, UUID companyId, String role, String connection) {
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified, joined_at)
			VALUES (?, ?, ?, ?, ?, false, ?)
			""", IdGenerator.newId(), userId, companyId, role, connection, Timestamp.from(T));
	}

	private Notice notice(String recordStatus) {
		UUID id = opportunity("ANNOUNCEMENT", "", recordStatus);
		return new Notice(id, revision(id, null));
	}

	/** 대표 마감 v1 후보(입찰 마감, 필수) 한 행. */
	private void deadline(UUID revision, Instant endsAt) {
		jdbc.update("""
			INSERT INTO opportunity_deadlines (id, opportunity_revision_id, item_id, source_schedule_key, schedule_type,
			    ends_at, timezone_name, is_required, requirement_policy_version, source_field, canonical_path,
			    schedule_raw, interpretation_status)
			VALUES (?, ?, 'schedule/BID_CLOSE', 'bidClseDt', 'APPLICATION', ?, 'Asia/Seoul', true, 'notice-deadline/v1',
			        '/bidClseDt', '/schedule/BID_CLOSE', '2026-12-01 10:00:00', 'SUCCEEDED')
			""", IdGenerator.newId(), revision, Timestamp.from(endsAt));
	}

	private UUID unit(Notice notice, String unitKey) {
		UUID id = opportunity("APPLICATION_UNIT", unitKey, "ACTIVE");
		revision(id, notice.revision());
		return id;
	}

	private UUID revision(UUID opportunityId, UUID parentRevisionId) {
		UUID revision = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload,
			    input_source_refs_json, input_components_json, quality_state_json, overall_status, current_transition_seq,
			    history_completeness, revision_status, finalized_at, parent_opportunity_revision_id)
			VALUES (?, ?, 1, '000', '준비 테스트 공고', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', ?, ?)
			""", revision, opportunityId, "in-" + revision, "cn-" + revision, Timestamp.from(T), parentRevisionId);
		return revision;
	}

	private UUID opportunity(String unitType, String unitKey, String recordStatus) {
		UUID id = IdGenerator.newId();
		String key = "R26PR" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, ?, 'PROCUREMENT', ?, ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), recordStatus, unitType, key, unitKey);
		return id;
	}

	/** 같은 공고의 정정 버전(revision_no 2, FINALIZED). */
	private UUID correctedRevision(Notice notice) {
		UUID revision = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title, schema_version,
			    structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json, input_components_json,
			    quality_state_json, overall_status, current_transition_seq, history_completeness, revision_status, finalized_at)
			SELECT ?, opportunity_id, 2, source_notice_order, '정정 공고', schema_version, structure_version, ?, ?, canonical_payload,
			       input_source_refs_json, input_components_json, quality_state_json, overall_status, 1, history_completeness,
			       'FINALIZED', finalized_at
			FROM opportunity_revision WHERE id = ?
			""", revision, "in2-" + revision, "cn2-" + revision, notice.revision());
		return revision;
	}

	/** 봉인된 결과 세트 하나: BID_SUBMISSION 영역(상태 지정) + 제출 서류 0~1건. */
	private UUID submissionSet(UUID revision, String areaStatus, String itemId, String title) {
		var spec = new a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec("BE2_NORMALIZER", "t", "t",
			java.util.Map.of(), null, null);
		UUID set = resultSets.open(revision, null, spec, java.util.List.of(new a509.sai42.notice.structuring
			.NoticeResultSetStore.Input("BODY", "BODY", null, null, null, "fp", java.util.Map.of())));
		resultSets.storeItems(set, java.util.List.of(new a509.sai42.notice.structuring.NoticeResultSetStore.Outcome(
			"BODY", "PROCESSED", true, java.util.Map.of())), java.util.List.of(new a509.sai42.notice.structuring
			.NoticeResultSetStore.Area("BID_SUBMISSION", areaStatus, itemId == null ? 0 : 1)), java.util.List.of());
		if (itemId != null) {
			resultSets.storeRows(set, a509.sai42.notice.structuring.NoticeResultSetStore.ItemTable.SUBMISSION_REQUIREMENT,
				java.util.List.of(java.util.Map.of("id", IdGenerator.newId().toString(), "item_id", itemId, "title", title,
					"is_required", true, "requiredness", "MANDATORY", "submission_phase", "BID", "canonical_path", "/s/" + itemId)));
		}
		resultSets.seal(set, "c-" + set);
		return set;
	}

	private void adopt(UUID revision, UUID set) {
		var item = new a509.sai42.notice.structuring.NoticeAdoptionService.InputItem("BODY", "BODY", "fp", "REQUIRED",
			java.util.List.of("BID_SUBMISSION"), null, null);
		UUID s1 = adoption.inputSelection(revision, "select/v1", 1, java.util.List.of(item));
		UUID s2 = adoption.reviewSnapshot(revision, s1, "agg/v1", true, 0, java.util.List.of(
			new a509.sai42.notice.structuring.NoticeAdoptionService.InputAdoption("BODY", set,
				java.util.List.of("BID_SUBMISSION"))), java.util.List.of(), java.util.Map.of());
		UUID bundle = adoption.bundle(revision, s2, null, null, "NO_CORE_TASKS");
		adoption.adopt(revision, bundle, "SYSTEM", "test", "TEST", T);
	}

	private void requirement(UUID revision, String itemId, String title, boolean required) {
		jdbc.update("""
			INSERT INTO submission_requirements (id, opportunity_revision_id, item_id, title, is_required, requiredness,
			                                     submission_phase, canonical_path)
			VALUES (?, ?, ?, ?, ?, ?, 'BID', ?)
			""", IdGenerator.newId(), revision, itemId, title, required, required ? "MANDATORY" : "OPTIONAL",
			"submission/" + itemId);
	}

	private UUID companyDocument() {
		return companyDocument("CERTIFICATE", "인증서.pdf");
	}

	private UUID companyDocument(String type, String name) {
		UUID file = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_file_objects (id, content_hash, hash_algorithm, byte_size, storage_status,
			                                  retention_policy_version, file_format)
			VALUES (?, 'hash', 'SHA-256', 1024, 'STORED', 'v1', 'PDF')
			""", file);
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, company_file_object_id, document_type,
			                               original_name, uploaded_at, document_status)
			VALUES (?, ?, ?, ?, ?, ?, now(), 'UPLOADED')
			""", id, company, member, file, type, name);
		return id;
	}
}
