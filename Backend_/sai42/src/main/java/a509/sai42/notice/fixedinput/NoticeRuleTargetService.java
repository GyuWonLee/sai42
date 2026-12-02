package a509.sai42.notice.fixedinput;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE3 회사 단위 필요 정보 API용 조건 일괄 조회(BE3 11-10 요청·확정 형식). BE3가 넘긴 고정 공고 버전마다 분석 입력과 같은 원천
 * (채택 묶음의 010, {@link NoticeFixedInputService#eligibilityInput})에서 조건을 읽는다. 현재 버전으로 바꾸지 않는다.
 *
 * <ul>
 *   <li>한 번에 최대 {@value #MAX_VERSIONS}개. 넘으면 {@link IllegalArgumentException}.</li>
 *   <li>모르는 버전과 자격 영역이 아직 준비되지 않은 버전은 결과에서 뺀다. 자격 조건 없음이 확정된 버전은 빈 목록이다.
 *       조회 자체가 실패하면 예외가 그대로 나간다(빈 결과와 구분).</li>
 *   <li>{@code subject}는 010 {@code predicate_json.comparison.subject} 그대로(없으면 null). {@code category}는 8.2 조건 분류와 같은 값
 *       ({@code predicate_json.ruleType}, 없으면 rule_kind).</li>
 *   <li>{@code targets}는 대상 코드·이름 쌍 목록이며 null이 아니다. 010 v3 비교 칸에 {@code targetCode}가 있으면(인증 코드·규모 등급 등,
 *       AI 사전 {@code dictionaryVersion} 기준) 그 코드와 원문 대상 이름({@code target})을 하나 싣는다(BE3 11-12 요청). 코드가 없으면
 *       빈 목록이다 — v2 이하 결과, 면허·업종·지역은
 *       010과 정형값 연결이 없어 빈 목록이다(면허·지역은 정형 제한 포트로, BE3 회신 대기).</li>
 * </ul>
 */
@Service
public class NoticeRuleTargetService {

	public static final int MAX_VERSIONS = 200;

	/** 비교 대상(코드·화면 이름). */
	public record Target(String code, String name) {

		public Target {
			Objects.requireNonNull(code);
		}
	}

	/**
	 * @param noticeId       신청 단위 공고(그 버전의 공고)
	 * @param parentNoticeId 부모 공고. 신청 단위가 아니면 noticeId와 같다
	 * @param requirement    조건 원문(제목 — 설명, 8.2 조건 문구와 같음)
	 * @param ruleKind       CONDITION·LOGICAL
	 */
	public record RuleTarget(UUID ruleId, UUID noticeId, UUID parentNoticeId, String category, String subject,
							 String requirement, boolean mandatory, String ruleKind, List<Target> targets) {

		public RuleTarget {
			targets = List.copyOf(targets);
		}
	}

	private final NoticeFixedInputService fixedInputs;
	private final JsonMapper json;

	public NoticeRuleTargetService(NoticeFixedInputService fixedInputs, JsonMapper json) {
		this.fixedInputs = fixedInputs;
		this.json = json;
	}

	/** @return 넘긴 순서대로 버전 id → 그 버전의 조건 목록(010 순서). 모르는·준비 안 된 버전은 없다 */
	public Map<UUID, List<RuleTarget>> ruleTargets(Collection<UUID> noticeVersionIds) {
		LinkedHashSet<UUID> versions = new LinkedHashSet<>(noticeVersionIds);
		if (versions.size() > MAX_VERSIONS) {
			throw new IllegalArgumentException("공고 버전은 한 번에 " + MAX_VERSIONS + "개까지입니다: " + versions.size());
		}
		Map<UUID, List<RuleTarget>> result = new LinkedHashMap<>();
		for (UUID version : versions) {
			Optional<NoticeFixedInputService.EligibilityInput> found = fixedInputs.eligibilityInput(Objects.requireNonNull(version));
			if (found.isEmpty() || NoticeFixedInput.NOT_READY.equals(found.get().eligibility().status())) {
				continue;
			}
			NoticeFixedInputService.EligibilityInput input = found.get();
			List<RuleTarget> targets = new ArrayList<>();
			for (NoticeFixedInput.Rule rule : input.rules()) {
				JsonNode predicate = rule.predicateJson() == null ? null : json.readTree(rule.predicateJson());
				String category = text(predicate, "ruleType");
				String subject = predicate == null ? null : text(predicate.get("comparison"), "subject");
				String requirement = rule.description() == null ? rule.title() : rule.title() + " — " + rule.description();
				targets.add(new RuleTarget(rule.ruleId(), input.noticeId(), input.parentNoticeId(),
					category == null ? rule.kind() : category, subject, requirement, rule.mandatory(), rule.kind(),
					targetsOf(predicate == null ? null : predicate.get("comparison"))));
			}
			result.put(version, List.copyOf(targets));
		}
		return result;
	}

	/** 010 v3 비교 칸의 대상 코드(targetCode)와 원문 대상 이름(target). 코드가 없으면 빈 목록. */
	static List<Target> targetsOf(JsonNode comparison) {
		String code = text(comparison, "targetCode");
		return code == null ? List.of() : List.of(new Target(code, text(comparison, "target")));
	}

	private static String text(JsonNode node, String field) {
		if (node == null || !node.isObject()) {
			return null;
		}
		JsonNode value = node.get(field);
		return value == null || !value.isString() || value.asString().isBlank() ? null : value.asString();
	}
}
