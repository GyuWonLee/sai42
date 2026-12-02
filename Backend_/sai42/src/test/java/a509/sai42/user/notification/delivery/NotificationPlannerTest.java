package a509.sai42.user.notification.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.CursorPage;
import a509.sai42.notice.preparation.PreparationService;
import a509.sai42.notice.preparation.PreparationViews.Summary;
import a509.sai42.notice.query.NoticeViews.RepresentativeDeadline;
import a509.sai42.notice.saved.SavedNoticeService;
import a509.sai42.notice.saved.SavedNoticeViews.NoticeSummary;
import a509.sai42.notice.saved.SavedNoticeViews.SavedItem;
import a509.sai42.notice.status.NoticeStatus;
import a509.sai42.recommendation.dto.response.RecommendationCardResponse;
import a509.sai42.recommendation.service.RecommendationListQueryService;
import a509.sai42.support.IntegrationTest;

/**
 * 알림 예약(NTF-002, ERD 147). 받을 사람·설정·동의·발송 기록·공고 행은 실제 DB, 추천·저장·준비 목록(`notice`·`recommendation`)은 가짜로 돌려준다.
 * 기준 시각은 2026-11-10 09:30(서울), 아침 시각 09:00, 마감 N일 = 3.
 */
@IntegrationTest
class NotificationPlannerTest {

	private static final Instant NOW = Instant.parse("2026-11-10T00:30:00Z");

	@Autowired
	NotificationPlanner planner;

	@Autowired
	JdbcTemplate jdbc;

	@MockitoBean
	RecommendationListQueryService recommendations;

	@MockitoBean
	SavedNoticeService savedNotices;

	@MockitoBean
	PreparationService preparations;

	private UUID policy;
	private UUID company;
	private UUID user;

	@BeforeEach
	void setUp() {
		policy = insertEmailPolicy();
		company = insertCompany();
		// 따로 정하지 않으면 추천 없음
		when(recommendations.get(any(), any(), any(), any(), anyInt())).thenReturn(new CursorPage<>(List.of(), null, false));
		user = recipient(true, true, true);
	}

	@Test
	void 아침_요약은_고른_시각이_지나야_하루_한_번_상위_3개와_전체_개수로_만든다() {
		List<RecommendationCardResponse> cards = IntStream.range(0, 5).mapToObj(i -> card()).toList();
		when(recommendations.get(eq(user), eq(company), any(), isNull(), eq(100)))
			.thenReturn(new CursorPage<>(cards, null, false));

		planner.planDue(NOW.minus(Duration.ofMinutes(31)));
		assertThat(rows("MORNING_DIGEST")).isEmpty();

		planner.planDue(NOW);
		planner.planDue(NOW.plus(Duration.ofMinutes(30)));

		List<Map<String, Object>> digests = rows("MORNING_DIGEST");
		assertThat(digests).hasSize(1);
		assertThat(digests.getFirst()).containsEntry("company_id", company)
			.containsEntry("deduplication_key", "MORNING_DIGEST:" + user + ":2026-11-10").containsEntry("status", "QUEUED");
		String payload = (String)digests.getFirst().get("payload");
		assertThat(payload).contains(cards.get(0).noticeId().toString(), cards.get(2).noticeId().toString())
			.doesNotContain(cards.get(3).noticeId().toString()).contains("\"totalCount\": 5");
		// 오늘 것이 이미 있으면 추천을 다시 읽지 않는다(첫 실행에서 요약 1번 + 카드 내용 1번)
		verify(recommendations, times(2)).get(eq(user), eq(company), any(), isNull(), eq(100));
	}

