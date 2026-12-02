package a509.sai42.analysis.service;

import java.time.Clock;
import java.time.Instant;
import java.util.*;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.analysis.api.AnalysisNoticeSource;
import a509.sai42.analysis.api.AnalysisNoticeSource.RuleTarget;
import a509.sai42.analysis.api.RequiredInformationResult;
import a509.sai42.analysis.api.RequiredInformationResult.*;
import a509.sai42.analysis.repository.AnalysisQueryRepository;
import a509.sai42.analysis.repository.AnalysisQueryRepository.RequiredCondition;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.recommendation.api.NoticeCardSource;

/**
 * 회사 단위 필요 정보(§14 1단계, 11-10). 게시된 분석의 필수 부족 조건을 같은 정보끼리 묶는다. §11에서 자격 미충족 분석도 게시하므로
 * 채점 전 보류 판정(2단계)은 두지 않는다.
 * <ul>
 *   <li>권한: 연결된 회원·관리자({@code requireConnectedMember}). 관리자 후보는 소속 확인 필요로 거절된다. 근거 범위는 COMPANY_SHARED뿐이다.</li>
 *   <li>원천: 110 COMPANY_INFO_REQUIRED 조건과 112 정형 제한 필터(업종·지역)의 회사 정보 부족 행
 *       ({@link RequiredInformationActionResolver#byStructuredFilter}). 정형 판정은 010에 그 조건이 없어도 남으므로 함께 본다.</li>
 *   <li>묶음: 010 행은 BE2 {@code ruleTargets}의 subject·대상 코드 → {@link RequiredInformationActionResolver}. 포트가 값을 주지 않거나
 *       키를 만들 수 없으면 미분류다. 필터 행은 필수(참가 자격 제한)로 센다.</li>
 *   <li>공고: 취소·마감 지남은 뺀다. 공고 수는 부모 공고 기준(포트 값이 없으면 신청 단위 기준)이며 필수 조건만 센다.</li>
 *   <li>{@code resolvesNoticeCount}: 이 묶음이 그 공고의 마지막 남은 부족 묶음이고, 자격 요약이 원문 확인 필요가 아닌 공고만 센다
 *       (원문 확인이 남으면 정보를 채워도 판정되지 않는다). 대상을 모르는 010 행은 필수일 수 있으므로 막는 쪽으로 본다.</li>
 * </ul>
 */
@Service
public class RequiredInformationQueryService {

	static final int PORT_BATCH = 200;

	private final MembershipQueryService memberships;
	private final AnalysisQueryRepository repository;
	private final ObjectProvider<AnalysisNoticeSource> notices;
	private final ObjectProvider<NoticeCardSource> cards;
	private final CompanyProfileQueryService profiles;
	private final Clock clock;

	@Autowired
	public RequiredInformationQueryService(MembershipQueryService memberships, AnalysisQueryRepository repository,
		ObjectProvider<AnalysisNoticeSource> notices, ObjectProvider<NoticeCardSource> cards, CompanyProfileQueryService profiles) {
		this(memberships, repository, notices, cards, profiles, Clock.systemUTC());
	}

	RequiredInformationQueryService(MembershipQueryService memberships, AnalysisQueryRepository repository,
		ObjectProvider<AnalysisNoticeSource> notices, ObjectProvider<NoticeCardSource> cards, CompanyProfileQueryService profiles,
		Clock clock) {
		this.memberships = memberships;
		this.repository = repository;
		this.notices = notices;
		this.cards = cards;
		this.profiles = profiles;
		this.clock = clock;
	}

