package a509.sai42.user.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalTime;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import a509.sai42.user.notification.NotificationPreferenceRepository.Preferences;

/**
 * 내 알림 수신 설정 조회·변경(API 6.22). 기업 연결이 없는 사용자로도 쓸 수 있다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class NotificationPreferenceApiTest {

	private static final String PATH = NotificationPreferenceController.PATH;

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	NotificationPreferenceRepository preferences;

	@Autowired
	JdbcTemplate jdbc;

	private UUID userId;

	@BeforeEach
	void setUp() {
		userId = createUser();
	}

	@Test
	void 처음에는_모두_꺼짐_기본값이고_처음_바꾸면_설정이_생긴다() throws Exception {
		as(userId, get(PATH)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.morningDigestEnabled").value(false))
			.andExpect(jsonPath("$.data.deadlineAlertEnabled").value(false))
			.andExpect(jsonPath("$.data.noticeCorrectionEnabled").value(false))
			.andExpect(jsonPath("$.data.morningSendTime").value("09:00"))
			.andExpect(jsonPath("$.data.deadlineDaysBefore").value(3))
			.andExpect(jsonPath("$.data.version").value(0));
		assertThat(count()).isZero();

		update(userId, "{\"morningDigestEnabled\":true,\"morningSendTime\":\"07:30\",\"version\":0}")
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.morningDigestEnabled").value(true))
			.andExpect(jsonPath("$.data.deadlineAlertEnabled").value(false))
			.andExpect(jsonPath("$.data.morningSendTime").value("07:30"))
			.andExpect(jsonPath("$.data.version").value(1));
		// 보내지 않은 칸은 그대로
		update(userId, "{\"deadlineAlertEnabled\":true,\"deadlineDaysBefore\":7,\"version\":1}")
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.morningDigestEnabled").value(true))
			.andExpect(jsonPath("$.data.morningSendTime").value("07:30"))
			.andExpect(jsonPath("$.data.deadlineDaysBefore").value(7))
			.andExpect(jsonPath("$.data.version").value(2));
		as(userId, get(PATH)).andExpect(jsonPath("$.data.deadlineAlertEnabled").value(true))
			.andExpect(jsonPath("$.data.version").value(2));
	}

	@Test
	void version이_다르거나_동시에_처음_만들면_412다() throws Exception {
		update(userId, "{\"noticeCorrectionEnabled\":true,\"version\":3}").andExpect(status().isPreconditionFailed());
		update(userId, "{\"noticeCorrectionEnabled\":true,\"version\":0}").andExpect(status().isOk());
		update(userId, "{\"noticeCorrectionEnabled\":false,\"version\":0}").andExpect(status().isPreconditionFailed());
		// 두 요청이 모두 행이 없다고 읽고 만들면 뒤의 것은 만들지 못한다
		UUID other = createUser();
		Preferences values = new Preferences(true, false, false, LocalTime.of(9, 0), 3, 1);
		assertThat(preferences.insert(other, values)).isTrue();
		assertThat(preferences.insert(other, values)).isFalse();
	}

	@Test
	void 시각_일수_빈_본문은_422다() throws Exception {
		for (String time : new String[] {"07:15", "05:30", "22:30", "7:00", "아침"}) {
			update(userId, "{\"morningSendTime\":\"" + time + "\",\"version\":0}")
				.andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.error.fieldErrors[0].field").value("morningSendTime"));
		}
		update(userId, "{\"morningSendTime\":\"06:00\",\"version\":0}").andExpect(status().isOk());
		update(userId, "{\"morningSendTime\":\"22:00\",\"version\":1}").andExpect(status().isOk());
		update(userId, "{\"deadlineDaysBefore\":-1,\"version\":2}").andExpect(status().isUnprocessableEntity());
		update(userId, "{\"deadlineDaysBefore\":31,\"version\":2}").andExpect(status().isUnprocessableEntity());
		update(userId, "{\"version\":2}").andExpect(status().isUnprocessableEntity());
		update(userId, "{\"deadlineAlertEnabled\":true}").andExpect(status().isUnprocessableEntity());
	}

	@Test
	void 일수와_version은_JSON_정수만_받고_소수는_잘라_받지_않는다() throws Exception {
		// 정수 칸으로 바로 받으면 30.9 → 30, 0.9 → 0으로 잘려 검사를 통과하던 입력
		update(userId, "{\"deadlineDaysBefore\":30.9,\"version\":0}")
			.andExpect(status().isUnprocessableEntity())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("deadlineDaysBefore"));
		update(userId, "{\"deadlineAlertEnabled\":true,\"version\":0.9}")
			.andExpect(status().isUnprocessableEntity())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("version"));
		for (String body : new String[] {"{\"deadlineDaysBefore\":3.0,\"version\":0}",
			"{\"deadlineDaysBefore\":\"3\",\"version\":0}", "{\"deadlineAlertEnabled\":true,\"version\":\"0\"}",
			"{\"deadlineAlertEnabled\":true,\"version\":-1}", "{\"deadlineAlertEnabled\":true,\"version\":null}"}) {
			update(userId, body).andExpect(status().isUnprocessableEntity());
		}
		// 아무것도 저장되지 않았다
		assertThat(count()).isZero();
		update(userId, "{\"deadlineDaysBefore\":30,\"version\":0}").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.deadlineDaysBefore").value(30));
	}

	@Test
	void 운영자는_403이고_탈퇴한_계정은_401이다() throws Exception {
		UUID operator = createUser();
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operator);
		as(operator, get(PATH)).andExpect(status().isForbidden());
		update(operator, "{\"morningDigestEnabled\":true,\"version\":0}").andExpect(status().isForbidden());

		UUID withdrawn = createUser();
		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", withdrawn);
		as(withdrawn, get(PATH)).andExpect(status().isUnauthorized());
	}

	private ResultActions update(UUID user, String body) throws Exception {
		return as(user, patch(PATH).contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private ResultActions as(UUID user,
		org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, user.toString()));
	}

	private long count() {
		return jdbc.queryForObject("SELECT count(*) FROM user_notification_preferences WHERE user_id = ?", Long.class,
			userId);
	}

	private UUID createUser() {
		return users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
	}
}
