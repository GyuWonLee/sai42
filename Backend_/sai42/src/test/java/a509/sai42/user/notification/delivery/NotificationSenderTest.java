package a509.sai42.user.notification.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.CursorPage;
import a509.sai42.notice.preparation.PreparationService;
import a509.sai42.notice.query.NoticeViews.RepresentativeDeadline;
import a509.sai42.notice.saved.SavedNoticeService;
import a509.sai42.notice.saved.SavedNoticeViews.NoticeSummary;
import a509.sai42.notice.saved.SavedNoticeViews.SavedItem;
import a509.sai42.notice.status.NoticeStatus;
import a509.sai42.recommendation.dto.response.RecommendationCardResponse;
import a509.sai42.recommendation.service.RecommendationListQueryService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.MutableClock;
import jakarta.mail.BodyPart;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;

/**
 * 알림 메일 발송(NTF-002, ERD 147). 발송 기록·받는 사람·동의·공고 행은 실제 DB, 메일 서버와 추천·저장·준비 목록(`notice`·`recommendation`)은 가짜다.
 * 다른 테스트가 남긴 대기 행이 섞이지 않게 테스트마다 대기·발송 중 행을 먼저 취소해 둔다.
 */
@IntegrationTest
@Import(MutableClock.Config.class)
class NotificationSenderTest {

	private static final Instant NOW = Instant.parse("2026-11-10T00:30:00Z");
	private static final Instant DEADLINE = Instant.parse("2026-11-12T09:00:00Z");

	@Autowired
	NotificationSender sender;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	MutableClock clock;

	// 인터페이스가 아닌 구현체: 메일 상태 점검(health)이 JavaMailSenderImpl 빈을 찾는다
	@MockitoBean
	JavaMailSenderImpl mail;

	@MockitoBean
	RecommendationListQueryService recommendations;

	@MockitoBean
	SavedNoticeService savedNotices;

	@MockitoBean
	PreparationService preparations;

	@MockitoSpyBean
	NotificationDeliveryRepository deliveries;

	private final List<MimeMessage> sent = new CopyOnWriteArrayList<>();
	private UUID policy;
	private UUID company;
	private UUID user;

	@BeforeEach
	void setUp() {
		jdbc.update("UPDATE notification_deliveries SET status = 'CANCELLED', lease_token = NULL, lease_expires_at = NULL "
			+ "WHERE status IN ('QUEUED', 'SENDING')");
		when(mail.createMimeMessage()).thenAnswer(invocation -> new MimeMessage((Session)null));
		doAnswer(invocation -> sent.add(invocation.getArgument(0))).when(mail).send(any(MimeMessage.class));
		policy = insertEmailPolicy();
		company = insertCompany("테스트 기업");
		user = recipient();
	}

	@Test
	void 같은_사람의_마감_알림은_한_통으로_보내고_공고명은_HTML에서_이스케이프한다() throws Exception {
		Notice first = insertNotice(NOW.minus(Duration.ofDays(5)));
		Notice second = insertNotice(NOW.minus(Duration.ofDays(5)));
		saved(savedItem(first, "<b>A&B</b> 용역", NoticeStatus.OPEN, DEADLINE),
			savedItem(second, "두 번째 공고", NoticeStatus.OPEN, DEADLINE));
		UUID a = queuedDeadline(first, DEADLINE);
		UUID b = queuedDeadline(second, DEADLINE);

		assertThat(sender.runOnce(NOW)).isEqualTo(1);

		assertThat(sent).hasSize(1);
		MimeMessage message = sent.getFirst();
		assertThat(message.getAllRecipients()[0].toString()).isEqualTo(email(user));
		assertThat(message.getSubject()).isEqualTo("[사이42] 마감이 다가온 공고 2건");
		String html = body(message, "text/html");
		String text = body(message, "text/plain");
		assertThat(html).contains("&lt;b&gt;A&amp;B&lt;/b&gt; 용역").doesNotContain("<b>A&B</b>").contains("두 번째 공고")
			.contains("/notices/" + first.id()).contains("D-2").contains("2026-11-12 18:00");
		assertThat(text).contains("<b>A&B</b> 용역").contains("두 번째 공고");
		assertThat(status(a)).containsEntry("status", "SENT");
		assertThat(status(b)).containsEntry("status", "SENT");
		assertThat(status(a).get("sent_at")).isNotNull();
	}