	@Test
	void 아침_요약은_숨긴_공고를_빼고_상위와_개수를_센다() {
		Notice hiddenNotice = insertNotice(NOW.minus(Duration.ofDays(5)));
		Notice first = insertNotice(NOW.minus(Duration.ofDays(5)));
		Notice second = insertNotice(NOW.minus(Duration.ofDays(5)));
		hide(hiddenNotice);
		when(recommendations.get(eq(user), eq(company), any(), isNull(), eq(100)))
			.thenReturn(new CursorPage<>(List.of(card(hiddenNotice.id()), card(first.id()), card(second.id())), null,
				false));

		planner.planDue(NOW);

		String payload = (String)rows("MORNING_DIGEST").getFirst().get("payload");
		assertThat(payload).doesNotContain(hiddenNotice.id().toString()).contains(first.id().toString(),
			second.id().toString()).contains("\"totalCount\": 2");
	}

	@Test
	void 첫_페이지가_모두_숨긴_공고여도_다음_페이지의_추천으로_아침_요약을_만든다() {
		Notice hiddenA = insertNotice(NOW.minus(Duration.ofDays(5)));
		Notice hiddenB = insertNotice(NOW.minus(Duration.ofDays(5)));
		Notice visible = insertNotice(NOW.minus(Duration.ofDays(5)));
		hide(hiddenA);
		hide(hiddenB);
		when(recommendations.get(eq(user), eq(company), any(), isNull(), eq(100)))
			.thenReturn(new CursorPage<>(List.of(card(hiddenA.id()), card(hiddenB.id())), "page-2", true));
		when(recommendations.get(eq(user), eq(company), any(), eq("page-2"), eq(100)))
			.thenReturn(new CursorPage<>(List.of(card(visible.id())), null, false));

		planner.planDue(NOW);

		assertThat(rows("MORNING_DIGEST")).singleElement().satisfies(row -> {
			assertThat(row).containsEntry("status", "QUEUED");
			assertThat((String)row.get("payload")).contains(visible.id().toString()).contains("\"totalCount\": 1")
				.doesNotContain(hiddenA.id().toString());
		});
	}

	@Test
	void 숨긴_공고는_마감_정정_알림에서_뺀다() {
		Notice hiddenSaved = insertNotice(NOW.minus(Duration.ofHours(1)));
		Notice hiddenPrepared = insertNotice(NOW.minus(Duration.ofHours(1)));
		Instant deadline = Instant.parse("2026-11-12T09:00:00Z");
		saved(List.of(savedItem(hiddenSaved, NoticeStatus.OPEN, deadline, true, NOW.minus(Duration.ofDays(1)), true)));
		when(preparations.list(user, company, null)).thenReturn(List.of(
			preparation(hiddenPrepared, deadline, NOW.minus(Duration.ofDays(1)), "IN_PROGRESS", true)));

		planner.planDue(NOW);

		assertThat(rows("DEADLINE_ALERT")).isEmpty();
		assertThat(rows("NOTICE_CORRECTION")).isEmpty();
	}

	@Test
	void 추천이_없으면_아침_요약을_취소로_남기고_그날은_추천을_다시_읽지_않는다() {
		planner.planDue(NOW);
		planner.planDue(NOW.plus(Duration.ofMinutes(30)));

		assertThat(rows("MORNING_DIGEST")).singleElement().satisfies(row -> assertThat(row)
			.containsEntry("status", "CANCELLED").containsEntry("company_id", null));
		assertThat(jdbc.queryForObject("""
			SELECT last_error FROM notification_deliveries WHERE user_id = ? AND notification_type = 'MORNING_DIGEST'
			""", String.class, user)).isEqualTo("NO_RECOMMENDATIONS");
		verify(recommendations, times(1)).get(eq(user), eq(company), any(), isNull(), eq(100));
	}

	@Test
	void 동의를_철회했거나_설정을_껐거나_운영자_탈퇴_계정이면_대상이_아니다() {
		UUID withdrawnConsent = recipient(true, true, true);
		consent(withdrawnConsent, "WITHDRAWN", 2);
		UUID allOff = recipient(false, false, false);
		UUID operator = recipient(true, true, true);
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operator);
		UUID withdrawn = recipient(true, true, true);
		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", withdrawn);

		planner.planDue(NOW);

