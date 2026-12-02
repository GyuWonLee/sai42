package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import a509.sai42.integration.ai.structuring.StructuringApiException;
import a509.sai42.integration.ai.structuring.StructuringPostprocessApiClient;
import a509.sai42.notice.structuring.PostprocessRequest.Extraction;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 추출 버전을 AI 구조화 스펙(계약 표본 spec-v4.2.json)에서 읽는다. 실제 AI 호출 없음. */
class AiSpecExtractionSourceTest {

	private final JsonMapper json = JsonMapper.builder().build();

	/** 계약 표본(spec-v4.2.json)은 응답의 extraction 객체다. */
	private ObjectNode extraction() throws Exception {
		try (InputStream in = Objects.requireNonNull(getClass()
			.getResourceAsStream("/contracts/ai-structuring-v2/spec-v4.2.json"))) {
			return (ObjectNode) json.readTree(in);
		}
	}

	/** AI structuring_spec 응답 모양(AI 리뷰 P1): 버전 칸은 extraction 안에 있다. */
	private ObjectNode spec() throws Exception {
		ObjectNode response = json.createObjectNode();
		var supported = response.putArray("supportedSchemas");
		supported.addObject().put("major", 1).put("version", "postprocess/v1");
		supported.addObject().put("major", 2).put("version", "postprocess/v2");
		response.put("recommendedMajor", 2);
		response.set("extraction", extraction());
		response.putObject("derivedStatuses");
		return response;
	}

	private PostprocessRequest normal01() throws Exception {
		try (InputStream in = Objects.requireNonNull(getClass()
			.getResourceAsStream("/contracts/ai-structuring-v2/normal/01.request.json"))) {
			return json.readValue(in, PostprocessRequest.class);
		}
	}

	@Test
	void 스펙_표본의_버전은_계약_표본_요청의_extraction과_같다() throws Exception {
		assertThat(AiSpecExtractionSource.parse(spec())).contains(normal01().extraction());
	}

	@Test
	void 요청_버전이_다르거나_버전_칸이_비면_쓰지_않는다() throws Exception {
		// BE2가 지원하지 않는 major(2·3 밖)는 쓰지 않는다
		ObjectNode otherMajor = spec();
		((ObjectNode) otherMajor.get("extraction")).put("requiredSchemaMajor", 4);
		assertThat(AiSpecExtractionSource.parse(otherMajor)).isEmpty();

		// 지원 목록에 기본 스펙의 major가 없으면 쓰지 않는다
		ObjectNode unsupported = spec();
		unsupported.putArray("supportedSchemas").addObject().put("major", 3).put("version", "postprocess/v3");
		assertThat(AiSpecExtractionSource.parse(unsupported)).isEmpty();

		ObjectNode noPrompt = spec();
		((ObjectNode) noPrompt.get("extraction").get("stage2")).remove("promptVersion");
		assertThat(AiSpecExtractionSource.parse(noPrompt)).isEmpty();

		ObjectNode blankProfile = spec();
		((ObjectNode) blankProfile.get("extraction")).put("profile", " ");
		assertThat(AiSpecExtractionSource.parse(blankProfile)).isEmpty();

		// 버전 칸을 최상위에 둔 모양(extraction 없음)은 실제 응답이 아니다 — 읽지 않는다
		assertThat(AiSpecExtractionSource.parse(extraction())).isEmpty();
		assertThat(AiSpecExtractionSource.parse(null)).isEmpty();
	}

	@Test
	void v3_기본_스펙이면_그_major로_요청하고_v2_스펙은_그대로_2로_요청한다() throws Exception {
		// AI 11-12 전환 절차: AI가 v2·v3 공존 배포(기본 major2) → BE2 v3 대응 배포 → 기본 스펙을 major3으로
		assertThat(AiSpecExtractionSource.parse(spec())).get().extracting(PostprocessRequest.Extraction::schemaMajor).isEqualTo(2);
		ObjectNode v3 = spec();
		((ObjectNode) v3.get("extraction")).put("requiredSchemaMajor", 3).put("profile", "v5");
		var both = v3.putArray("supportedSchemas");
		both.addObject().put("major", 2).put("version", "postprocess/v2");
		both.addObject().put("major", 3).put("version", "postprocess/v3");
		assertThat(AiSpecExtractionSource.parse(v3)).get().satisfies(e -> {
			assertThat(e.schemaMajor()).isEqualTo(3);
			assertThat(e.profile()).isEqualTo("v5");
		});
	}

	@Test
	void 성공한_값은_잠시_기억하고_실패는_기억하지_않는다() throws Exception {
		JsonNode good = spec();
		AtomicInteger calls = new AtomicInteger();
		boolean[] fail = {true};
		Instant[] now = {Instant.parse("2026-11-11T05:00:00Z")};
		Clock clock = new Clock() {
			@Override
			public ZoneOffset getZone() {
				return ZoneOffset.UTC;
			}

			@Override
			public Clock withZone(java.time.ZoneId zone) {
				return this;
			}

			@Override
			public Instant instant() {
				return now[0];
			}
		};
		AiSpecExtractionSource source = new AiSpecExtractionSource(() -> {
			calls.incrementAndGet();
			if (fail[0]) {
				throw new StructuringApiException(404, StructuringApiException.UNRECOGNIZED_ERROR, null, "없음");
			}
			return good;
		}, clock);

		// AI 미배포(스펙 경로 없음): empty, 다음에 다시 묻는다
		assertThat(source.current()).isEmpty();
		fail[0] = false;
		Extraction first = source.current().orElseThrow();
		assertThat(calls.get()).isEqualTo(2);
		// TTL 안에서는 다시 묻지 않는다
		now[0] = now[0].plus(AiSpecExtractionSource.TTL).minusSeconds(1);
		assertThat(source.current()).contains(first);
		assertThat(calls.get()).isEqualTo(2);
		// TTL이 지나면 다시 묻는다
		now[0] = now[0].plusSeconds(2);
		assertThat(source.current()).contains(first);
		assertThat(calls.get()).isEqualTo(3);

		// 클라이언트 빈이 없으면(null) 항상 empty
		assertThat(new AiSpecExtractionSource(() -> null, clock).current()).isEmpty();
	}

	@Test
	void 클라이언트는_스펙을_GET으로_토큰과_함께_읽고_오류는_예외로_올린다() throws Exception {
		RestClient.Builder builder = RestClient.builder().baseUrl("https://ai.example.test");
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		StructuringPostprocessApiClient client = new StructuringPostprocessApiClient(builder.build(), "t", json);
		server.expect(requestTo("https://ai.example.test/internal/v1/structuring/spec")).andExpect(method(HttpMethod.GET))
			.andExpect(header("Authorization", "Bearer t"))
			.andRespond(withSuccess(json.writeValueAsString(spec()), MediaType.APPLICATION_JSON));
		server.expect(requestTo("https://ai.example.test/internal/v1/structuring/spec"))
			.andRespond(withStatus(HttpStatus.NOT_FOUND));

		assertThat(AiSpecExtractionSource.parse(client.spec())).contains(normal01().extraction());
		org.assertj.core.api.Assertions.assertThatThrownBy(client::spec).isInstanceOf(StructuringApiException.class);
		server.verify();
	}
}