	@Test
	void 아침_요약은_지금_추천_상위_3개와_개수_기업명으로_보낸다() throws Exception {
		List<RecommendationCardResponse> cards = List.of(card("첫째"), card("둘째"), card("셋째"), card("넷째"));
		when(recommendations.get(eq(user), eq(company), any(), any(), anyInt()))
			.thenReturn(new CursorPage<>(cards, null, false));
		UUID digest = queued(NotificationType.MORNING_DIGEST, company, null, null, "{}");

		sender.runOnce(NOW);

		assertThat(sent).hasSize(1);
		assertThat(sent.getFirst().getSubject()).isEqualTo("[사이42] 오늘의 맞춤 공고 4건");
		assertThat(body(sent.getFirst(), "text/html")).contains("테스트 기업").contains("첫째").contains("셋째")
			.doesNotContain("넷째").contains("우선 검토");
		assertThat(status(digest)).containsEntry("status", "SENT");
	}

	@Test
	void 보내기_직전에_조건이_맞지_않으면_사유와_함께_취소하고_보내지_않는다() {
		Notice tracked = insertNotice(NOW.minus(Duration.ofDays(5)));
		Notice released = insertNotice(NOW.minus(Duration.ofDays(5)));
		Notice cancelled = insertNotice(NOW.minus(Duration.ofDays(5)));
		Notice moved = insertNotice(NOW.minus(Duration.ofDays(5)));
		saved(savedItem(cancelled, "취소 공고", NoticeStatus.CANCELLED, DEADLINE),
			savedItem(moved, "마감 바뀐 공고", NoticeStatus.OPEN, DEADLINE.plus(Duration.ofHours(1))));
		UUID notTracked = queuedDeadline(released, DEADLINE);
		UUID noticeCancelled = queuedDeadline(cancelled, DEADLINE);
		UUID deadlineChanged = queuedDeadline(moved, DEADLINE);
		// 다른 기업으로 옮긴 뒤의 아침 요약
		UUID companyChanged = queued(NotificationType.MORNING_DIGEST, insertCompany("옛 기업"), null, null, "{}");
		when(recommendations.get(eq(user), eq(company), any(), any(), anyInt()))
			.thenReturn(new CursorPage<>(List.of(card("추천")), null, false));

		sender.runOnce(NOW);

		assertThat(sent).isEmpty();
		assertThat(status(notTracked)).containsEntry("status", "CANCELLED").containsEntry("last_error", "NOT_TRACKED");
		assertThat(status(noticeCancelled)).containsEntry("last_error", "NOTICE_CANCELLED");
		assertThat(status(deadlineChanged)).containsEntry("last_error", "DEADLINE_CHANGED");
		assertThat(status(companyChanged)).containsEntry("last_error", "COMPANY_CHANGED");

		// 동의 철회·설정 끔·탈퇴는 그 사람의 모든 행을 취소
		saved(savedItem(tracked, "공고", NoticeStatus.OPEN, DEADLINE));
		consent(user, "WITHDRAWN", 2);
		UUID withdrawnConsent = queuedDeadline(tracked, DEADLINE);
		UUID settingOff = queued(NotificationType.NOTICE_CORRECTION, company, tracked.id(), tracked.revision(), "{}");
		jdbc.update("UPDATE user_notification_preferences SET notice_correction_enabled = false WHERE user_id = ?", user);
		sender.runOnce(NOW);
		assertThat(status(withdrawnConsent)).containsEntry("last_error", "CONSENT_WITHDRAWN");
		assertThat(status(settingOff)).containsEntry("last_error", "CONSENT_WITHDRAWN");

		UUID other = recipient();
		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", other);
		UUID withdrawn = jdbc.queryForObject("""
			INSERT INTO notification_deliveries (id, user_id, company_id, notification_type, scheduled_at, status,
			                                     deduplication_key, payload_json)
			VALUES (?, ?, ?, 'MORNING_DIGEST', ?, 'QUEUED', ?, '{}') RETURNING id
			""", UUID.class, IdGenerator.newId(), other, company, Timestamp.from(NOW.minusSeconds(60)), "k-" + other);
		sender.runOnce(NOW);
		assertThat(status(withdrawn)).containsEntry("last_error", "ACCOUNT_NOT_ACTIVE");
		assertThat(sent).isEmpty();
	}

