package a509.sai42.notice.structuring;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import a509.sai42.integration.ai.structuring.StructuringPostprocessApiClient;
import a509.sai42.notice.structuring.PostprocessRequest.Extraction;
import tools.jackson.databind.JsonNode;

/**
 * 후처리 요청의 추출 버전({@link Extraction})을 AI 구조화 스펙 조회({@code GET /internal/v1/structuring/spec})에서 읽는다.
 *
 * <ul>
 *   <li>값: 응답의 {@code extraction} 객체 안 {@code profile}·{@code schemaVersion}·{@code segmentationVersion}·
 *       {@code stage1.promptVersion}·{@code stage2.promptVersion}(계약 표본 {@code spec-v4.2.json} = 그 {@code extraction}).
 *       하나라도 비면 쓰지 않는다.</li>
 *   <li>{@code extraction.requiredSchemaMajor}가 BE2가 지원하는 요청 버전({@link PostprocessRequest#SUPPORTED_MAJORS})이 아니거나,
 *       {@code supportedSchemas}에 그 버전이 없으면 쓰지 않는다 — AI가 다른 계약으로 바뀌었는데 옛 요청을 보내지 않도록.</li>
 *   <li>성공한 값은 {@link #TTL} 동안 다시 묻지 않는다. 실패(AI 미배포·스펙 경로 없음·형식 다름)는 기억하지 않고 empty — 그러면
 *       {@link PostprocessModelStage#available()}이 false라 실행기가 새 시도를 시작하지 않는다.</li>
 *   <li>AI 주소가 없어 클라이언트 빈이 없으면 항상 empty.</li>
 * </ul>
 */
@Component
public class AiSpecExtractionSource implements StructuringExtractionSource {

	private static final Logger log = LoggerFactory.getLogger(AiSpecExtractionSource.class);

	static final Duration TTL = Duration.ofMinutes(10);

	private final Supplier<JsonNode> spec;
	private final Clock clock;
	private Extraction cached;
	private Instant cachedAt;

	@Autowired
	public AiSpecExtractionSource(ObjectProvider<StructuringPostprocessApiClient> client, Clock clock) {
		this(() -> {
			StructuringPostprocessApiClient c = client.getIfAvailable();
			return c == null ? null : c.spec();
		}, clock);
	}

	/** 스펙 조회를 직접 넘기는 생성자(시험용). null을 돌려주면 클라이언트 없음과 같다. */
	AiSpecExtractionSource(Supplier<JsonNode> spec, Clock clock) {
		this.spec = spec;
		this.clock = clock;
	}

	@Override
	public synchronized Optional<Extraction> current() {
		Instant now = clock.instant();
		if (cached != null && cachedAt != null && now.isBefore(cachedAt.plus(TTL))) {
			return Optional.of(cached);
		}
		JsonNode node;
		try {
			node = spec.get();
		} catch (RuntimeException e) {
			log.warn("AI 구조화 스펙 조회 실패: {}", e.toString());
			return Optional.empty();
		}
		Optional<Extraction> parsed = parse(node);
		if (parsed.isPresent()) {
			cached = parsed.get();
			cachedAt = now;
		} else if (node != null) {
			log.warn("AI 구조화 스펙을 쓸 수 없습니다(버전 칸 누락 또는 requiredSchemaMajor 불일치)");
		}
		return parsed;
	}

	/**
	 * 스펙 응답 모양(AI 리뷰 P1, AI {@code structuring_spec}):
	 * {@code {supportedSchemas: [{major, version}], recommendedMajor, extraction: {profile, schemaVersion, segmentationVersion,
	 * stage1: {promptVersion}, stage2: {promptVersion}, requiredSchemaMajor, …}, …}}. 버전 칸은 <b>{@code extraction} 안</b>에 있다
	 * (계약 표본 {@code spec-v4.2.json}은 그 {@code extraction} 객체다).
	 */
	static Optional<Extraction> parse(JsonNode response) {
		if (response == null || !response.isObject()) {
			return Optional.empty();
		}
		JsonNode spec = response.path("extraction");
		if (!spec.isObject()) {
			return Optional.empty();
		}
		// 요청 major = AI 기본 스펙의 requiredSchemaMajor. BE2가 지원하는 major(2·3)일 때만 받는다(AI 11-12 v3 전환 절차:
		// AI가 v2·v3 공존을 배포하고 기본 스펙을 2로 유지 → BE2 v3 대응 배포 → 기본 스펙을 3으로)
		JsonNode major = spec.path("requiredSchemaMajor");
		if (!major.isIntegralNumber() || !PostprocessRequest.SUPPORTED_MAJORS.contains(major.asInt())) {
			return Optional.empty();
		}
		int requestMajor = major.asInt();
		// 지원 목록이 오면 그 major가 그 안에 있어야 한다
		JsonNode supported = response.path("supportedSchemas");
		if (supported.isArray()) {
			boolean ok = false;
			for (JsonNode s : supported) {
				ok |= s.path("major").isIntegralNumber() && s.path("major").asInt() == requestMajor;
			}
			if (!ok) {
				return Optional.empty();
			}
		}
		String profile = text(spec.path("profile"));
		String schema = text(spec.path("schemaVersion"));
		String segmentation = text(spec.path("segmentationVersion"));
		String stage1 = text(spec.path("stage1").path("promptVersion"));
		String stage2 = text(spec.path("stage2").path("promptVersion"));
		if (profile == null || schema == null || segmentation == null || stage1 == null || stage2 == null) {
			return Optional.empty();
		}
		return Optional.of(new Extraction(profile, schema, segmentation, stage1, stage2, requestMajor));
	}

	private static String text(JsonNode node) {
		return node.isString() && !node.asString().isBlank() ? node.asString() : null;
	}
}
