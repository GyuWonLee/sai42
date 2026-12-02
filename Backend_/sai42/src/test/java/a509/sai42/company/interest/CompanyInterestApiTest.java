package a509.sai42.company.interest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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

import com.jayway.jsonpath.JsonPath;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.CompanyInterestQueryService;
import a509.sai42.company.api.CompanyInterests;
import a509.sai42.company.api.CompanyInterests.InterestField;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 관심 분야 조회·변경 API와 `recommendation`용 현재 관심 분야 조회. 코드는 testmigration seed를 쓴다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class CompanyInterestApiTest {

	private static final String PATH = "/api/v1/companies/{companyId}/interests";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	CompanyInterestQueryService interestQuery;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID companyId;
	private UUID adminId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		adminId = createUser("관리자");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
	}

	// 변경

	@Test
	void 관리자가_바꾸면_변경자_시각을_남기고_재분석을_요청한다() throws Exception {
		String body = replace(adminId, "TEST_INDUSTRY", "TEST_AI_VISION", "TEST_AI")
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.changed").value(true))
			.andExpect(jsonPath("$.data.dispatchRequestId").isString())
			// 그룹 순서대로, 그룹 바로 뒤에 세부
			.andExpect(jsonPath("$.data.items[*].code").value(contains("TEST_AI", "TEST_AI_VISION", "TEST_INDUSTRY")))
			.andExpect(jsonPath("$.data.items[1].parentCode").value("TEST_AI"))
			.andExpect(jsonPath("$.data.items[2].kind").value("INDUSTRY"))
			.andExpect(jsonPath("$.data.updatedAt").isString())
			.andExpect(jsonPath("$.data.updatedBy.name").value("관리자"))
			.andReturn().getResponse().getContentAsString();
		UUID dispatchRequestId = UUID.fromString(JsonPath.read(body, "$.data.dispatchRequestId"));

		assertThat(jdbc.queryForList("SELECT DISTINCT selected_by_user_id FROM company_interest_fields "
			+ "WHERE company_id = ?", UUID.class, companyId)).containsExactly(adminId);

		Map<String, Object> outbox = jdbc.queryForMap("""
			SELECT event_type, aggregate_type, aggregate_id, data_basis, requested_by_user_id, trigger_type,
			       change_type, payload_json::text AS payload
			FROM company_outbox_events WHERE id = ?
			""", dispatchRequestId);
		assertThat(outbox).containsEntry("event_type", "company.interests.changed.v1")
			.containsEntry("aggregate_type", "COMPANY_INTERESTS").containsEntry("aggregate_id", companyId)
			.containsEntry("data_basis", "COMPANY_SHARED").containsEntry("requested_by_user_id", adminId)
			.containsEntry("trigger_type", "INTEREST_INDUSTRIES_CHANGED").containsEntry("change_type", "MODIFIED");

		CompanyInterests current = interestQuery.findCurrent(companyId);
		String payload = (String)outbox.get("payload");
		assertThat(((Number)JsonPath.read(payload, "$.changedResource.version")).longValue())
			.isEqualTo(current.version());
		assertThat((String)JsonPath.read(payload, "$.changedResource.type")).isEqualTo("COMPANY_INTERESTS");
		assertThat((String)JsonPath.read(payload, "$.changedResource.id")).isEqualTo(companyId.toString());
		assertThat(current.fields()).containsExactly(new InterestField("TEST_AI", "TECH", null),
			new InterestField("TEST_AI_VISION", "TECH", "TEST_AI"), new InterestField("TEST_INDUSTRY", "INDUSTRY", null));
		assertThat(current.version()).isEqualTo(ChronoUnit.MICROS.between(Instant.EPOCH, current.updatedAt()));
	}

	@Test
	void 같은_목록이면_바꾸지_않고_재분석도_요청하지_않는다() throws Exception {
		replace(adminId, "TEST_AI", "TEST_DATA").andExpect(status().isOk());
		Instant before = interestQuery.findCurrent(companyId).updatedAt();

		replace(adminId, "TEST_DATA", "TEST_AI", "TEST_AI")
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.changed").value(false))
			.andExpect(jsonPath("$.data.dispatchRequestId").doesNotExist());

		assertThat(interestQuery.findCurrent(companyId).updatedAt()).isEqualTo(before);
		assertThat(outboxCount()).isEqualTo(1);
	}

	@Test
	void 빼기만_해도_변경자_시각이_새로_남는다() throws Exception {
		replace(adminId, "TEST_AI", "TEST_DATA").andExpect(status().isOk());
		Instant before = interestQuery.findCurrent(companyId).updatedAt();

		replace(adminId, "TEST_AI").andExpect(status().isOk()).andExpect(jsonPath("$.data.changed").value(true));

		CompanyInterests after = interestQuery.findCurrent(companyId);
		assertThat(after.fields()).extracting(InterestField::code).containsExactly("TEST_AI");
		assertThat(after.updatedAt()).isAfter(before);
		assertThat(outboxCount()).isEqualTo(2);
	}

	@Test
	void 서버_시계가_직전_변경보다_뒤로_가도_관심_버전은_커진다() throws Exception {
		// 직전 변경이 지금보다 1시간 뒤에 기록된 상태(시계가 뒤로 간 경우)
		Instant previous = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS);
		jdbc.update("""
			INSERT INTO company_interest_fields (company_id, business_field_id, selected_by_user_id, selected_at)
			VALUES (?, '00000000-0000-4000-8000-0000000000f1', ?, ?)
			""", companyId, adminId, Timestamp.from(previous));

		String body = replace(adminId, "TEST_DATA").andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString();

		CompanyInterests current = interestQuery.findCurrent(companyId);
		assertThat(current.updatedAt()).isEqualTo(previous.plus(1, ChronoUnit.MICROS));
		long outboxVersion = jdbc.queryForObject("""
			SELECT (payload_json -> 'changedResource' ->> 'version')::bigint FROM company_outbox_events WHERE id = ?
			""", Long.class, UUID.fromString(JsonPath.read(body, "$.data.dispatchRequestId")));
		assertThat(outboxVersion).isEqualTo(current.version())
			.isEqualTo(ChronoUnit.MICROS.between(Instant.EPOCH, previous) + 1);
	}

	@Test
	void 세부_기술_분야_하나만_골라도_된다() throws Exception {
		replace(adminId, "TEST_AI_VISION").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items[*].code").value(contains("TEST_AI_VISION")));
	}

	@Test
	void 기술_분야가_없거나_고를_수_없는_코드면_422다() throws Exception {
		replace(adminId, "TEST_INDUSTRY").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("interestIndustries"));
		replace(adminId, "TEST_AI", "TEST_INACTIVE").andExpect(status().isUnprocessableContent());
		replace(adminId, "TEST_AI", "NOT_EXISTS").andExpect(status().isUnprocessableContent());
		replace(adminId).andExpect(status().isUnprocessableContent());

		assertThat(interestQuery.findCurrent(companyId).fields()).isEmpty();
		assertThat(outboxCount()).isZero();
	}

	@Test
	void 이미_고른_비활성_코드는_그대로_두거나_뺄_수_있지만_새로_고를_수는_없다() throws Exception {
		// 고를 때는 활성이었다가 나중에 비활성이 된 코드
		jdbc.update("""
			INSERT INTO company_interest_fields (company_id, business_field_id, selected_by_user_id, selected_at)
			VALUES (?, '00000000-0000-4000-8000-0000000000f3', ?, now())
			""", companyId, adminId);

		replace(adminId, "TEST_INACTIVE", "TEST_DATA").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.changed").value(true))
			.andExpect(jsonPath("$.data.items[*].code").value(contains("TEST_DATA", "TEST_INACTIVE")));
		// 그대로 둔 비활성 기술 코드도 기술 분야 1개 이상에 센다
		replace(adminId, "TEST_INACTIVE", "TEST_INDUSTRY").andExpect(status().isOk());

		replace(adminId, "TEST_DATA").andExpect(status().isOk());
		replace(adminId, "TEST_DATA", "TEST_INACTIVE").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("interestIndustries"));
		assertThat(interestQuery.findCurrent(companyId).fields()).extracting(InterestField::code)
			.containsExactly("TEST_DATA");
	}

	@Test
	void 권한_확인_뒤_기업_잠금을_기다리는_사이_내보내지면_바꾸지_않는다() throws Exception {
		replace(adminId, "TEST_AI").andExpect(status().isOk());
		UUID member = createUser("회원");
		insertMember(member, companyId);
		CountDownLatch removed = new CountDownLatch(1);
		// 관리자가 기업 행을 잠그고 회원을 내보낸 뒤 잠시 들고 있다가 커밋한다
		CompletableFuture<Void> removal = CompletableFuture.runAsync(() -> transactionTemplate.executeWithoutResult(s -> {
			jdbc.queryForObject("SELECT id FROM companies WHERE id = ? FOR UPDATE", UUID.class, companyId);
			jdbc.update("UPDATE company_members SET ended_at = GREATEST(now(), created_at), end_reason = 'REMOVED_BY_ADMIN' WHERE user_id = ?",
				member);
			removed.countDown();
			sleep(500);
		}));
		removed.await(5, TimeUnit.SECONDS);

		// 커밋 전이라 첫 권한 확인은 통과하고 기업 잠금에서 기다린 뒤, 잠근 다음 다시 확인해 막힌다
		replace(member, "TEST_DATA").andExpect(status().isForbidden());
		removal.get(5, TimeUnit.SECONDS);
		as(adminId, get(PATH, companyId)).andExpect(jsonPath("$.data.items[*].code").value(contains("TEST_AI")));
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	@Test
	void 일반_회원도_바꿀_수_있고_변경자로_남는다() throws Exception {
		replace(adminId, "TEST_AI").andExpect(status().isOk());
		UUID member = createUser("회원");
		insertMember(member, companyId);
		as(member, get(PATH, companyId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.updatedBy.name").value("관리자"));

		replace(member, "TEST_DATA").andExpect(status().isOk());
		as(adminId, get(PATH, companyId))
			.andExpect(jsonPath("$.data.items[*].code").value(contains("TEST_DATA")))
			.andExpect(jsonPath("$.data.updatedBy.name").value("회원"));
		assertThat(jdbc.queryForObject("""
			SELECT requested_by_user_id FROM company_outbox_events
			WHERE company_id = ? ORDER BY created_at DESC LIMIT 1
			""", UUID.class, companyId)).isEqualTo(member);
	}

	// 조회

	@Test
	void 관리자_후보는_조회하되_변경자_이름은_보지_못한다() throws Exception {
		UUID candidateCompany = createCompany();
		UUID candidate = createUser("후보");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.registerAdminCandidate(candidate, candidateCompany));
		jdbc.update("""
			INSERT INTO company_interest_fields (company_id, business_field_id, selected_by_user_id, selected_at)
			VALUES (?, '00000000-0000-4000-8000-0000000000f1', ?, now())
			""", candidateCompany, candidate);

		as(candidate, get(PATH, candidateCompany))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items[*].code").value(contains("TEST_AI")))
			.andExpect(jsonPath("$.data.updatedAt").isString())
			.andExpect(jsonPath("$.data.updatedBy").doesNotExist());
		replace(candidate, candidateCompany, "TEST_DATA").andExpect(status().isForbidden());

		// 비어 있어도 바꿀 수 없는 관리자 후보에게는 설정이 필요하다고 알리지 않는다
		jdbc.update("DELETE FROM company_interest_fields WHERE company_id = ?", candidateCompany);
		as(candidate, get(PATH, candidateCompany))
			.andExpect(jsonPath("$.data.items").isEmpty())
			.andExpect(jsonPath("$.data.selectionRequired").value(false));
	}

	@Test
	void 가입_승인_대기와_다른_기업_사용자는_조회할_수_없다() throws Exception {
		UUID pending = createUser("대기");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.requestToJoin(pending, companyId, false, Instant.now()));
		UUID otherAdmin = createUser("다른관리자");
		UUID otherCompany = createCompany();
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(otherAdmin, otherCompany, Instant.now()));

		as(pending, get(PATH, companyId)).andExpect(status().isForbidden());
		as(otherAdmin, get(PATH, companyId)).andExpect(status().isForbidden());
		replace(otherAdmin, "TEST_AI").andExpect(status().isForbidden());
	}

	@Test
	void 고른_적이_없으면_빈_목록이고_탈퇴한_변경자는_탈퇴한_회원으로_보인다() throws Exception {
		as(adminId, get(PATH, companyId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items").isEmpty())
			// 연결 회원에게 관심 분야를 골라야 한다고 알린다
			.andExpect(jsonPath("$.data.selectionRequired").value(true))
			.andExpect(jsonPath("$.data.updatedAt").doesNotExist())
			.andExpect(jsonPath("$.data.updatedBy").doesNotExist());
		assertThat(interestQuery.findCurrent(companyId).version()).isZero();

		UUID formerSelector = createUser("떠난사람");
		jdbc.update("""
			INSERT INTO company_interest_fields (company_id, business_field_id, selected_by_user_id, selected_at)
			VALUES (?, '00000000-0000-4000-8000-0000000000f1', ?, now())
			""", companyId, formerSelector);
		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
			formerSelector);

		as(adminId, get(PATH, companyId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.updatedBy.name").value(CompanyInterestService.WITHDRAWN_NAME))
			.andExpect(jsonPath("$.data.selectionRequired").value(false));
	}

	private ResultActions replace(UUID userId, String... codes) throws Exception {
		return replace(userId, companyId, codes);
	}

	private ResultActions replace(UUID userId, UUID company, String... codes) throws Exception {
		String json = String.join(",", List.of(codes).stream().map(code -> "\"" + code + "\"").toList());
		return as(userId, put(PATH, company).contentType(MediaType.APPLICATION_JSON)
			.content("{\"interestIndustries\":[" + json + "]}"));
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private int outboxCount() {
		return jdbc.queryForObject("""
			SELECT count(*) FROM company_outbox_events
			WHERE company_id = ? AND trigger_type = 'INTEREST_INDUSTRIES_CHANGED'
			""", Integer.class, companyId);
	}

	private UUID createUser(String name) {
		return users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", name, "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}

	private void insertMember(UUID userId, UUID company) {
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', false, now())
			""", IdGenerator.newId(), userId, company);
	}
}