	/** @param knownParent 포트가 알려 준 부모 공고(신청 단위가 아니면 noticeId와 같다). 포트 값이 없으면 null */
	private record Entry(RequiredCondition row, RuleTarget target, UUID knownParent, NoticeCardSource.Card card,
						 Optional<RequiredInformationActionResolver.Action> action) {
		/** 집계 기준 공고: 부모 공고, 모르면 신청 단위 공고. */
		UUID parent() {
			return knownParent != null ? knownParent : row.noticeId();
		}

		boolean filter() {
			return row.filterCode() != null;
		}

		boolean mandatory() {
			return filter() || target != null && target.mandatory();
		}

		/** 공고를 판정 가능하게 만들기 전에 채워야 할 수 있는 조건(필수, 또는 대상을 몰라 필수인지 모르는 010 행). */
		boolean blocking() {
			return mandatory() || !filter() && target == null;
		}

		String requirement() {
			return target == null ? null : target.requirement();
		}

		String groupKey() {
			return action.map(a -> "K:" + a.key()).orElseGet(() -> "U:" + (requirement() != null ? requirement() : row.ruleId().toString()));
		}
	}

	@Transactional(readOnly = true)
	public RequiredInformationResult requiredInformation(UUID user, UUID company) {
		memberships.requireConnectedMember(user, company);
		var source = notices.getIfAvailable();
		var cardSource = cards.getIfAvailable();
		if (source == null || cardSource == null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
		var version = profiles.findLatestProfileVersion(company, DataBasis.COMPANY_SHARED);
		Long profileVersion = version.isPresent() ? version.getAsLong() : null;

		List<RequiredCondition> rows = repository.requiredConditions(company,
			RequiredInformationActionResolver.STRUCTURED_COMPANY_INFO_REASONS.keySet());
		if (rows.isEmpty()) return new RequiredInformationResult(profileVersion, List.of(), List.of());
		Map<UUID, UUID> versions = new LinkedHashMap<>(), ruleVersions = new LinkedHashMap<>();
		for (var r : rows) {
			versions.putIfAbsent(r.noticeId(), r.noticeVersionId());
			if (r.ruleId() != null) ruleVersions.putIfAbsent(r.noticeId(), r.noticeVersionId());
		}
		// (신청 단위 공고, ruleId) → 대상: 같은 부모 공고의 신청 단위끼리 ruleId가 겹쳐도 공고별로 따로 둔다
		Map<List<UUID>, RuleTarget> targets = new HashMap<>();
		List<UUID> ids = new ArrayList<>(ruleVersions.keySet());
		for (int from = 0; from < ids.size(); from += PORT_BATCH) {
			Map<UUID, UUID> batch = new LinkedHashMap<>();
			ids.subList(from, Math.min(ids.size(), from + PORT_BATCH)).forEach(id -> batch.put(id, ruleVersions.get(id)));
			var found = source.ruleTargets(batch);
			if (found == null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
			found.forEach((noticeId, list) -> {
				if (!batch.containsKey(noticeId) || list == null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
				for (var t : list) {
					if (!noticeId.equals(t.noticeId())) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
					targets.put(List.of(noticeId, t.ruleId()), t);
				}
			});
		}
		Map<UUID, UUID> parents = new HashMap<>();
		targets.values().forEach(t -> parents.putIfAbsent(t.noticeId(), t.parentNoticeId()));
		Set<NoticeCardSource.Key> keys = new LinkedHashSet<>();
		versions.forEach((id, v) -> keys.add(new NoticeCardSource.Key(id, v)));
		var cardMap = cardSource.cards(keys);
		if (cardMap == null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);

		Instant now = clock.instant();
		List<Entry> entries = new ArrayList<>();
		for (var row : rows) {
			var card = cardMap.get(new NoticeCardSource.Key(row.noticeId(), row.noticeVersionId()));
			if (card == null || card.cancelled() || card.deadline() != null && card.deadline().at().isBefore(now)) continue;
			UUID parent = parents.get(row.noticeId());
			if (row.filterCode() != null) {
				var action = RequiredInformationActionResolver.byStructuredFilter(row.filterCode(), row.filterReason());
				if (action.isPresent()) entries.add(new Entry(row, null, parent, card, action)); // 원문 확인 사유는 이 API 대상이 아니다
				continue;
			}
			var target = targets.get(List.of(row.noticeId(), row.ruleId()));
			if (target != null && "LOGICAL".equals(target.ruleKind())) continue;
			var action = target == null ? Optional.<RequiredInformationActionResolver.Action>empty()
				: RequiredInformationActionResolver.bySubject(target.subject(), target.targets());
			entries.add(new Entry(row, target, parent, card, action));
		}

		// 공고별로 막고 있는 묶음: "이 정보가 마지막 남은 부족 조건"인지 세는 데 쓴다
		Map<UUID, Set<String>> blockingGroupsByNotice = new HashMap<>();
		for (var e : entries)
			if (e.blocking()) blockingGroupsByNotice.computeIfAbsent(e.row().noticeId(), k -> new HashSet<>()).add(e.groupKey());

		Map<String, List<Entry>> groups = new LinkedHashMap<>();
		for (var e : entries) groups.computeIfAbsent(e.groupKey(), k -> new ArrayList<>()).add(e);

		List<Item> items = new ArrayList<>();
		List<Unclassified> unclassified = new ArrayList<>();
		for (var group : groups.entrySet()) {
			var list = group.getValue();
			var refs = refs(list);
			Set<UUID> waiting = new HashSet<>(), resolves = new HashSet<>();
			for (var e : list) {
				if (!e.mandatory()) continue;
				waiting.add(e.parent());
				if (!"SOURCE_REVIEW_REQUIRED".equals(e.row().eligibilitySummary())
					&& blockingGroupsByNotice.getOrDefault(e.row().noticeId(), Set.of()).equals(Set.of(group.getKey())))
					resolves.add(e.parent());
			}
			String requirement = requirement(list);
			var action = list.getFirst().action();
			if (action.isPresent()) {
				var a = action.get();
				items.add(new Item(a.key(), a.category(), a.requestedField(), a.documentType(), a.targets(), requirement,
					waiting.size(), resolves.size(), refs));
			} else {
				// 미분류: noticeCount와 notices를 같은 기준으로 맞춘다(FE 11-12 보완 요청). 필수이거나 필수인지 모르는(대상 없는 010)
				// 조건만 세고 싣는다. 선택으로 확인된 조건뿐인 묶음은 싣지 않는다("공고 0건"과 공고 목록이 함께 보이지 않게).
				var counted = list.stream().filter(Entry::blocking).toList();
				if (counted.isEmpty()) continue;
				Set<UUID> listed = new HashSet<>();
				for (var e : counted) listed.add(e.parent());
				unclassified.add(new Unclassified(requirement(counted), listed.size(), refs(counted)));
			}
		}
		items.sort(Comparator.comparingInt(Item::resolvesNoticeCount).reversed().thenComparing(Comparator.comparingInt(Item::noticeCount).reversed())
			.thenComparing(Item::key));
		return new RequiredInformationResult(profileVersion, items, unclassified);
	}

	/** 마감 가까운 순(마감 없음은 뒤), 공고당 한 번, 최대 {@link RequiredInformationResult#NOTICE_LIMIT}건. */
	private static List<NoticeRef> refs(List<Entry> list) {
		Map<UUID, NoticeRef> byNotice = new LinkedHashMap<>();
		for (var e : list) {
			var previous = byNotice.get(e.row().noticeId());
			boolean mandatory = e.mandatory() || previous != null && previous.mandatory();
			byNotice.put(e.row().noticeId(), new NoticeRef(e.row().noticeId(), e.knownParent(), e.card().title(),
				e.card().deadline() == null ? null : e.card().deadline().at(), mandatory, e.row().reanalysis()));
		}
		return byNotice.values().stream()
			.sorted(Comparator.comparing(NoticeRef::deadline, Comparator.nullsLast(Comparator.naturalOrder()))
				.thenComparing(NoticeRef::noticeId))
			.limit(RequiredInformationResult.NOTICE_LIMIT).toList();
	}

	/** 마감이 가장 가까운 공고의 조건 원문(포트가 원문을 주지 않거나 필터 행뿐이면 null). */
	private static String requirement(List<Entry> list) {
		return list.stream().filter(e -> e.requirement() != null)
			.min(Comparator.comparing((Entry e) -> e.card().deadline() == null ? null : e.card().deadline().at(),
				Comparator.nullsLast(Comparator.naturalOrder())))
			.map(Entry::requirement).orElse(null);
	}
}