	@Test
	void 보내기_직전에_숨긴_공고는_사유와_함께_취소한다() {
		Notice notice = insertNotice(NOW.minus(Duration.ofDays(5)));
		when(savedNotices.list(eq(user), any(), anyInt())).thenReturn(new CursorPage<>(List.of(
			new SavedItem(IdGenerator.newId(), notice.id(), NOW.minus(Duration.ofDays(10)), true, company, true,
				new NoticeSummary("R25BK-1", notice.revision(), "숨긴 공고", false, NoticeStatus.OPEN, null,
					new RepresentativeDeadline(null, DEADLINE, false), false), List.of(), true)), null, false));
		UUID row = queuedDeadline(notice, DEADLINE);

		sender.runOnce(NOW);

		assertThat(status(row)).containsEntry("status", "CANCELLED").containsEntry("last_error", "NOTICE_HIDDEN");
		assertThat(sent).isEmpty();
	}

	@Test
	void 설정을_끈_종류만_취소한다() {
		Notice notice = insertNotice(NOW.minus(Duration.ofHours(1)));
		saved(savedItem(notice, "공고", NoticeStatus.OPEN, DEADLINE));
		jdbc.update("UPDATE user_notification_preferences SET notice_correction_enabled = false WHERE user_id = ?", user);
		UUID off = queued(NotificationType.NOTICE_CORRECTION, company, notice.id(), notice.revision(), "{}");
		UUID on = queuedDeadline(notice, DEADLINE);

		sender.runOnce(NOW);

		assertThat(status(off)).containsEntry("status", "CANCELLED").containsEntry("last_error", "SETTING_OFF");
		assertThat(status(on)).containsEntry("status", "SENT");
	}

	@Test
	void 메일_서버_연결_실패는_다시_시도하고_최대_횟수를_넘으면_실패로_둔다() {
		Notice notice = insertNotice(NOW.minus(Duration.ofDays(5)));
		saved(savedItem(notice, "공고", NoticeStatus.OPEN, DEADLINE));
		UUID row = queuedDeadline(notice, DEADLINE);
		doThrow(new MailSendException("Mail server connection failed", new RuntimeException("connect")))
			.when(mail).send(any(MimeMessage.class));

		sender.runOnce(NOW);
		assertThat(status(row)).containsEntry("status", "QUEUED").containsEntry("attempt_count", 1)
			.containsEntry("last_error", "MAIL_CONNECTION");
		// 재시도 시각 전에는 가져가지 않는다
		sender.runOnce(NOW.plus(Duration.ofMinutes(1)));
		assertThat(status(row)).containsEntry("attempt_count", 1);

		sender.runOnce(NOW.plus(Duration.ofMinutes(5)));
		sender.runOnce(NOW.plus(Duration.ofMinutes(10)));
		assertThat(status(row)).containsEntry("status", "FAILED").containsEntry("attempt_count", 3);
		verify(mail, times(3)).send(any(MimeMessage.class));
	}

	@Test
	void 메일_서버에_붙기_전_실패만_다시_보내도_되는_것으로_본다() {
		assertThat(NotificationMailer.connectionFailed(new MailSendException("Mail server connection failed"))).isTrue();
		assertThat(NotificationMailer.connectionFailed(
			new MailSendException("x", new jakarta.mail.MessagingException("y", new java.net.ConnectException())))).isTrue();
		assertThat(NotificationMailer.connectionFailed(new MailSendException("Failed messages: 451 timeout"))).isFalse();
	}

