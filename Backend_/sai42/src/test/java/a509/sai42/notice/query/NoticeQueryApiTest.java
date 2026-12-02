package a509.sai42.notice.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 전체 공고 목록·기본 상세(7.1·7.2)를 실제 마이그레이션(002·003)에 테스트 데이터를 넣어 검증한다.
 * 다른 테스트의 공고와 섞이지 않도록 검색어(공고명 접두어)로 범위를 좁힌다. 003 해시·canonical 값은 테스트 전용이다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class NoticeQueryApiTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final Instant T = Instant.parse("2026-11-03T18:00:00Z");

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	JdbcTemplate jdbc;

	UUID userId;
	String prefix;

	@BeforeEach
	void setUp() {
		userId = users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
		prefix = "QRY" + UUID.randomUUID().toString().substring(0, 8);
	}

	@Test
	void 목록은_최신_FINALIZED_버전이_있는_공고만_공고_ID와_버전_ID를_구분해_돌려준다() throws Exception {
		UUID published = notice("A 게시", T, "FINALIZED", "ACTIVE", 1);
		UUID twoVersions = notice("B 두 버전", T.minusSeconds(60), "FINALIZED", "ACTIVE", 1);
		UUID latest = revision(twoVersions, 2, "FINALIZED", T.plusSeconds(60), "001");
		notice("C 초안만", T, "DRAFT", "ACTIVE", 1);
		UUID cancelled = notice("D 취소", null, "FINALIZED", "CANCELLED", 1);

		MvcResult result = list("keyword", prefix).andExpect(status().isOk())
			.andExpect(jsonPath("$.success").value(true)).andExpect(jsonPath("$.data.hasNext").value(false))
			.andExpect(jsonPath("$.data.nextCursor").doesNotExist()).andReturn();
		JsonNode items = JSON.readTree(result.getResponse().getContentAsString()).at("/data/items");

		assertThat(ids(items)).containsExactly(twoVersions, published, cancelled);
		JsonNode first = items.get(0);
		assertThat(first.get("noticeId").asText()).isEqualTo(twoVersions.toString());
		assertThat(first.get("currentVersionId").asText()).isEqualTo(latest.toString());
		assertThat(first.get("currentOrder").asText()).isEqualTo("001");
		assertThat(first.get("title").asText()).isEqualTo(prefix + " B 두 버전");
		assertThat(first.get("bidNoticeNumber").asText()).isNotBlank();
		assertThat(first.get("status").asText()).isEqualTo("UNKNOWN");
		assertThat(first.get("statusReason").asText()).isEqualTo("DEADLINE_UNDETERMINED");
		// 아직 계약·원천이 없는 항목은 null이다(임의 기본값 없음)
		for (String field : List.of("organization", "representativeDeadline", "amount", "oneLineSummary")) {
			assertThat(first.get(field).isNull()).as(field).isTrue();
		}
		// 정정 여부 v1: 공개 버전이 둘(차수 001)이면 true, 버전 하나·차수 000이면 false
		assertThat(first.get("corrected").asBoolean()).isTrue();
		assertThat(items.get(1).get("corrected").asBoolean()).isFalse();
		JsonNode last = items.get(2);
		assertThat(last.get("status").asText()).isEqualTo("CANCELLED");
		assertThat(last.get("statusReason").isNull()).isTrue();
	}

	@Test
	void 검색과_상태_필터() throws Exception {
		notice("검색 대상 알파", T, "FINALIZED", "ACTIVE", 1);
		notice("다른 베타", T, "FINALIZED", "ACTIVE", 1);
		UUID cancelled = notice("취소 감마", T, "FINALIZED", "CANCELLED", 1);

		MvcResult keyword = list("keyword", prefix + " 검색").andExpect(status().isOk()).andReturn();
		assertThat(ids(JSON.readTree(keyword.getResponse().getContentAsString()).at("/data/items"))).hasSize(1);

		MvcResult onlyCancelled = mockMvc.perform(get(NoticeQueryController.PATH).param("keyword", prefix)
			.param("status", "CANCELLED").header(DevAuthenticationFilter.HEADER, userId.toString()))
			.andExpect(status().isOk()).andReturn();
		assertThat(ids(JSON.readTree(onlyCancelled.getResponse().getContentAsString()).at("/data/items")))
			.containsExactly(cancelled);

		// 대표 마감이 미확정이라 OPEN·CLOSED는 아직 없다(UNKNOWN을 치환하지 않음)
		MvcResult open = mockMvc.perform(get(NoticeQueryController.PATH).param("keyword", prefix)
			.param("status", "OPEN", "CLOSED").header(DevAuthenticationFilter.HEADER, userId.toString()))
			.andExpect(status().isOk()).andReturn();
		assertThat(JSON.readTree(open.getResponse().getContentAsString()).at("/data/items")).isEmpty();

		// 상태 미지정 = UNKNOWN 포함 전체
		MvcResult all = list("keyword", prefix).andReturn();
		assertThat(JSON.readTree(all.getResponse().getContentAsString()).at("/data/items")).hasSize(3);
	}

	@Test
	void cursor는_정렬_키가_같거나_없는_항목에서도_중복_누락_없이_잇는다() throws Exception {
		Set<UUID> expected = new LinkedHashSet<>();
		expected.add(notice("p1", T.plusSeconds(300), "FINALIZED", "ACTIVE", 1));
		expected.add(notice("p2 same", T, "FINALIZED", "ACTIVE", 1));
		expected.add(notice("p3 same", T, "FINALIZED", "ACTIVE", 1));
		expected.add(notice("p4 same", T, "FINALIZED", "ACTIVE", 1));
		expected.add(notice("p5 null", null, "FINALIZED", "ACTIVE", 1));
		expected.add(notice("p6 null", null, "FINALIZED", "ACTIVE", 1));

		Paged paged = collectAll("PUBLISHED_DESC", 2);
		assertThat(paged.pages()).isEqualTo(3);
		assertThat(paged.ids()).hasSize(6).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(expected);
		// 게시 시각 늦은 순, 없는 항목은 마지막
		assertThat(paged.ids().getFirst()).isEqualTo(expected.iterator().next());
		assertThat(paged.ids().subList(4, 6)).containsExactlyInAnyOrderElementsOf(List.copyOf(expected).subList(4, 6));

		// 대표 마감·추정금액은 아직 전부 미확정(null 키)이라 null 키 경로만으로 잇는다
		for (String sort : List.of("DEADLINE_ASC", "AMOUNT_DESC")) {
			Paged nullKeys = collectAll(sort, 4);
			assertThat(nullKeys.pages()).as(sort).isEqualTo(2);
			assertThat(nullKeys.ids()).as(sort).hasSize(6).doesNotHaveDuplicates()
				.containsExactlyInAnyOrderElementsOf(expected);
		}
	}

	@Test
	void 잘못된_cursor와_다른_정렬의_cursor와_범위_밖_size는_거절한다() throws Exception {
		notice("c1", T, "FINALIZED", "ACTIVE", 1);
		notice("c2", T, "FINALIZED", "ACTIVE", 1);
		String cursor = JSON.readTree(mockMvc.perform(get(NoticeQueryController.PATH).param("keyword", prefix)
			.param("size", "1").header(DevAuthenticationFilter.HEADER, userId.toString())).andReturn()
			.getResponse().getContentAsString()).at("/data/nextCursor").asText();

		list("cursor", "not-base64!!").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("cursor"));
		mockMvc.perform(get(NoticeQueryController.PATH).param("keyword", prefix).param("sort", "AMOUNT_DESC")
			.param("cursor", cursor).header(DevAuthenticationFilter.HEADER, userId.toString()))
			.andExpect(status().isUnprocessableContent());
		list("size", "101").andExpect(status().isUnprocessableContent());
		list("size", "0").andExpect(status().isUnprocessableContent());
		list("keyword", "가".repeat(101)).andExpect(status().isUnprocessableContent());
		list("status", "ACTIVE").andExpect(status().isBadRequest());
	}

	@Test
	void 참가_가능_지역_필터는_시도와_하위_지역_제한_없음_확인_공고를_주고_미확인은_뺀다() throws Exception {
		UUID seoul = notice("r-seoul", T, "FINALIZED", "ACTIVE", 1);
		region(revisionId(seoul, 1), "1", "서울특별시");
		UUID suwon = notice("r-suwon", T, "FINALIZED", "ACTIVE", 1);
		region(revisionId(suwon, 1), "1", "경기도 수원시");
		UUID gangwonOld = notice("r-gangwon", T, "FINALIZED", "ACTIVE", 1);
		region(revisionId(gangwonOld, 1), "1", "강원도");
		UUID nationwide = notice("r-empty", T, "FINALIZED", "ACTIVE", 1);
		jdbc.update("""
			UPDATE opportunity_revision SET input_components_json = jsonb_set(input_components_json,
			    '{components,participation_region,status}', '"EMPTY"') WHERE id = ?
			""", revisionId(nationwide, 1));
		UUID unknown = notice("r-unknown", T, "FINALIZED", "ACTIVE", 1);

		assertThat(ids(regions("서울특별시"))).containsExactlyInAnyOrder(seoul, nationwide);
		assertThat(ids(regions("경기도"))).containsExactlyInAnyOrder(suwon, nationwide);
		// 원천 옛 이름(강원도)도 강원특별자치도로 본다
		assertThat(ids(regions("강원특별자치도"))).containsExactlyInAnyOrder(gangwonOld, nationwide);
		// 여러 값은 "또는"
		assertThat(ids(regions("서울특별시", "경기도"))).containsExactlyInAnyOrder(seoul, suwon, nationwide);
		// 지역 제한 여부를 모르는 공고는 추측하지 않고 뺀다
		assertThat(ids(regions("부산광역시"))).containsExactly(nationwide).doesNotContain(unknown);
		list("region", "경기").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("region"));
	}

	private JsonNode regions(String... values) throws Exception {
		MvcResult result = mockMvc.perform(get(NoticeQueryController.PATH).param("keyword", prefix).param("size", "100")
			.param("region", values).header(DevAuthenticationFilter.HEADER, userId.toString()))
			.andExpect(status().isOk()).andReturn();
		return JSON.readTree(result.getResponse().getContentAsString()).at("/data/items");
	}

	@Test
	void 잘못된_필터_값은_거절하고_마감_필터는_미확정_공고를_제외한다() throws Exception {
		notice("f1", T, "FINALIZED", "ACTIVE", 1);

		list("industry", "NOT_A_FIELD").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("industry"));
		list("industry", "IND_EDUCATION").andExpect(status().isUnprocessableContent());
		list("scope", "SOMETHING").andExpect(status().isBadRequest());
		list("region", "서울").andExpect(status().isUnprocessableContent());
		MvcResult byDeadline = mockMvc.perform(get(NoticeQueryController.PATH).param("keyword", prefix)
			.param("deadlineFrom", "2026-11-01").param("deadlineTo", "2026-12-31")
			.header(DevAuthenticationFilter.HEADER, userId.toString())).andExpect(status().isOk()).andReturn();
		assertThat(JSON.readTree(byDeadline.getResponse().getContentAsString()).at("/data/items")).isEmpty();
		mockMvc.perform(get(NoticeQueryController.PATH).param("deadlineFrom", "2026-12-31").param("deadlineTo", "2026-11-01")
			.header(DevAuthenticationFilter.HEADER, userId.toString())).andExpect(status().isUnprocessableContent());
	}

	@Test
	void 기관은_현재_버전의_공고기관_원문_이름이고_추정금액은_추정가격이며_다른_종류로_대체하지_않는다() throws Exception {
		UUID full = notice("기관 금액", T, "FINALIZED", "ACTIVE", 1);
		UUID oldRevision = revisionId(full, 1);
		organization(oldRevision, "NOTICE_AGENCY", "옛 공고기관", "/ntceInsttCd");
		amount(oldRevision, "ESTIMATED_PRICE", "1", "/presmptPrce");
		UUID current = revision(full, 2, "FINALIZED", T.plusSeconds(10), "001");
		organization(current, "NOTICE_AGENCY", "OO공사", "/ntceInsttCd");
		organization(current, "DEMAND_AGENCY", "수요기관", "/dminsttCd");
		amount(current, "ESTIMATED_PRICE", "500000000", "/presmptPrce");
		amount(current, "ALLOCATED_BUDGET", "900000000", "/asignBdgtAmt");
		amount(current, "VAT", "50000000", "/VAT");
		UUID onlyOthers = notice("다른 종류만", T.minusSeconds(10), "FINALIZED", "ACTIVE", 1);
		organization(revisionId(onlyOthers, 1), "DEMAND_AGENCY", "수요기관만", "/dminsttCd");
		amount(revisionId(onlyOthers, 1), "ALLOCATED_BUDGET", "700000000", "/asignBdgtAmt");
		UUID fractional = notice("소수 금액", T.minusSeconds(20), "FINALIZED", "ACTIVE", 1);
		amount(revisionId(fractional, 1), "ESTIMATED_PRICE", "1000.5", "/presmptPrce");

		detail(full).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.organization").value("OO공사"))
			.andExpect(jsonPath("$.data.amount.value").value(500000000))
			// 원천이 통화를 주지 않았어도(025 currency NULL) 나라장터 출처는 응답에서 KRW(BE3 11-12 합의, 저장 값은 그대로)
			.andExpect(jsonPath("$.data.amount.currency").value("KRW"));
		detail(onlyOthers).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.organization").value((Object) null))
			.andExpect(jsonPath("$.data.amount").value((Object) null));
		detail(fractional).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount").value((Object) null));

		MvcResult result = list("sort", "AMOUNT_DESC").andExpect(status().isOk()).andReturn();
		JsonNode items = JSON.readTree(result.getResponse().getContentAsString()).at("/data/items");
		// 추정가격 큰 순, 추정가격 없는 공고는 뒤(NULLS LAST)
		assertThat(ids(items)).containsExactly(full, fractional, onlyOthers);
		assertThat(items.get(0).get("organization").asText()).isEqualTo("OO공사");
		assertThat(items.get(0).at("/amount/value").asLong()).isEqualTo(500000000L);
		assertThat(items.get(2).get("organization").isNull()).isTrue();
	}

	@Test
	void 상세는_현재_공개_버전으로_응답하고_없는_공고는_404_공개_버전_없는_공고는_409다() throws Exception {
		UUID noticeId = notice("상세", T, "FINALIZED", "ACTIVE", 1);
		UUID v2 = revision(noticeId, 2, "FINALIZED", T.plusSeconds(10), "001");
		revision(noticeId, 3, "DRAFT", T.plusSeconds(20), "002");
		UUID draftOnly = notice("초안만", T, "DRAFT", "ACTIVE", 1);
		UUID cancelled = notice("취소 상세", T, "FINALIZED", "CANCELLED", 1);

		detail(noticeId).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.noticeId").value(noticeId.toString()))
			.andExpect(jsonPath("$.data.currentVersionId").value(v2.toString()))
			.andExpect(jsonPath("$.data.currentOrder").value("001"))
			.andExpect(jsonPath("$.data.title").value(prefix + " 상세"))
			.andExpect(jsonPath("$.data.status").value("UNKNOWN"))
			.andExpect(jsonPath("$.data.statusReason").value("DEADLINE_UNDETERMINED"))
			.andExpect(jsonPath("$.data.oneLineSummary").value((Object) null))
			// 기본 요약: 채택이 없으면 과업은 빈 배열, 원문이 없으면 계약·입찰 방식은 null, purpose는 원천 미정이라 null
			.andExpect(jsonPath("$.data.basicSummary.purpose").value((Object) null))
			.andExpect(jsonPath("$.data.basicSummary.majorTasks").isEmpty())
			.andExpect(jsonPath("$.data.basicSummary.contractMethod").value((Object) null))
			.andExpect(jsonPath("$.data.basicSummary.submissionMethod").value((Object) null))
			.andExpect(jsonPath("$.data.amount").value((Object) null))
			.andExpect(jsonPath("$.data.representativeDeadline").value((Object) null))
			.andExpect(jsonPath("$.data.schedules").isEmpty())
			.andExpect(jsonPath("$.data.restrictions").isEmpty())
			.andExpect(jsonPath("$.data.jointContract.available").value(false))
			.andExpect(jsonPath("$.data.bidInfo.available").value(false))
			.andExpect(jsonPath("$.data.originalUrl").value((Object) null))
			.andExpect(jsonPath("$.data.applicationUnits").isEmpty())
			.andExpect(jsonPath("$.data.updatedAt").isString());
		detail(cancelled).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("CANCELLED"));
		detail(IdGenerator.newId()).andExpect(status().isNotFound())
			.andExpect(jsonPath("$.error.code").value("RESOURCE_NOT_FOUND"));
		detail(draftOnly).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
	}

	@Test
	void 신청_단위_ID는_목록에_나오지_않고_상세는_404다() throws Exception {
		UUID announcement = notice("통합 공고", T, "FINALIZED", "ACTIVE", 1);
		UUID unit = applicationUnit("신청 단위");

		MvcResult result = list("keyword", prefix).andExpect(status().isOk()).andReturn();
		assertThat(ids(JSON.readTree(result.getResponse().getContentAsString()).at("/data/items")))
			.containsExactly(announcement);
		detail(unit).andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("RESOURCE_NOT_FOUND"));
		// 부모 연결이 없는 신청 단위는 어느 공고의 applicationUnits에도 나오지 않는다(임의로 붙이지 않음)
		detail(announcement).andExpect(status().isOk()).andExpect(jsonPath("$.data.applicationUnits").isEmpty());
	}

	@Test
	void 상세는_공고에_연결된_FINALIZED_신청_단위를_모두_돌려주고_고르거나_만들지_않는다() throws Exception {
		UUID announcement = notice("연결 공고", T, "FINALIZED", "ACTIVE", 1);
		UUID oldRevision = revisionId(announcement, 1);
		UUID currentRevision = revision(announcement, 2, "FINALIZED", T.plusSeconds(10), "001");
		UUID b = linkedUnit("단위 B", "DEFAULT", "ACTIVE", "FINALIZED", currentRevision);
		UUID a = linkedUnit("단위 A", "CLS:1", "CANCELLED", "FINALIZED", oldRevision);
		linkedUnit("초안 단위", "C", "ACTIVE", "DRAFT", currentRevision);
		UUID other = notice("다른 공고", T, "FINALIZED", "ACTIVE", 1);
		linkedUnit("다른 공고 단위", "A", "ACTIVE", "FINALIZED", revisionId(other, 1));

		detail(announcement).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.noticeId").value(announcement.toString()))
			.andExpect(jsonPath("$.data.applicationUnits.length()").value(2))
			.andExpect(jsonPath("$.data.applicationUnits[0].applicationUnitId").value(a.toString()))
			.andExpect(jsonPath("$.data.applicationUnits[0].sourceUnitKey").value("CLS:1"))
			.andExpect(jsonPath("$.data.applicationUnits[0].bidClassificationNo").value("1"))
			.andExpect(jsonPath("$.data.applicationUnits[0].defaultUnit").value(false))
			.andExpect(jsonPath("$.data.applicationUnits[0].cancelled").value(true))
			.andExpect(jsonPath("$.data.applicationUnits[0].currentVersionId").value(revisionId(a, 1).toString()))
			.andExpect(jsonPath("$.data.applicationUnits[1].applicationUnitId").value(b.toString()))
			.andExpect(jsonPath("$.data.applicationUnits[1].title").value(prefix + " 단위 B"))
			.andExpect(jsonPath("$.data.applicationUnits[1].bidClassificationNo").doesNotExist())
			.andExpect(jsonPath("$.data.applicationUnits[1].defaultUnit").value(true))
			.andExpect(jsonPath("$.data.applicationUnits[1].cancelled").value(false));
		// 신청 단위는 목록에 나오지 않는다
		MvcResult result = list("keyword", prefix).andExpect(status().isOk()).andReturn();
		assertThat(ids(JSON.readTree(result.getResponse().getContentAsString()).at("/data/items")))
			.containsExactlyInAnyOrder(announcement, other);
	}

	/** 부모 공고 버전에 연결된 신청 단위(002 APPLICATION_UNIT + 003 parent_opportunity_revision_id). */
	private UUID linkedUnit(String title, String unitKey, String recordStatus, String revisionStatus,
		UUID parentRevisionId) {
		UUID id = IdGenerator.newId();
		String key = "R26" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, ?, 'PROCUREMENT', 'APPLICATION_UNIT', ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), recordStatus, key, unitKey);
		UUID revision = insertRevision(id, 1, revisionStatus, T, "000", prefix + " " + title);
		jdbc.update("UPDATE opportunity_revision SET parent_opportunity_revision_id = ? WHERE id = ?", parentRevisionId,
			revision);
		return id;
	}

	@Test
	void 상세_restrictions는_면허_그룹을_번호_순으로_지역을_마지막_그룹으로_준다() throws Exception {
		UUID noticeId = notice("제한 조건", T, "FINALIZED", "ACTIVE", 1);
		UUID revision = revisionId(noticeId, 1);
		// 숫자 순 정렬 확인: 그룹 10이 그룹 2 뒤
		UUID g10 = licenseGroup(revision, "10", false);
		UUID g2 = licenseGroup(revision, "2", false);
		UUID g2l1 = licenseLimit(g2, "1", "판매사업/4617");
		industry(g2l1, 0, "판매사업", "4617", "SUCCEEDED", "판매사업/4617", "license");
		industry(g2l1, 1, "충전사업", "4615", "SUCCEEDED", "충전사업/4615", "permitted/1");
		UUID g10l1 = licenseLimit(g10, "1", "형식다름");
		industry(g10l1, 0, null, null, "FAILED", "형식다름", "license");
		region(revision, "2", "서울특별시");
		region(revision, "10", "부산광역시");
		region(revision, "1", "광주광역시");

		detail(noticeId).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.restrictions.length()").value(3))
			.andExpect(jsonPath("$.data.restrictions[0].type").value("LICENSE"))
			.andExpect(jsonPath("$.data.restrictions[0].groupId").value("license/2"))
			.andExpect(jsonPath("$.data.restrictions[0].operatorWithinGroup").value("OR"))
			.andExpect(jsonPath("$.data.restrictions[0].reviewRequired").value(false))
			.andExpect(jsonPath("$.data.restrictions[0].apiOperation").value("getBidPblancListInfoLicenseLimit"))
			.andExpect(jsonPath("$.data.restrictions[0].items[0].limitNo").value("1"))
			.andExpect(jsonPath("$.data.restrictions[0].items[0].name").value("판매사업"))
			.andExpect(jsonPath("$.data.restrictions[0].items[0].code").value("4617"))
			.andExpect(jsonPath("$.data.restrictions[0].items[0].raw").value("판매사업/4617"))
			.andExpect(jsonPath("$.data.restrictions[0].items[1].name").value("충전사업"))
			// 원문을 나누지 못한 항목이 있으면 그룹 전체가 확인 필요
			.andExpect(jsonPath("$.data.restrictions[1].groupId").value("license/10"))
			.andExpect(jsonPath("$.data.restrictions[1].reviewRequired").value(true))
			.andExpect(jsonPath("$.data.restrictions[1].items[0].name").value((Object) null))
			.andExpect(jsonPath("$.data.restrictions[1].items[0].parseStatus").value("FAILED"))
			.andExpect(jsonPath("$.data.restrictions[2].type").value("REGION"))
			.andExpect(jsonPath("$.data.restrictions[2].groupId").value("region"))
			.andExpect(jsonPath("$.data.restrictions[2].apiOperation").value("getBidPblancListInfoPrtcptPsblRgn"))
			.andExpect(jsonPath("$.data.restrictions[2].items[*].name").value(
				org.hamcrest.Matchers.contains("광주광역시", "서울특별시", "부산광역시")))
			.andExpect(jsonPath("$.data.restrictions[2].items[0].limitNo").value((Object) null))
			.andExpect(jsonPath("$.data.restrictions[2].items[0].code").value((Object) null));
	}

	@Test
	void 상세_baseAmounts는_분류_번호_순으로_기초금액과_예비가격_범위를_준다() throws Exception {
		UUID noticeId = notice("기초금액", T, "FINALIZED", "ACTIVE", 1);
		UUID revision = revisionId(noticeId, 1);
		baseAmount(revision, "10", "5000000", new java.math.BigDecimal("5000000"), null, null);
		baseAmount(revision, "0", "109352720", new java.math.BigDecimal("109352720"), new java.math.BigDecimal("-3.000000"),
			new java.math.BigDecimal("3.000000"));
		baseAmount(revision, "2", "1,000원", null, null, null);

		detail(noticeId).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.baseAmounts.length()").value(3))
			.andExpect(jsonPath("$.data.baseAmounts[0].classificationNo").value("0"))
			.andExpect(jsonPath("$.data.baseAmounts[0].amount.value").value(109352720))
			.andExpect(jsonPath("$.data.baseAmounts[0].amount.currency").value("KRW"))
			.andExpect(jsonPath("$.data.baseAmounts[0].raw").value("109352720"))
			.andExpect(jsonPath("$.data.baseAmounts[0].openedAt").isString())
			.andExpect(jsonPath("$.data.baseAmounts[0].reservePriceRange.minRate").value(-3))
			.andExpect(jsonPath("$.data.baseAmounts[0].reservePriceRange.maxRate").value(3))
			.andExpect(jsonPath("$.data.baseAmounts[1].classificationNo").value("2"))
			.andExpect(jsonPath("$.data.baseAmounts[1].amount").value((Object) null))
			.andExpect(jsonPath("$.data.baseAmounts[1].raw").value("1,000원"))
			.andExpect(jsonPath("$.data.baseAmounts[2].classificationNo").value("10"))
			.andExpect(jsonPath("$.data.baseAmounts[2].reservePriceRange").value((Object) null))
			// 추정가격(amount)과 섞지 않는다
			.andExpect(jsonPath("$.data.amount").value((Object) null));
	}

	private void baseAmount(UUID revisionId, String classification, String raw, java.math.BigDecimal amount,
		java.math.BigDecimal rateMin, java.math.BigDecimal rateMax) {
		jdbc.update("""
			INSERT INTO notice_base_amount (id, opportunity_revision_id, bid_classification_no, base_amount, base_amount_raw,
			                                opened_at, reserve_rate_min, reserve_rate_max, canonical_item_id)
			VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
			""", IdGenerator.newId(), revisionId, classification, amount, raw, Timestamp.from(T), rateMin, rateMax,
			"base_amount/" + classification);
	}

	private UUID licenseGroup(UUID revisionId, String groupNo, boolean review) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO notice_license_limit_group (id, opportunity_revision_id, source_group_no, logical_operator,
			                                        review_required, canonical_item_id)
			VALUES (?, ?, ?, 'OR', ?, ?)
			""", id, revisionId, groupNo, review, "license/" + groupNo);
		return id;
	}

	private UUID licenseLimit(UUID groupId, String limitNo, String name) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO notice_license_limit (id, notice_license_limit_group_id, source_limit_no, license_limit_name,
			                                  canonical_item_id)
			VALUES (?, ?, ?, ?, ?)
			""", id, groupId, limitNo, name, "license/x/" + limitNo);
		return id;
	}

	private void industry(UUID limitId, int order, String name, String code, String status, String raw, String itemId) {
		jdbc.update("""
			INSERT INTO notice_allowed_industry (id, notice_license_limit_id, item_order, industry_code, industry_name,
			                                     parse_status, source_token, canonical_item_id)
			VALUES (?, ?, ?, ?, ?, ?, ?, ?)
			""", IdGenerator.newId(), limitId, order, code, name, status, raw, itemId);
	}

	private void region(UUID revisionId, String limitNo, String name) {
		jdbc.update("""
			INSERT INTO notice_region_limit (id, opportunity_revision_id, source_limit_no, region_name, parse_status,
			                                 canonical_item_id)
			VALUES (?, ?, ?, ?, 'SUCCEEDED', ?)
			""", IdGenerator.newId(), revisionId, limitNo, name, "region/" + limitNo);
	}

	@Test
	void 등록되지_않은_사용자와_탈퇴한_계정은_401이다() throws Exception {
		notice("권한", T, "FINALIZED", "ACTIVE", 1);

		mockMvc.perform(get(NoticeQueryController.PATH).header(DevAuthenticationFilter.HEADER, IdGenerator.newId().toString()))
			.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("AUTHENTICATION_REQUIRED"));
		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", userId);
		list("keyword", prefix).andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.error.code").value("AUTHENTICATION_REQUIRED"));
		detail(IdGenerator.newId()).andExpect(status().isUnauthorized());
	}

	@Test
	void 인증_없는_요청은_401이다() throws Exception {
		mockMvc.perform(get(NoticeQueryController.PATH)).andExpect(status().isUnauthorized());
		mockMvc.perform(get(NoticeQueryController.PATH + "/" + IdGenerator.newId())).andExpect(status().isUnauthorized());
	}

	@Test
	void 범위와_관심_분야_필터는_124_분류로_거르고_분류되지_않은_공고는_뺀다() throws Exception {
		UUID chatbot = notice("챗봇", T, "FINALIZED", "ACTIVE", 1);
		UUID aiOnly = notice("AI 일반", T, "FINALIZED", "ACTIVE", 1);
		UUID out = notice("청소 용역", T, "FINALIZED", "ACTIVE", 1);
		notice("미분류", T, "FINALIZED", "ACTIVE", 1);
		classify(chatbot, "IN_SERVICE_SCOPE", "[{\"code\":\"AI_CHATBOT\",\"parentCode\":\"AI\",\"level\":\"DETAIL\"}]");
		classify(aiOnly, "IN_SERVICE_SCOPE", "[{\"code\":\"AI\",\"parentCode\":null,\"level\":\"GROUP_ONLY\"}]");
		classify(out, "OUT_OF_SERVICE_SCOPE", "[]");

		assertThat(ids(list("scope", "IN_SERVICE_SCOPE"))).containsExactlyInAnyOrder(chatbot, aiOnly);
		assertThat(ids(list("scope", "OUT_OF_SERVICE_SCOPE"))).containsExactly(out);
		// 세부 선택: 같은 세부 + 그 그룹만 판단된 공고
		assertThat(ids(list("industry", "AI_CHATBOT"))).containsExactlyInAnyOrder(chatbot, aiOnly);
		// 그룹 선택: 그 그룹의 세부 + 그룹만
		assertThat(ids(list("industry", "AI"))).containsExactlyInAnyOrder(chatbot, aiOnly);
		// 형제 세부는 맞지 않고, 그룹만 판단된 공고는 맞는다
		assertThat(ids(list("industry", "AI_VISION"))).containsExactly(aiOnly);
		assertThat(ids(list("industry", "SW_SI"))).isEmpty();
	}

	@Test
	void 상세는_서비스_범위_분류와_제외_사유를_주고_분류_전이면_null이다() throws Exception {
		UUID out = notice("청소 용역", T, "FINALIZED", "ACTIVE", 1);
		UUID chatbot = notice("챗봇 구축", T, "FINALIZED", "ACTIVE", 1);
		UUID unclassified = notice("미분류", T, "FINALIZED", "ACTIVE", 1);
		jdbc.update("""
			INSERT INTO opportunity_classifications (id, opportunity_revision_id, scope_status, business_field_codes_json,
			                                         classification_reason, basis_refs_json, rules_version, canonical_path)
			SELECT ?, r.id, 'OUT_OF_SERVICE_SCOPE', '[]'::jsonb, '정보화·AI 관련 단어 없음', '[]'::jsonb, 'scope/v1',
			       'classification/TECH_SCOPE'
			FROM opportunity_revision r WHERE r.opportunity_id = ?
			""", IdGenerator.newId(), out);
		classify(chatbot, "IN_SERVICE_SCOPE",
			"[{\"code\":\"AI_CHATBOT\",\"parentCode\":\"AI\",\"level\":\"DETAIL\"},{\"code\":\"SW_SI\",\"parentCode\":\"SW\",\"level\":\"DETAIL\"}]");

		detail(out).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.serviceScope.status").value("OUT_OF_SERVICE_SCOPE"))
			.andExpect(jsonPath("$.data.serviceScope.reason").value("정보화·AI 관련 단어 없음"))
			.andExpect(jsonPath("$.data.serviceScope.businessFieldCodes").isEmpty())
			.andExpect(jsonPath("$.data.serviceScope.rulesVersion").value("scope/v1"));
		detail(chatbot).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.serviceScope.status").value("IN_SERVICE_SCOPE"))
			.andExpect(jsonPath("$.data.serviceScope.businessFieldCodes[0]").value("AI_CHATBOT"))
			.andExpect(jsonPath("$.data.serviceScope.businessFieldCodes[1]").value("SW_SI"));
		detail(unclassified).andExpect(status().isOk()).andExpect(jsonPath("$.data.serviceScope").doesNotExist());

		// 목록에도 같은 값(FE 목록의 "분야 분류 전"·범위 표시)
		JsonNode items = JSON.readTree(list("keyword", prefix).andExpect(status().isOk()).andReturn().getResponse()
			.getContentAsString()).at("/data/items");
		java.util.Map<String, JsonNode> byId = new java.util.HashMap<>();
		items.forEach(i -> byId.put(i.get("noticeId").asText(), i));
		assertThat(byId.get(out.toString()).at("/serviceScope/status").asText()).isEqualTo("OUT_OF_SERVICE_SCOPE");
		assertThat(byId.get(chatbot.toString()).at("/serviceScope/businessFieldCodes/0").asText()).isEqualTo("AI_CHATBOT");
		assertThat(byId.get(unclassified.toString()).get("serviceScope").isNull()).isTrue();
	}

	@Test
	void 원문_접근은_URL이_없어도_공고_번호와_차수_공고명으로_대체_확인_정보를_준다() throws Exception {
		UUID noticeId = notice("원문 없는 공고", T, "FINALIZED", "ACTIVE", 1);
		String noticeNo = jdbc.queryForObject("SELECT notice_no FROM opportunity WHERE id = ?", String.class, noticeId);

		mockMvc.perform(get("/api/v1/notices/" + noticeId + "/original-access")
				.header(DevAuthenticationFilter.HEADER, userId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.sourceUrl").doesNotExist())
			.andExpect(jsonPath("$.data.bidNoticeNumber").value(noticeNo))
			.andExpect(jsonPath("$.data.noticeOrder").value("000"))
			.andExpect(jsonPath("$.data.title").value(prefix + " 원문 없는 공고"));
	}

	private List<UUID> ids(ResultActions result) throws Exception {
		JsonNode items = JSON.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
			.at("/data/items");
		List<UUID> ids = new ArrayList<>();
		items.forEach(item -> ids.add(UUID.fromString(item.get("noticeId").asText())));
		return ids;
	}

	private void classify(UUID noticeId, String scope, String codes) {
		jdbc.update("""
			INSERT INTO opportunity_classifications (id, opportunity_revision_id, scope_status, business_field_codes_json,
			                                         classification_reason, basis_refs_json, rules_version, canonical_path)
			SELECT ?, r.id, ?, CAST(? AS jsonb), 'test', '[]'::jsonb, 'test', 'classification/TECH_SCOPE'
			FROM opportunity_revision r WHERE r.opportunity_id = ?
			""", IdGenerator.newId(), scope, codes, noticeId);
	}

	private ResultActions list(String param, String value) throws Exception {
		var request = get(NoticeQueryController.PATH).header(DevAuthenticationFilter.HEADER, userId.toString());
		if (!"keyword".equals(param)) {
			request.param("keyword", prefix);
		}
		return mockMvc.perform(request.param(param, value));
	}

	private ResultActions detail(UUID noticeId) throws Exception {
		return mockMvc.perform(get(NoticeQueryController.PATH + "/" + noticeId)
			.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private UUID revisionId(UUID noticeId, long revisionNo) {
		return jdbc.queryForObject("SELECT id FROM opportunity_revision WHERE opportunity_id = ? AND revision_no = ?",
			UUID.class, noticeId, revisionNo);
	}

	/** 024 기관(원장 연결 없이 원문 이름만). */
	private void organization(UUID revisionId, String role, String name, String itemId) {
		jdbc.update("""
			INSERT INTO notice_organization (id, opportunity_revision_id, role, source_organization_name, canonical_item_id)
			VALUES (?, ?, ?, ?, ?)
			""", IdGenerator.newId(), revisionId, role, name, itemId);
	}

	/** 025 금액(원천이 통화를 주지 않아 currency NULL). */
	private void amount(UUID revisionId, String type, String value, String itemId) {
		jdbc.update("""
			INSERT INTO notice_amount (id, opportunity_revision_id, amount_type, amount, amount_raw, canonical_item_id)
			VALUES (?, ?, ?, CAST(? AS numeric), ?, ?)
			""", IdGenerator.newId(), revisionId, type, value, value, itemId);
	}

	private static List<UUID> ids(JsonNode items) {
		List<UUID> ids = new ArrayList<>();
		items.forEach(item -> ids.add(UUID.fromString(item.get("noticeId").asText())));
		return ids;
	}

	/** 002 공고 + 003 버전 1건. publishedAt이 null이면 게시 시각 없음. */
	private UUID notice(String title, Instant publishedAt, String revisionStatus, String recordStatus, long revisionNo) {
		UUID id = IdGenerator.newId();
		String noticeNo = "R26" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, ?, 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, noticeNo, Timestamp.from(T), Timestamp.from(T), recordStatus, noticeNo);
		insertRevision(id, revisionNo, revisionStatus, publishedAt, "000", prefix + " " + title);
		return id;
	}

	/** 정렬·크기로 첫 페이지부터 cursor를 따라 끝까지 모은다. */
	private Paged collectAll(String sort, int size) throws Exception {
		List<UUID> collected = new ArrayList<>();
		String cursor = null;
		int pages = 0;
		do {
			var request = get(NoticeQueryController.PATH).param("keyword", prefix).param("size", String.valueOf(size))
				.param("sort", sort).header(DevAuthenticationFilter.HEADER, userId.toString());
			if (cursor != null) {
				request.param("cursor", cursor);
			}
			JsonNode data = JSON.readTree(mockMvc.perform(request).andExpect(status().isOk()).andReturn()
				.getResponse().getContentAsString()).get("data");
			collected.addAll(ids(data.get("items")));
			cursor = data.get("hasNext").asBoolean() ? data.get("nextCursor").asText() : null;
			pages++;
		} while (cursor != null);
		return new Paged(pages, collected);
	}

	private record Paged(int pages, List<UUID> ids) {
	}

	/** 002 신청 단위(APPLICATION_UNIT) + FINALIZED 003 1건. 7.1·7.2 대상이 아니다. */
	private UUID applicationUnit(String title) {
		UUID id = IdGenerator.newId();
		String key = "R26" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'APPLICATION_UNIT', ?, 'unit-1')
			""", id, key, Timestamp.from(T), Timestamp.from(T), key);
		insertRevision(id, 1, "FINALIZED", T, "000", prefix + " " + title);
		return id;
	}

	private UUID revision(UUID noticeId, long revisionNo, String revisionStatus, Instant publishedAt, String order) {
		String title = jdbc.queryForObject(
			"SELECT notice_title FROM opportunity_revision WHERE opportunity_id = ? ORDER BY revision_no LIMIT 1",
			String.class, noticeId);
		return insertRevision(noticeId, revisionNo, revisionStatus, publishedAt, order, title);
	}

	private UUID insertRevision(UUID noticeId, long revisionNo, String revisionStatus, Instant publishedAt, String order,
		String title) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    notice_published_at, schema_version, structure_version, input_hash, canonical_hash, canonical_payload,
			    input_source_refs_json, input_components_json, quality_state_json, overall_status, current_transition_seq,
			    history_completeness, revision_status, finalized_at)
			VALUES (?, ?, ?, ?, ?, ?, 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?)
			""", id, noticeId, revisionNo, order, title, publishedAt == null ? null : Timestamp.from(publishedAt),
			"in-" + id, "cn-" + id, revisionStatus, "FINALIZED".equals(revisionStatus) ? Timestamp.from(T) : null);
		return id;
	}
}
