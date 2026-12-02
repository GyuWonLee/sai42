package a509.sai42.notice.saved;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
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
 * 개인 저장(7.3)·공고 사용자 상태(DTL-008)를 실제 마이그레이션(002·003·107·120·140)으로 검증한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class SavedNoticeApiTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final Instant T = Instant.parse("2026-11-05T01:00:00Z");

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

	UUID member;
	UUID company;

	@BeforeEach
	void setUp() {
		member = user();
		company = company();
		membership(member, company, "MEMBER", "CONNECTED");
	}

	@Test
	void 연결된_회원은_저장하고_다시_저장해도_새_행_없이_같은_저장을_돌려준다() throws Exception {
		UUID notice = notice("FINALIZED", "ACTIVE");

		String first = saved(put(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.created").value(true))
			.andExpect(jsonPath("$.data.saved").value(true))
			.andExpect(jsonPath("$.data.companyId").value(company.toString()))
			.andReturn().getResponse().getContentAsString();
		UUID savedId = UUID.fromString(JSON.readTree(first).at("/data/savedNoticeId").asText());

		saved(put(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.created").value(false))
			.andExpect(jsonPath("$.data.savedNoticeId").value(savedId.toString()));
		assertThat(activeRows(member, notice)).isEqualTo(1);
		// 취소 공고도 저장을 막지 않는다
		saved(put(SavedNoticeController.SAVED_PATH + "/" + notice("FINALIZED", "CANCELLED"))).andExpect(status().isOk());
	}

	@Test
	void 관리자_후보_가입_승인_대기_연결_없음은_새로_저장할_수_없다() throws Exception {
		UUID notice = notice("FINALIZED", "ACTIVE");
		UUID candidate = user();
		membership(candidate, company(), "ADMIN_CANDIDATE", "AFFILIATION_REQUIRED");
		UUID pending = user();
		membership(pending, company, "NONE", "JOIN_APPROVAL_PENDING");
		UUID unlinked = user();

		as(candidate, put(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_REQUIRED"));
		as(pending, put(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
		as(unlinked, put(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
		assertThat(jdbc.queryForObject("SELECT count(*) FROM saved_opportunities WHERE opportunity_id = ?", Integer.class,
			notice)).isZero();
	}

	@Test
	void 없는_공고와_신청_단위는_404_공개_버전_없는_공고는_409다() throws Exception {
		saved(put(SavedNoticeController.SAVED_PATH + "/" + IdGenerator.newId())).andExpect(status().isNotFound());
		saved(put(SavedNoticeController.SAVED_PATH + "/" + applicationUnit())).andExpect(status().isNotFound());
		saved(put(SavedNoticeController.SAVED_PATH + "/" + notice("DRAFT", "ACTIVE"))).andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
	}

	@Test
	void 해제는_항상_200이고_현재_기업_준비가_진행_중이면_경고하고_준비는_그대로다() throws Exception {
		UUID notice = notice("FINALIZED", "ACTIVE");
		UUID preparation = preparation(company, notice, "IN_PROGRESS");
		saved(put(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isOk());

		saved(delete(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.released").value(true))
			.andExpect(jsonPath("$.data.saved").value(false))
			.andExpect(jsonPath("$.warnings[0].code").value("PREPARATION_REMAINS_ACTIVE"));
		assertThat(activeRows(member, notice)).isZero();
		assertThat(jdbc.queryForObject("SELECT checklist_status FROM application_checklists WHERE id = ?", String.class,
			preparation)).isEqualTo("IN_PROGRESS");
		// 해제할 저장이 없어도 200
		saved(delete(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.released").value(false))
			.andExpect(jsonPath("$.data.savedNoticeId").value((Object) null))
			.andExpect(jsonPath("$.warnings").isEmpty());
		// 해제 후 다시 저장하면 새 행
		saved(put(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.created").value(true));
	}

	@Test
	void 연결이_끝난_뒤에도_본인_저장은_조회_해제되고_과거_기업_데이터는_보이지_않는다() throws Exception {
		UUID notice = notice("FINALIZED", "ACTIVE");
		preparation(company, notice, "IN_PROGRESS");
		saved(put(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isOk());
		jdbc.update("UPDATE company_members SET ended_at = GREATEST(now(), created_at), end_reason = 'TEST' WHERE user_id = ?",
			member);

		saved(get(SavedNoticeController.SAVED_PATH)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items[0].noticeId").value(notice.toString()))
			.andExpect(jsonPath("$.data.items[0].currentCompany").value(false))
			.andExpect(jsonPath("$.data.items[0].companyId").value((Object) null))
			.andExpect(jsonPath("$.data.items[0].accessible").value(true))
			.andExpect(jsonPath("$.data.items[0].notice.title").value("저장 테스트"));
		// 과거 소속 기업의 준비 진행 여부는 경고로도 알리지 않는다
		saved(delete(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.released").value(true))
			.andExpect(jsonPath("$.warnings").isEmpty());
		saved(get(SavedNoticeController.SAVED_PATH)).andExpect(jsonPath("$.data.items").isEmpty());
	}

	@Test
	void 여러_기업_문맥의_저장은_companyId_없이_해제하면_400이고_지정하면_그_저장만_해제한다() throws Exception {
		UUID notice = notice("FINALIZED", "ACTIVE");
		UUID oldCompany = company();
		insertSaved(oldCompany, member, notice, T.minusSeconds(60));
		saved(put(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isOk());

		saved(delete(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
		saved(delete(SavedNoticeController.SAVED_PATH + "/" + notice).param("companyId", oldCompany.toString()))
			.andExpect(status().isOk()).andExpect(jsonPath("$.data.released").value(true));
		assertThat(activeRows(member, notice)).isEqualTo(1);
	}

	@Test
	void 저장_목록은_최근_저장순_cursor로_중복_누락_없이_잇고_공개되지_않은_공고는_정보를_숨긴다() throws Exception {
		List<UUID> expected = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			UUID notice = notice("FINALIZED", "ACTIVE");
			expected.addFirst(insertSaved(company, member, notice, T.plusSeconds(i == 3 ? 2 : i)));
		}
		UUID hidden = notice("DRAFT", "ACTIVE");
		UUID hiddenSave = insertSaved(company, member, hidden, T.minusSeconds(10));
		expected.add(hiddenSave);

		List<UUID> seen = new ArrayList<>();
		String cursor = null;
		int pages = 0;
		do {
			var request = get(SavedNoticeController.SAVED_PATH).param("size", "2");
			if (cursor != null) {
				request.param("cursor", cursor);
			}
			JsonNode data = JSON.readTree(saved(request).andExpect(status().isOk()).andReturn().getResponse()
				.getContentAsString()).at("/data");
			for (JsonNode item : data.get("items")) {
				seen.add(UUID.fromString(item.get("savedNoticeId").asText()));
				if (item.get("savedNoticeId").asText().equals(hiddenSave.toString())) {
					assertThat(item.get("accessible").asBoolean()).isFalse();
					assertThat(item.get("notice").isNull()).isTrue();
				} else {
					assertThat(item.get("currentCompany").asBoolean()).isTrue();
					assertThat(item.get("companyId").asText()).isEqualTo(company.toString());
				}
			}
			cursor = data.get("hasNext").asBoolean() ? data.get("nextCursor").asText() : null;
			pages++;
		} while (cursor != null);

		assertThat(pages).isEqualTo(3);
		assertThat(seen).hasSize(5).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(expected);
		assertThat(seen.getLast()).isEqualTo(hiddenSave);
		saved(get(SavedNoticeController.SAVED_PATH).param("cursor", "bad")).andExpect(status().isUnprocessableContent());
		saved(get(SavedNoticeController.SAVED_PATH).param("size", "101")).andExpect(status().isUnprocessableContent());
	}

	@Test
	void 사용자_상태는_현재_기업_문맥의_저장과_공고_신청_단위의_준비를_돌려준다() throws Exception {
		UUID notice = notice("FINALIZED", "ACTIVE");
		UUID unit = linkedUnit(notice);
		UUID preparation = preparation(company, unit, "IN_PROGRESS");
		preparation(company(), notice, "IN_PROGRESS"); // 다른 기업의 준비는 보이지 않는다
		String path = SavedNoticeController.USER_STATE_PATH.replace("{noticeId}", notice.toString());

		saved(get(path)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.saved").value(false))
			.andExpect(jsonPath("$.data.canSave").value(true))
			.andExpect(jsonPath("$.data.preparations.length()").value(1))
			.andExpect(jsonPath("$.data.preparations[0].preparationId").value(preparation.toString()))
			.andExpect(jsonPath("$.data.preparations[0].opportunityId").value(unit.toString()))
			.andExpect(jsonPath("$.data.preparations[0].status").value("IN_PROGRESS"));
		saved(put(SavedNoticeController.SAVED_PATH + "/" + notice)).andExpect(status().isOk());
		saved(get(path)).andExpect(jsonPath("$.data.saved").value(true))
			.andExpect(jsonPath("$.data.savedNoticeId").isString());

		UUID candidate = user();
		membership(candidate, company(), "ADMIN_CANDIDATE", "AFFILIATION_REQUIRED");
		as(candidate, get(path)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.canSave").value(false))
			.andExpect(jsonPath("$.data.preparations").isEmpty());
		saved(get(SavedNoticeController.USER_STATE_PATH.replace("{noticeId}", IdGenerator.newId().toString())))
			.andExpect(status().isNotFound());
	}

	// ---- 도우미 ----

	private ResultActions saved(MockHttpServletRequestBuilder request) throws Exception {
		return as(member, request);
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private int activeRows(UUID userId, UUID notice) {
		return jdbc.queryForObject(
			"SELECT count(*) FROM saved_opportunities WHERE saved_by_user_id = ? AND opportunity_id = ? AND is_active",
			Integer.class, userId, notice);
	}

	private UUID user() {
		return users.save(User.signUp("saved-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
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
			""", IdGenerator.newId(), userId, companyId, role, connection,
			"CONNECTED".equals(connection) ? Timestamp.from(T) : null);
	}

	@Test
	void 저장_목록은_공고_목록과_같은_규칙의_상태_유효_마감일_정정_여부와_현재_기업의_준비_여부를_준다() throws Exception {
		Instant future = Instant.now().plus(java.time.Duration.ofDays(5)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
		UUID open = notice("FINALIZED", "ACTIVE");
		deadline(open, future);
		UUID closed = notice("FINALIZED", "ACTIVE");
		deadline(closed, Instant.parse("2026-01-05T01:00:00Z"));
		UUID cancelled = notice("FINALIZED", "CANCELLED");
		deadline(cancelled, future);
		UUID unknown = notice("FINALIZED", "ACTIVE");
		UUID preparing = notice("FINALIZED", "ACTIVE");
		UUID prep = preparation(company, preparing, "IN_PROGRESS");
		// 숨김(149): closed만 현재 기업 문맥에서 숨겼다
		jdbc.update("INSERT INTO user_notice_states (user_id, company_id, opportunity_id, is_hidden, hidden_at) VALUES (?, ?, ?, true, now())",
			member, company, closed);
		Map<UUID, UUID> saveOf = new java.util.HashMap<>();
		int i = 0;
		for (UUID n : List.of(open, closed, cancelled, unknown, preparing)) {
			saveOf.put(insertSaved(company, member, n, T.plusSeconds(i++)), n);
		}

		JsonNode items = JSON.readTree(saved(get(SavedNoticeController.SAVED_PATH).param("size", "10"))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/items");
		Map<UUID, JsonNode> byNotice = new java.util.HashMap<>();
		items.forEach(item -> byNotice.put(UUID.fromString(item.get("noticeId").asText()), item));

		assertThat(byNotice.get(open).at("/notice/status").asText()).isEqualTo("OPEN");
		assertThat(Instant.parse(byNotice.get(open).at("/notice/representativeDeadline/at").asText())).isEqualTo(future);
		assertThat(byNotice.get(open).at("/notice/corrected").asBoolean()).isFalse();
		assertThat(byNotice.get(closed).at("/notice/status").asText()).isEqualTo("CLOSED");
		assertThat(byNotice.get(cancelled).at("/notice/status").asText()).isEqualTo("CANCELLED");
		assertThat(byNotice.get(cancelled).at("/notice/cancelled").asBoolean()).isTrue();
		assertThat(byNotice.get(unknown).at("/notice/status").asText()).isEqualTo("UNKNOWN");
		assertThat(byNotice.get(unknown).at("/notice/representativeDeadline").isNull()).isTrue();
		// 준비 여부: 현재 연결 기업 문맥의 저장이면 그 기업의 준비
		assertThat(byNotice.get(preparing).get("preparations")).hasSize(1);
		assertThat(byNotice.get(preparing).at("/preparations/0/preparationId").asText()).isEqualTo(prep.toString());
		assertThat(byNotice.get(preparing).at("/preparations/0/status").asText()).isEqualTo("IN_PROGRESS");
		assertThat(byNotice.get(open).get("preparations")).isEmpty();
		// 숨김 여부, 현재 버전 차수·확정 시각(BE1 알림이 숨긴 공고를 빼고 정정 시점을 가르는 데 씀)
		assertThat(byNotice.get(closed).get("hidden").asBoolean()).isTrue();
		assertThat(byNotice.get(open).get("hidden").asBoolean()).isFalse();
		Map<String, Object> current = jdbc.queryForMap(
			"SELECT source_notice_order, finalized_at FROM opportunity_revision WHERE opportunity_id = ? ORDER BY revision_no DESC LIMIT 1",
			open);
		assertThat(byNotice.get(open).at("/notice/currentOrder").asText()).isEqualTo(current.get("source_notice_order"));
		assertThat(Instant.parse(byNotice.get(open).at("/notice/currentVersionFinalizedAt").asText()))
			.isEqualTo(((Timestamp) current.get("finalized_at")).toInstant());
		assertThat(saveOf).hasSize(5);
	}

	@Test
	void 공고_목록은_현재_기업_문맥의_안_읽음_저장_여부와_게시일을_주고_저장_숨김_요약은_기관_상태_대표_마감을_준다() throws Exception {
		// FE 11-12: 목록에서 공고마다 읽음·저장을 따로 부르지 않게, 숨김·저장 요약에 기관·상태·마감
		String prefix = "FE" + UUID.randomUUID().toString().substring(0, 8);
		Instant future = Instant.now().plus(java.time.Duration.ofDays(5)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
		Instant published = Instant.parse("2026-11-04T00:00:00Z");
		UUID read = notice("FINALIZED", "ACTIVE");
		UUID unread = notice("FINALIZED", "ACTIVE");
		for (UUID n : List.of(read, unread)) {
			jdbc.update("UPDATE opportunity_revision SET notice_title = ?, notice_published_at = ? WHERE opportunity_id = ?",
				prefix + " 공고", Timestamp.from(published), n);
			deadline(n, future);
			jdbc.update("""
				INSERT INTO notice_organization (id, opportunity_revision_id, role, source_organization_name, canonical_item_id)
				SELECT ?, id, 'NOTICE_AGENCY', '조달청 테스트', 'organization/NOTICE_AGENCY' FROM opportunity_revision WHERE opportunity_id = ?
				""", IdGenerator.newId(), n);
		}
		// read: 저장했고 현재 버전(1)을 열었다 / unread: 저장 안 했고 연 적 없다
		insertSaved(company, member, read, T);
		jdbc.update("INSERT INTO user_notice_states (user_id, company_id, opportunity_id, last_opened_at, last_seen_revision_no) VALUES (?, ?, ?, now(), 1)",
			member, company, read);

		JsonNode items = JSON.readTree(saved(get("/api/v1/notices").param("keyword", prefix).param("size", "10"))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/items");
		Map<UUID, JsonNode> byNotice = new java.util.HashMap<>();
		items.forEach(item -> byNotice.put(UUID.fromString(item.get("noticeId").asText()), item));
		assertThat(byNotice.get(read).get("saved").asBoolean()).isTrue();
		assertThat(byNotice.get(read).get("unread").asBoolean()).isFalse();
		assertThat(byNotice.get(unread).get("saved").asBoolean()).isFalse();
		assertThat(byNotice.get(unread).get("unread").asBoolean()).isTrue();
		assertThat(Instant.parse(byNotice.get(read).get("publishedAt").asText())).isEqualTo(published);
		// 대표 마감 type은 입찰 마감(BID_CLOSE)
		assertThat(byNotice.get(read).at("/representativeDeadline/type").asText()).isEqualTo("BID_CLOSE");
		assertThat(byNotice.get(read).at("/representativeDeadline/provisional").asBoolean()).isFalse();

		// 연결 기업이 없는 사용자는 안 읽음·저장을 모른다(null)
		UUID loner = user();
		JsonNode lonerItems = JSON.readTree(as(loner, get("/api/v1/notices").param("keyword", prefix).param("size", "10"))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/items");
		assertThat(lonerItems).isNotEmpty().allSatisfy(item -> {
			assertThat(item.get("saved").isNull()).isTrue();
			assertThat(item.get("unread").isNull()).isTrue();
		});

		// 저장 공고 요약: 기관
		JsonNode savedItems = JSON.readTree(saved(get(SavedNoticeController.SAVED_PATH).param("size", "50"))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/items");
		JsonNode savedRead = null;
		for (JsonNode item : savedItems) {
			if (item.get("noticeId").asText().equals(read.toString())) {
				savedRead = item;
			}
		}
		assertThat(savedRead).isNotNull();
		assertThat(savedRead.at("/notice/organization").asText()).isEqualTo("조달청 테스트");

		// 숨긴 공고 요약: 기관·상태·대표 마감(저장 요약과 같은 규칙)
		saved(put("/api/v1/users/me/hidden-notices/" + unread)).andExpect(status().isOk());
		JsonNode hidden = JSON.readTree(saved(get("/api/v1/users/me/hidden-notices").param("size", "50"))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/items");
		JsonNode hiddenUnread = null;
		for (JsonNode item : hidden) {
			if (item.get("noticeId").asText().equals(unread.toString())) {
				hiddenUnread = item;
			}
		}
		assertThat(hiddenUnread).isNotNull();
		assertThat(hiddenUnread.at("/notice/organization").asText()).isEqualTo("조달청 테스트");
		assertThat(hiddenUnread.at("/notice/status").asText()).isEqualTo("OPEN");
		assertThat(Instant.parse(hiddenUnread.at("/notice/representativeDeadline/at").asText())).isEqualTo(future);
	}

	/** 대표 마감 v1 후보(입찰 마감, 필수) 한 행을 공고의 최신 버전에 넣는다. */
	private void deadline(UUID notice, Instant endsAt) {
		UUID revision = jdbc.queryForObject(
			"SELECT id FROM opportunity_revision WHERE opportunity_id = ? ORDER BY revision_no DESC LIMIT 1", UUID.class,
			notice);
		jdbc.update("""
			INSERT INTO opportunity_deadlines (id, opportunity_revision_id, item_id, source_schedule_key, schedule_type,
			    ends_at, timezone_name, is_required, requirement_policy_version, source_field, canonical_path,
			    schedule_raw, interpretation_status)
			VALUES (?, ?, 'schedule/BID_CLOSE', 'bidClseDt', 'APPLICATION', ?, 'Asia/Seoul', true, 'notice-deadline/v1',
			        '/bidClseDt', '/schedule/BID_CLOSE', '2026-12-01 10:00:00', 'SUCCEEDED')
			""", IdGenerator.newId(), revision, Timestamp.from(endsAt));
	}

	private UUID insertSaved(UUID companyId, UUID userId, UUID notice, Instant savedAt) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO saved_opportunities (id, company_id, saved_by_user_id, opportunity_id, saved_at, is_active, is_test_data)
			VALUES (?, ?, ?, ?, ?, true, false)
			""", id, companyId, userId, notice, Timestamp.from(savedAt));
		return id;
	}

	private UUID preparation(UUID companyId, UUID opportunityId, String status) {
		UUID id = IdGenerator.newId();
		UUID revision = jdbc.queryForObject(
			"SELECT id FROM opportunity_revision WHERE opportunity_id = ? ORDER BY revision_no DESC LIMIT 1", UUID.class,
			opportunityId);
		jdbc.update("""
			INSERT INTO application_checklists (id, company_id, opportunity_id, checklist_status, started_at, closed_at,
			                                    is_active, readiness_status, readiness_basis_json, lock_version,
			                                    current_opportunity_revision_id)
			VALUES (?, ?, ?, ?, ?, NULL, true, 'NOT_VERIFIED', '{}'::jsonb, 0, ?)
			""", id, companyId, opportunityId, status, Timestamp.from(T), revision);
		return id;
	}

	private UUID notice(String revisionStatus, String recordStatus) {
		UUID id = opportunity("ANNOUNCEMENT", "", recordStatus);
		revision(id, revisionStatus, null);
		return id;
	}

	private UUID applicationUnit() {
		UUID id = opportunity("APPLICATION_UNIT", "1", "ACTIVE");
		revision(id, "FINALIZED", null);
		return id;
	}

	private UUID linkedUnit(UUID announcement) {
		UUID parent = jdbc.queryForObject(
			"SELECT id FROM opportunity_revision WHERE opportunity_id = ? ORDER BY revision_no DESC LIMIT 1", UUID.class,
			announcement);
		UUID id = opportunity("APPLICATION_UNIT", "1", "ACTIVE");
		revision(id, "FINALIZED", parent);
		return id;
	}

	private UUID opportunity(String unitType, String unitKey, String recordStatus) {
		UUID id = IdGenerator.newId();
		String key = "R26SV" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, ?, 'PROCUREMENT', ?, ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), recordStatus, unitType, key, unitKey);
		return id;
	}

	private void revision(UUID opportunityId, String revisionStatus, UUID parentRevisionId) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    notice_published_at, schema_version, structure_version, input_hash, canonical_hash, canonical_payload,
			    input_source_refs_json, input_components_json, quality_state_json, overall_status, current_transition_seq,
			    history_completeness, revision_status, finalized_at, parent_opportunity_revision_id)
			VALUES (?, ?, 1, '000', '저장 테스트', NULL, 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?, ?)
			""", id, opportunityId, "in-" + id, "cn-" + id, revisionStatus,
			"FINALIZED".equals(revisionStatus) ? Timestamp.from(T) : null, parentRevisionId);
	}
}