	@Test
	void 전송_중_오류와_선점_시간이_지난_발송은_확인_불가로_두고_다시_보내지_않는다() {
		Notice notice = insertNotice(NOW.minus(Duration.ofDays(5)));
		saved(savedItem(notice, "공고", NoticeStatus.OPEN, DEADLINE));
		UUID row = queuedDeadline(notice, DEADLINE);
		doThrow(new MailSendException("Failed messages: 451 timeout")).when(mail).send(any(MimeMessage.class));

		sender.runOnce(NOW);
		sender.runOnce(NOW.plus(Duration.ofHours(1)));

		assertThat(status(row)).containsEntry("status", "UNKNOWN").containsEntry("last_error", "MAIL_SEND");
		verify(mail, times(1)).send(any(MimeMessage.class));

		UUID stuck = queuedDeadline(insertNotice(NOW.minus(Duration.ofDays(5))), DEADLINE);
		jdbc.update("""
			UPDATE notification_deliveries SET status = 'SENDING', lease_token = ?, lease_expires_at = ? WHERE id = ?
			""", UUID.randomUUID(), Timestamp.from(NOW.minus(Duration.ofMinutes(1))), stuck);
		sender.runOnce(NOW);
		assertThat(status(stuck)).containsEntry("status", "UNKNOWN").containsEntry("last_error", "LEASE_EXPIRED");
		verify(mail, times(1)).send(any(MimeMessage.class));
	}

	@Test
	void 보낸_뒤_결과_기록이_실패해도_다시_보내지_않고_선점_시간_뒤_확인_불가로_둔다() {
		Notice notice = insertNotice(NOW.minus(Duration.ofDays(5)));
		saved(savedItem(notice, "공고", NoticeStatus.OPEN, DEADLINE));
		UUID row = queuedDeadline(notice, DEADLINE);
		doThrow(new DataAccessResourceFailureException("DB 연결 끊김")).when(deliveries)
			.markSent(any(), any(), any(), any());

		sender.runOnce(NOW);
		assertThat(status(row)).containsEntry("status", "SENDING");
		sender.runOnce(NOW.plus(Duration.ofMinutes(1)));
		sender.runOnce(NOW.plus(Duration.ofMinutes(11)));

		assertThat(status(row)).containsEntry("status", "UNKNOWN").containsEntry("last_error", "LEASE_EXPIRED");
		verify(mail, times(1)).send(any(MimeMessage.class));
	}

	@Test
	void 전송_중_오류_뒤_확인_불가_기록이_실패해도_다시_보내지_않는다() {
		Notice notice = insertNotice(NOW.minus(Duration.ofDays(5)));
		saved(savedItem(notice, "공고", NoticeStatus.OPEN, DEADLINE));
		UUID row = queuedDeadline(notice, DEADLINE);
		doThrow(new MailSendException("Failed messages: 451 timeout")).when(mail).send(any(MimeMessage.class));
		doThrow(new DataAccessResourceFailureException("DB 연결 끊김")).when(deliveries)
			.finish(any(), any(), eq(DeliveryStatus.UNKNOWN), any());

		sender.runOnce(NOW);
		assertThat(status(row)).containsEntry("status", "SENDING");
		sender.runOnce(NOW.plus(Duration.ofMinutes(11)));

		assertThat(status(row)).containsEntry("status", "UNKNOWN").containsEntry("last_error", "LEASE_EXPIRED");
		verify(mail, times(1)).send(any(MimeMessage.class));
	}

	@Test
	void 발송_직전_추천_조회_장애는_취소하지_않고_다시_대기한다() {
		UUID digest = queued(NotificationType.MORNING_DIGEST, company, null, null, "{}");
		when(recommendations.get(eq(user), eq(company), any(), any(), anyInt()))
			.thenThrow(new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR));

		sender.runOnce(NOW);
		assertThat(status(digest)).containsEntry("status", "QUEUED")
			.containsEntry("last_error", "INTERNAL_SERVER_ERROR");