		for (UUID excluded : List.of(withdrawnConsent, allOff, operator, withdrawn)) {
			verify(savedNotices, never()).list(eq(excluded), any(), anyInt());
			verify(recommendations, never()).get(eq(excluded), any(), any(), any(), anyInt());
		}
		verify(savedNotices).list(eq(user), isNull(), anyInt());
	}

	@Test
	void 마감_임박은_마감_날짜_N일_전부터_마감_전까지_진행_중인_공고만_공고마다_한_번_만든다() {
		Notice inThree = insertNotice(NOW.minus(Duration.ofDays(10)));
		Notice inFour = insertNotice(NOW.minus(Duration.ofDays(10)));
		Notice passed = insertNotice(NOW.minus(Duration.ofDays(10)));
		Notice closed = insertNotice(NOW.minus(Duration.ofDays(10)));
		// 11-13 서울 18:00 마감 = 11-10부터 알림, 11-14 마감 = 아직
		Instant threeDays = Instant.parse("2026-11-13T09:00:00Z");
		saved(List.of(
			savedItem(inThree, NoticeStatus.OPEN, threeDays, false, NOW.minus(Duration.ofDays(1))),
			savedItem(inFour, NoticeStatus.OPEN, Instant.parse("2026-11-14T09:00:00Z"), false,
				NOW.minus(Duration.ofDays(1))),
			savedItem(passed, NoticeStatus.OPEN, NOW.minus(Duration.ofMinutes(1)), false, NOW.minus(Duration.ofDays(1))),
			savedItem(closed, NoticeStatus.CLOSED, threeDays, false, NOW.minus(Duration.ofDays(1)))));
		// 같은 공고를 준비도 하고 있으면 한 행에 출처 둘
		when(preparations.list(user, company, null)).thenReturn(List.of(
			preparation(inThree, threeDays, NOW.minus(Duration.ofDays(2)), "IN_PROGRESS")));

		planner.planDue(NOW.minus(Duration.ofMinutes(31)));
		assertThat(rows("DEADLINE_ALERT")).isEmpty();
		planner.planDue(NOW);
		planner.planDue(NOW.plus(Duration.ofMinutes(30)));

		List<Map<String, Object>> alerts = rows("DEADLINE_ALERT");
		assertThat(alerts).hasSize(1);
		assertThat(alerts.getFirst()).containsEntry("opportunity_id", inThree.id())
			.containsEntry("opportunity_revision_id", inThree.revision())
			.containsEntry("deduplication_key", "DEADLINE_ALERT:" + user + ":" + inThree.id() + ":" + threeDays);
		assertThat((String)alerts.getFirst().get("payload")).contains("\"sources\": [\"PREPARATION\", \"SAVED\"]");

		// 정정으로 마감 시각이 바뀌면 새 알림
		Instant moved = threeDays.plus(Duration.ofHours(2));
		saved(List.of(savedItem(inThree, NoticeStatus.OPEN, moved, false, NOW.minus(Duration.ofDays(1)))));
		planner.planDue(NOW.plus(Duration.ofHours(1)));
		assertThat(rows("DEADLINE_ALERT")).hasSize(2);
	}

	@Test
	void 정정은_저장한_뒤_최근에_확정된_정정_버전만_버전마다_한_번_만든다() {
		Instant savedAt = NOW.minus(Duration.ofDays(2));
		Notice recent = insertNotice(NOW.minus(Duration.ofHours(1)));
		Notice beforeSave = insertNotice(savedAt.minus(Duration.ofHours(1)));
		Notice old = insertNotice(NOW.minus(Duration.ofDays(4)));
		Notice notCorrected = insertNotice(NOW.minus(Duration.ofHours(1)));
		saved(List.of(savedItem(recent, NoticeStatus.OPEN, null, true, savedAt),
			savedItem(beforeSave, NoticeStatus.OPEN, null, true, savedAt),
			savedItem(old, NoticeStatus.OPEN, null, true, NOW.minus(Duration.ofDays(5))),
			savedItem(notCorrected, NoticeStatus.OPEN, null, false, savedAt)));

		// 정정 알림 시간(평일 09:00~18:00) 전에는 만들지 않는다: 화요일 08:50
		planner.planDue(Instant.parse("2026-11-09T23:50:00Z"));
		assertThat(rows("NOTICE_CORRECTION")).isEmpty();
		planner.planDue(NOW);

		List<Map<String, Object>> corrections = rows("NOTICE_CORRECTION");
		assertThat(corrections).hasSize(1);
		assertThat(corrections.getFirst()).containsEntry("opportunity_revision_id", recent.revision())
			.containsEntry("deduplication_key", "NOTICE_CORRECTION:" + user + ":" + recent.revision());
	}

	@Test
	void 정정은_평일_근무_시간에만_만들고_밤_주말_정정은_다음_평일_아침에_만든다() {
		// 금요일 2026-11-13 18:30(서울) 확정, 18:00 이후·주말에는 만들지 않고 월요일 09:00에 만든다
		Instant fridayEvening = Instant.parse("2026-11-13T09:30:00Z");
		Notice notice = insertNotice(fridayEvening);
		saved(List.of(savedItem(notice, NoticeStatus.OPEN, null, true, NOW)));

		planner.planDue(Instant.parse("2026-11-13T09:30:00Z"));
		planner.planDue(Instant.parse("2026-11-14T01:00:00Z"));
		planner.planDue(Instant.parse("2026-11-15T03:00:00Z"));
		assertThat(rows("NOTICE_CORRECTION")).isEmpty();

		planner.planDue(Instant.parse("2026-11-16T00:00:00Z"));
		assertThat(rows("NOTICE_CORRECTION")).singleElement()
			.satisfies(row -> assertThat(row).containsEntry("opportunity_revision_id", notice.revision()));
	}

	@Test
	void 체크리스트를_완료한_준비도_마감_알림_대상이고_중단한_준비만_뺀다() {
		Notice completed = insertNotice(NOW.minus(Duration.ofDays(10)));
		Notice stopped = insertNotice(NOW.minus(Duration.ofDays(10)));
		Instant deadline = Instant.parse("2026-11-12T09:00:00Z");
		when(preparations.list(user, company, null)).thenReturn(List.of(
			preparation(completed, deadline, NOW.minus(Duration.ofDays(2)), "COMPLETED"),
			preparation(stopped, deadline, NOW.minus(Duration.ofDays(2)), "STOPPED")));

		planner.planDue(NOW);

		assertThat(rows("DEADLINE_ALERT")).singleElement()
			.satisfies(row -> assertThat(row).containsEntry("opportunity_id", completed.id()));
	}

	@Test
	void 추천_조회_장애는_추천_없음으로_닫지_않고_같은_날_다시_예약한다() {
		when(recommendations.get(eq(user), eq(company), any(), isNull(), eq(100)))
			.thenThrow(new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR));
		planner.planDue(NOW);
		assertThat(rows("MORNING_DIGEST")).isEmpty();

		when(recommendations.get(eq(user), eq(company), any(), isNull(), eq(100)))
			.thenReturn(new CursorPage<>(List.of(card()), null, false));
		planner.planDue(NOW.plus(Duration.ofMinutes(30)));
		assertThat(rows("MORNING_DIGEST")).singleElement()
			.satisfies(row -> assertThat(row).containsEntry("status", "QUEUED"));
	}

	@Test
	void 아침_추천_조회_장애가_같은_사용자의_마감_정정_예약을_막지_않는다() {
		when(recommendations.get(eq(user), eq(company), any(), isNull(), eq(100)))
			.thenThrow(new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR));
		Notice notice = insertNotice(NOW.minus(Duration.ofHours(1)));
		saved(List.of(savedItem(notice, NoticeStatus.OPEN, Instant.parse("2026-11-12T09:00:00Z"), true,
			NOW.minus(Duration.ofDays(1)))));

		planner.planDue(NOW);

		assertThat(rows("MORNING_DIGEST")).isEmpty();
		assertThat(rows("DEADLINE_ALERT")).hasSize(1);
		assertThat(rows("NOTICE_CORRECTION")).hasSize(1);
	}

	@Test
	void 추천을_볼_권한이_없어지면_그날_요약은_보내지_않는다() {
		when(recommendations.get(eq(user), eq(company), any(), isNull(), eq(100)))
			.thenThrow(new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED));

		planner.planDue(NOW);

		assertThat(rows("MORNING_DIGEST")).singleElement()
			.satisfies(row -> assertThat(row).containsEntry("status", "CANCELLED"));
	}

	@Test
	void 한_사용자가_실패해도_다른_사용자는_예약한다() {
		UUID other = recipient(false, false, true);
		Notice notice = insertNotice(NOW.minus(Duration.ofHours(1)));
		when(savedNotices.list(eq(user), any(), anyInt())).thenThrow(new IllegalStateException("저장 공고 조회 실패"));
		when(savedNotices.list(eq(other), any(), anyInt())).thenReturn(new CursorPage<>(
			List.of(savedItem(notice, NoticeStatus.OPEN, null, true, NOW.minus(Duration.ofDays(1)))), null, false));

		planner.planDue(NOW);

		assertThat(jdbc.queryForList("SELECT 1 FROM notification_deliveries WHERE user_id = ?", other)).hasSize(1);
	}

	// ---- 준비 ----

	private UUID recipient(boolean digest, boolean deadline, boolean correction) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
			                   account_status, email_verified_at)
			VALUES (?, ?, 'sai42.co.kr', '수신자', '{bcrypt}hash', 'USER', 'ACTIVE', now())
			""", id, "notify-" + id + "@sai42.co.kr");
		jdbc.update("""
			INSERT INTO user_notification_preferences (user_id, morning_digest_enabled, deadline_alert_enabled,
			                                           notice_correction_enabled, morning_send_time, deadline_days_before)
			VALUES (?, ?, ?, ?, '09:00', 3)
			""", id, digest, deadline, correction);
		consent(id, "AGREED", 1);
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', now())
			""", IdGenerator.newId(), id, company);
		when(savedNotices.list(eq(id), any(), anyInt())).thenReturn(new CursorPage<>(List.of(), null, false));
		return id;
	}

	private void consent(UUID userId, String decision, long sequence) {
		jdbc.update("""
			INSERT INTO user_consent_events (id, user_id, policy_document_version_id, decision, occurred_at, request_id,
			                                 event_sequence)
			VALUES (?, ?, ?, ?, now(), 'req-test', ?)
			""", IdGenerator.newId(), userId, policy, decision, sequence);
	}

	// 다른 테스트의 "지금 적용 중인 약관"에 섞이지 않게 먼 미래에 시작한다(동의 판단은 버전을 따지지 않음)
	private UUID insertEmailPolicy() {
		UUID id = IdGenerator.newId();
		String content = "# 알림 메일 " + id;
		jdbc.update("""
			INSERT INTO policy_document_versions (id, policy_type, version, title, content, content_hash, is_required,
			                                      effective_at)
			VALUES (?, 'EMAIL_NOTIFICATION', ?, '알림 메일', ?, encode(sha256(convert_to(?, 'UTF8')), 'hex'), false,
			        now() + interval '100 years')
			""", id, "test-" + id, content, content);
		return id;
	}

	private UUID insertCompany() {
		UUID id = IdGenerator.newId();
		String brn = String.format("%010d", Math.floorMod(UUID.randomUUID().getMostSignificantBits(), 10_000_000_000L));
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')", id,
			brn);
		return id;
	}

	// 발송 기록 FK와 정정 확정 시각용 공고(ANNOUNCEMENT)·확정 버전
	private Notice insertNotice(Instant finalizedAt) {
		UUID id = IdGenerator.newId();
		UUID revision = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, source_record_key, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type)
			VALUES (?, 'G2B', ?, now(), now(), 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT')
			""", id, "NTF-" + id);
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version, structure_version,
			    input_hash, canonical_hash, canonical_payload, input_source_refs_json, quality_state_json, overall_status,
			    current_transition_seq, history_completeness, revision_status, finalized_at, input_components_json)
			VALUES (?, ?, 1, '알림 테스트 공고', 'v1', 'notice-structure/v1', ?, ?, '{}', '[]',
			    '{"collection_status":"SUCCEEDED","extraction_status":"SUCCEEDED","normalization_status":"SUCCEEDED","review_status":"APPROVED"}',
			    'READY', 1, 'COMPLETE', 'FINALIZED', ?,
			    '{"schema":"v1","components":{"list_item":{"status":"EMPTY","content_sha256":null},"basis_amount":{"status":"EMPTY","content_sha256":null},"license_limit":{"status":"EMPTY","content_sha256":null},"participation_region":{"status":"EMPTY","content_sha256":null}}}')
			""", revision, id, "in-" + revision, "cn-" + revision, Timestamp.from(finalizedAt));
		return new Notice(id, revision, finalizedAt);
	}

	private void saved(List<SavedItem> items) {
		when(savedNotices.list(eq(user), any(), anyInt())).thenReturn(new CursorPage<>(items, null, false));
	}

	private SavedItem savedItem(Notice notice, NoticeStatus status, Instant deadline, boolean corrected, Instant savedAt) {
		return savedItem(notice, status, deadline, corrected, savedAt, false);
	}

	private SavedItem savedItem(Notice notice, NoticeStatus status, Instant deadline, boolean corrected, Instant savedAt,
		boolean hidden) {
		return new SavedItem(IdGenerator.newId(), notice.id(), savedAt, true, company, true,
			new NoticeSummary("R25BK0000000" + notice.id().toString().substring(0, 4), notice.revision(), "공고", false,
				status, null, deadline == null ? null : new RepresentativeDeadline(null, deadline, false), corrected,
				"001", notice.finalizedAt()),
			List.of(), hidden);
	}

	// 이 사용자·기업에서 공고를 숨긴다(149)
	private void hide(Notice notice) {
		jdbc.update("""
			INSERT INTO user_notice_states (user_id, company_id, opportunity_id, is_hidden, hidden_at)
			VALUES (?, ?, ?, true, now())
			""", user, company, notice.id());
	}

	private Summary preparation(Notice notice, Instant deadline, Instant startedAt, String status) {
		return preparation(notice, deadline, startedAt, status, false);
	}

	private Summary preparation(Notice notice, Instant deadline, Instant startedAt, String status, boolean hidden) {
		return new Summary(IdGenerator.newId(), notice.id(), notice.id(), "R25BK", "공고", false, notice.revision(),
			status, null, 3, 1, 0, startedAt, user, null, 1, 1, NoticeStatus.OPEN, null,
			new RepresentativeDeadline(null, deadline, false), false, "001", notice.finalizedAt(), hidden);
	}

	private static RecommendationCardResponse card() {
		return card(IdGenerator.newId());
	}

	private static RecommendationCardResponse card(UUID noticeId) {
		return new RecommendationCardResponse(IdGenerator.newId(), noticeId, IdGenerator.newId(), "추천 공고",
			"발주 기관", "PRIORITY_REVIEW", null, null, null, false, false, null, null, null, null, 1L, null, null);
	}

	private List<Map<String, Object>> rows(String type) {
		return jdbc.queryForList("""
			SELECT company_id, opportunity_id, opportunity_revision_id, deduplication_key, status,
			       payload_json::text AS payload
			FROM notification_deliveries WHERE user_id = ? AND notification_type = ? ORDER BY created_at
			""", user, type);
	}

	private record Notice(UUID id, UUID revision, Instant finalizedAt) {
	}
}