		when(recommendations.get(eq(user), eq(company), any(), any(), anyInt()))
			.thenReturn(new CursorPage<>(List.of(card("복구 뒤 추천")), null, false));
		sender.runOnce(NOW.plus(Duration.ofMinutes(5)));
		assertThat(status(digest)).containsEntry("status", "SENT");
	}

	@Test
	void 연결_실패_때_시도_한도에_닿은_행만_실패로_끝내고_같은_묶음의_새_행은_다시_대기한다() {
		Notice oldNotice = insertNotice(NOW.minus(Duration.ofDays(5)));
		Notice newNotice = insertNotice(NOW.minus(Duration.ofDays(5)));
		saved(savedItem(oldNotice, "오래된 공고", NoticeStatus.OPEN, DEADLINE),
			savedItem(newNotice, "새 공고", NoticeStatus.OPEN, DEADLINE));
		UUID old = queuedDeadline(oldNotice, DEADLINE);
		UUID fresh = queuedDeadline(newNotice, DEADLINE);
		jdbc.update("UPDATE notification_deliveries SET attempt_count = 2 WHERE id = ?", old);
		doThrow(new MailSendException("Mail server connection failed", new RuntimeException("connect")))
			.when(mail).send(any(MimeMessage.class));

		sender.runOnce(NOW);

		assertThat(status(old)).containsEntry("status", "FAILED").containsEntry("attempt_count", 3);
		assertThat(status(fresh)).containsEntry("status", "QUEUED").containsEntry("attempt_count", 1);
	}

	@Test
	void 선점_뒤_본문을_준비하는_사이_18시가_지나면_정정은_시도_수를_쓰지_않고_다음_평일_09시에_보낸다() {
		Notice notice = insertNotice(NOW.minus(Duration.ofHours(1)));
		SavedItem item = new SavedItem(IdGenerator.newId(), notice.id(), NOW.minus(Duration.ofDays(1)), true, company,
			true, new NoticeSummary("R25BK-1", notice.revision(), "정정 공고", false, NoticeStatus.OPEN, null,
				new RepresentativeDeadline(null, DEADLINE, false), true), List.of());
		// 본문 준비(저장 목록 조회) 중에 2분이 흐른다
		when(savedNotices.list(eq(user), any(), anyInt())).thenAnswer(invocation -> {
			clock.advance(Duration.ofMinutes(2));
			return new CursorPage<>(List.of(item), null, false);
		});
		UUID correction = queued(NotificationType.NOTICE_CORRECTION, company, notice.id(), notice.revision(), "{}");

		// 화요일 17:59(서울)에 선점, 보내려는 시각은 18:01
		sender.runOnce(Instant.parse("2026-11-10T08:59:00Z"));
		assertThat(status(correction)).containsEntry("status", "QUEUED").containsEntry("attempt_count", 0)
			.containsEntry("last_error", "OUTSIDE_CORRECTION_HOURS");
		assertThat(sent).isEmpty();

		sender.runOnce(Instant.parse("2026-11-16T00:00:00Z"));
		assertThat(status(correction)).containsEntry("status", "SENT");
	}

	@Test
	void 두_작업이_동시에_돌아도_한_사람의_묶음을_나눠_갖지_않고_한_통만_보낸다() {
		List<SavedItem> items = new ArrayList<>();
		List<UUID> rows = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			Notice notice = insertNotice(NOW.minus(Duration.ofDays(5)));
			items.add(savedItem(notice, "공고 " + i, NoticeStatus.OPEN, DEADLINE));
			rows.add(queuedDeadline(notice, DEADLINE));
		}
		saved(items.toArray(SavedItem[]::new));

		List<CompletableFuture<Integer>> runs = new ArrayList<>();
		for (int i = 0; i < 2; i++) {
			runs.add(CompletableFuture.supplyAsync(() -> sender.runOnce(NOW)));
		}
		runs.forEach(CompletableFuture::join);

		assertThat(sent).hasSize(1);
		rows.forEach(row -> assertThat(status(row)).containsEntry("status", "SENT"));
	}

	@Test
	void 한_번에_가져가는_수를_넘어도_같은_사람의_공고는_한_통으로_보낸다() throws Exception {
		// 기본 batch-size 20은 묶음 수다: 같은 사람의 마감 공고 21개도 한 통
		List<SavedItem> items = new ArrayList<>();
		for (int i = 0; i < 21; i++) {
			Notice notice = insertNotice(NOW.minus(Duration.ofDays(5)));
			items.add(savedItem(notice, "공고 " + i, NoticeStatus.OPEN, DEADLINE));
			queuedDeadline(notice, DEADLINE);
		}
		saved(items.toArray(SavedItem[]::new));

		sender.runOnce(NOW);
		sender.runOnce(NOW.plus(Duration.ofMinutes(1)));

		assertThat(sent).hasSize(1);
		assertThat(sent.getFirst().getSubject()).isEqualTo("[사이42] 마감이 다가온 공고 21건");
	}

	@Test
	void 정정은_근무_시간_밖에는_가져가지_않고_다음_평일_09시에_보낸다() {
		Notice notice = insertNotice(NOW.minus(Duration.ofHours(1)));
		when(savedNotices.list(eq(user), any(), anyInt())).thenReturn(new CursorPage<>(List.of(
			new SavedItem(IdGenerator.newId(), notice.id(), NOW.minus(Duration.ofDays(1)), true, company, true,
				new NoticeSummary("R25BK-1", notice.revision(), "정정 공고", false, NoticeStatus.OPEN, null,
					new RepresentativeDeadline(null, DEADLINE, false), true), List.of())), null, false));
		UUID correction = queued(NotificationType.NOTICE_CORRECTION, company, notice.id(), notice.revision(), "{}");
		Notice other = insertNotice(NOW.minus(Duration.ofDays(5)));
		UUID deadline = queued(NotificationType.DEADLINE_ALERT, company, other.id(), other.revision(), "{}");

		// 화요일 18:00, 토요일 10:00(서울): 정정은 대기 그대로, 시도 수도 쓰지 않는다(마감 알림은 시간과 관계없이 가져간다)
		sender.runOnce(Instant.parse("2026-11-10T09:00:00Z"));
		sender.runOnce(Instant.parse("2026-11-14T01:00:00Z"));
		assertThat(status(correction)).containsEntry("status", "QUEUED").containsEntry("attempt_count", 0);
		assertThat(status(deadline).get("status")).isNotEqualTo("QUEUED");

		// 월요일 09:00
		sender.runOnce(Instant.parse("2026-11-16T00:00:00Z"));
		assertThat(status(correction)).containsEntry("status", "SENT");
	}

	@Test
	void 보관_기간이_지난_끝난_행만_지우고_확인_불가는_남긴다() {
		UUID oldSent = finished("SENT", NOW.minus(Duration.ofDays(91)));
		UUID oldUnknown = finished("UNKNOWN", NOW.minus(Duration.ofDays(91)));
		UUID recentSent = finished("SENT", NOW.minus(Duration.ofDays(1)));

		sender.purge(NOW);

		List<UUID> remaining = jdbc.queryForList("SELECT id FROM notification_deliveries WHERE id IN (?, ?, ?)",
			UUID.class, oldSent, oldUnknown, recentSent);
		assertThat(remaining).containsExactlyInAnyOrder(oldUnknown, recentSent);
	}

	@Test
	void 켰는데_메일_서버나_화면_주소가_없으면_시작하지_않는다() {
		assertThatCode(() -> NotificationSender.requireConfigured(properties(false, ""), false)).doesNotThrowAnyException();
		assertThatThrownBy(() -> NotificationSender.requireConfigured(properties(true, "https://sai42.kr"), false))
			.hasMessageContaining("MAIL_HOST");
		assertThatThrownBy(() -> NotificationSender.requireConfigured(properties(true, ""), true))
			.hasMessageContaining("FRONTEND_BASE_URL");
		assertThatThrownBy(() -> NotificationSender.requireConfigured(properties(true, "https://sai42.kr/"), true))
			.hasMessageContaining("FRONTEND_BASE_URL");
		assertThatCode(() -> NotificationSender.requireConfigured(properties(true, "https://sai42.kr"), true))
			.doesNotThrowAnyException();
	}

	// ---- 준비 ----

	private static NotificationDeliveryProperties properties(boolean enabled, String baseUrl) {
		return new NotificationDeliveryProperties(enabled, Duration.ofDays(3), 3, 50, Duration.ofMinutes(10), 3,
			Duration.ofMinutes(5), Duration.ofDays(90), baseUrl, null, null);
	}

	private UUID recipient() {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
			                   account_status, email_verified_at)
			VALUES (?, ?, 'sai42.co.kr', '수신자', '{bcrypt}hash', 'USER', 'ACTIVE', now())
			""", id, email(id));
		jdbc.update("""
			INSERT INTO user_notification_preferences (user_id, morning_digest_enabled, deadline_alert_enabled,
			                                           notice_correction_enabled)
			VALUES (?, true, true, true)
			""", id);
		consent(id, "AGREED", 1);
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', now())
			""", IdGenerator.newId(), id, company);
		return id;
	}

	private static String email(UUID userId) {
		return "send-" + userId + "@sai42.co.kr";
	}

	private void consent(UUID userId, String decision, long sequence) {
		jdbc.update("""
			INSERT INTO user_consent_events (id, user_id, policy_document_version_id, decision, occurred_at, request_id,
			                                 event_sequence)
			VALUES (?, ?, ?, ?, now(), 'req-test', ?)
			""", IdGenerator.newId(), userId, policy, decision, sequence);
	}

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

	private UUID insertCompany(String name) {
		UUID id = IdGenerator.newId();
		String brn = String.format("%010d", Math.floorMod(UUID.randomUUID().getMostSignificantBits(), 10_000_000_000L));
		jdbc.update("""
			INSERT INTO companies (id, business_registration_no, company_name_cache, company_status)
			VALUES (?, ?, ?, 'ACTIVE')
			""", id, brn, name);
		return id;
	}

	private Notice insertNotice(Instant finalizedAt) {
		UUID id = IdGenerator.newId();
		UUID revision = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, source_record_key, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type)
			VALUES (?, 'G2B', ?, now(), now(), 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT')
			""", id, "SEND-" + id);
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

	private UUID queuedDeadline(Notice notice, Instant deadline) {
		return queued(NotificationType.DEADLINE_ALERT, company, notice.id(), notice.revision(),
			"{\"noticeId\":\"" + notice.id() + "\",\"deadlineAt\":\"" + deadline + "\"}");
	}

	private UUID queued(NotificationType type, UUID companyId, UUID opportunityId, UUID revisionId, String payload) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO notification_deliveries (id, user_id, company_id, opportunity_id, opportunity_revision_id,
			                                     notification_type, scheduled_at, status, deduplication_key, payload_json)
			VALUES (?, ?, ?, ?, ?, ?, ?, 'QUEUED', ?, CAST(? AS jsonb))
			""", id, user, companyId, opportunityId, revisionId, type.name(), Timestamp.from(NOW.minusSeconds(60)),
			"test-" + id, payload);
		return id;
	}

	private UUID finished(String status, Instant updatedAt) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO notification_deliveries (id, user_id, notification_type, scheduled_at, status, deduplication_key,
			                                     payload_json, sent_at, updated_at)
			VALUES (?, ?, 'MORNING_DIGEST', ?, ?, ?, '{}', ?, ?)
			""", id, user, Timestamp.from(updatedAt), status, "test-" + id, Timestamp.from(updatedAt),
			Timestamp.from(updatedAt));
		return id;
	}

	private void saved(SavedItem... items) {
		when(savedNotices.list(eq(user), any(), anyInt())).thenReturn(new CursorPage<>(List.of(items), null, false));
	}

	private SavedItem savedItem(Notice notice, String title, NoticeStatus status, Instant deadline) {
		return new SavedItem(IdGenerator.newId(), notice.id(), NOW.minus(Duration.ofDays(10)), true, company, true,
			new NoticeSummary("R25BK-" + title.length(), notice.revision(), title, status == NoticeStatus.CANCELLED,
				status, null, new RepresentativeDeadline(null, deadline, false), true),
			List.of());
	}

	private static RecommendationCardResponse card(String title) {
		return new RecommendationCardResponse(IdGenerator.newId(), IdGenerator.newId(), IdGenerator.newId(), title,
			"발주 기관", "PRIORITY_REVIEW", null, null, "대표 이유", false, false, null, null, null, null, 1L, null, null);
	}

	private Map<String, Object> status(UUID id) {
		return jdbc.queryForMap("""
			SELECT status, last_error, attempt_count, sent_at FROM notification_deliveries WHERE id = ?
			""", id);
	}

	// 보낸 메시지에서 해당 형식 본문 하나를 꺼낸다(multipart 안을 따라 내려감)
	private static String body(Part part, String mimeType) throws Exception {
		if (part instanceof MimeMessage message) {
			// 가짜 메일 서버라 보내며 정해지는 본문 형식 헤더를 여기서 정한다
			message.saveChanges();
		}
		if (part.isMimeType(mimeType) && part.getContent() instanceof String content) {
			return content;
		}
		if (part.getContent() instanceof Multipart multipart) {
			for (int i = 0; i < multipart.getCount(); i++) {
				BodyPart child = multipart.getBodyPart(i);
				String found = body(child, mimeType);
				if (found != null) {
					return found;
				}
			}
		}
		return null;
	}

	private record Notice(UUID id, UUID revision, Instant finalizedAt) {
	}
}
