package a509.sai42.analysis.worker;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import a509.sai42.analysis.eligibility.ServerEligibilityJudgments;
import a509.sai42.analysis.eligibility.StructuredEligibilityService;
import a509.sai42.analysis.eligibility.comparison.CertificationJudge;
import a509.sai42.analysis.input.CompanyAnalysisInputAssembler;
import a509.sai42.analysis.input.FixedRevisionEvidence;
import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CandidateMapping;
import a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput;
import a509.sai42.analysis.llm.api.AllowedEvidence;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.ClassificationInput;
import a509.sai42.analysis.llm.api.DocumentExtractionInput;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse;
import a509.sai42.analysis.llm.api.EvidenceDomain;
import a509.sai42.analysis.llm.api.CanonicalHashing;
import a509.sai42.analysis.llm.api.EvidenceRef;
import a509.sai42.analysis.llm.api.OfficialScoringPolicy;
import a509.sai42.analysis.llm.application.MappedNoticeExtractionApproval;
import a509.sai42.analysis.llm.application.NoticeExtractionApproval;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.ProfileItem;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 운영 추출 승인 조립기(§3 ③-2, 설계안 `사이42_BE3_설계안_추출승인조립기·3단계부품·종단시험_2026-11-12.md` 3절).
 * BE2 대응·고정 입력을 받은 {@link MappedNoticeExtractionApproval}이 부른다. seed는 이 분석이 이미 고정한 값(101·054·003·056)으로만 만들고,
 * 공식 항목·과업은 비워 둔다(3단계 서비스가 승인된 1단계 추출에서 다시 만든다).
 * <ul>
 *   <li>요청 ID·실행 버전: 101 {@code fixed_input_json.execution}(입력 고정 때 정한 값). 분류 프롬프트 버전은 같은 버전으로 만든 실행 구성에서 읽는다.</li>
 *   <li>자격 판정: {@link ServerEligibilityJudgments}(합의된 판정기, 모르는 것은 원문 확인). 모든 규칙의 판정을 서버 판정으로 싣는다.</li>
 *   <li>자격 규칙 공고 근거: 규칙의 {@code evidenceSpanIds}(BE2 포트)와 겹치는 추출 인용 span으로 만든다 — {@code ExtractedCriteriaAssembler}가 만드는 참조와 같은 식.</li>
 *   <li>회사 근거: 고정 프로필의 사용 가능한 056(본문 해시가 확인된 것만).</li>
 *   <li>기준 카탈로그: 카탈로그 공급자(v1은 빈 카탈로그, AI 확인 11-12).</li>
 *   <li>공식 채점 정책: BE3 방식 코드 → 정량/정성. {@code PRICE}는 정량(방식 코드는 보존, 가격 점수는 만들지 않음), 정성 최저점은 null(AI 확인 11-12).</li>
 * </ul>
 */
public final class OperationalApprovedAssembler implements MappedNoticeExtractionApproval.ApprovedAssembler {

	/** 기준 카탈로그 공급자. 없는 버전이면 예외. */
	@FunctionalInterface
	public interface CatalogSource {
		List<ClassificationInput.CatalogCriterion> catalog(String version);
	}

	/** 회사 근거의 고정 조각 이름(056 행 하나 = 조각 하나, 해시는 BE1 canonicalText 그대로). */
	static final String COMPANY_FRAGMENT = "canonical";
	/** 회원 입력·회원 제출 문서 출처(BE1 고정 프로필 형식). 공공 출처(예: FSC_CORP_OUTLINE)는 회원 입력이 아니다. */
	static final Set<String> MEMBER_SOURCES = Set.of("USER_SUPPLEMENT", "COMPANY_DOCUMENT");

	private final NamedParameterJdbcTemplate jdbc;
	private final CompanyAnalysisInputAssembler company;
	private final StructuredEligibilityService structured;
	private final AnalysisFixedRequestLoader.ManifestSource manifests;
	private final CatalogSource catalog;
	private final ServerEligibilityJudgments judgments = new ServerEligibilityJudgments();
	private final JsonMapper json = new JsonMapper();

	public OperationalApprovedAssembler(NamedParameterJdbcTemplate jdbc, CompanyAnalysisInputAssembler company, StructuredEligibilityService structured,
		AnalysisFixedRequestLoader.ManifestSource manifests, CatalogSource catalog) {
		this.jdbc = Objects.requireNonNull(jdbc);
		this.company = Objects.requireNonNull(company);
		this.structured = Objects.requireNonNull(structured);
		this.manifests = Objects.requireNonNull(manifests);
		this.catalog = Objects.requireNonNull(catalog);
	}

	/** 추출 없는 승인의 추출 체크섬 자리(Approved 불변식상 값이 필요하다). 원장 CALL은 없으므로 대조 대상이 아니다. */
	public static final String NO_EXTRACTION_CHECKSUM = CanonicalHashing.sha256(Map.of("extraction", "NONE_NO_OFFICIAL_CRITERIA_V1"));

	@Override
	public NoticeExtractionApproval.Approved assemble(DocumentExtractionInput input, DocumentExtractionResponse candidates, FixedInput fixed,
		CandidateMapping mapping, Map<UUID, String> methods) {
		var scope = new NoticeExtractionApproval.FixedScope(input.analysisId(), input.companyId(), input.dataBasis(), input.profileRevisionId(),
			input.noticeVersionId(), fixed.bundleId(), fixed.pointerSeq());
		return approve(scope, fixed, spanRefs(candidates, mapping), mapping.candidateIds(), methods, mapping.citationSpans(), scoringPolicy(methods, candidates, mapping),
			candidates.checksum());
	}

	/**
	 * 추출·분류 없는 승인: 평가 영역이 EMPTY_CONFIRMED이고 012가 0건인 공고. seed·서버 자격 판정·판정 근거만 만들고
	 * 공식 채점 정책은 null(채점 대상 없음). 기준이 하나라도 있으면 이 길이 아니다.
	 */
	@Override
	public NoticeExtractionApproval.Approved assembleWithoutExtraction(NoticeExtractionApproval.FixedScope scope, FixedInput fixed) {
		if (fixed.criteriaArea().status() != a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED || !fixed.criteria().isEmpty()) {
			throw notReady("CRITERIA_NOT_EMPTY_CONFIRMED: the extraction-free path needs a proven empty criteria area");
		}
		if (!fixed.bundleId().equals(scope.bundleId()) || fixed.pointerSeq() != scope.pointerSeq()) {
			throw notReady("ADOPTION_CHANGED: the fixed adoption differs from the analysed one");
		}
		return approve(scope, fixed, Map.of(), Map.of(), Map.of(), Map.of(), null, NO_EXTRACTION_CHECKSUM);
	}

	private NoticeExtractionApproval.Approved approve(NoticeExtractionApproval.FixedScope scope, FixedInput fixed, Map<UUID, Set<EvidenceRef>> spanRefs,
		Map<String, UUID> candidateIds, Map<UUID, String> methods,
		Map<String, List<a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CitationSpan>> citationSpans,
		OfficialScoringPolicy scoringPolicy, String extractionChecksum) {
		var row = analysisRow(scope);
		JsonNode execution = row.execution();
		if (execution == null || !execution.isObject()) throw notReady("EXECUTION_NOT_FIXED: the analysis has no fixed execution identity");
		String catalogVersion = text(execution, "criteriaCatalogVersion"), policyVersion = text(execution, "classificationPolicyVersion"),
			rubricVersion = text(execution, "rubricVersion"), classificationRequestId = text(execution, "classificationRequestId");
		if (catalogVersion == null || policyVersion == null || rubricVersion == null || classificationRequestId == null) {
			throw notReady("EXECUTION_NOT_FIXED: fixed execution identity is incomplete");
		}
		var manifest = manifests.create(catalogVersion, policyVersion, rubricVersion).assessment();

		var companyInput = company.assemble(scope.companyId(), scope.dataBasis(), scope.profileRevisionId(), row.profileVersion());
		var profile = companyInput.profile();
		var referenceDate = StructuredEligibilityService.referenceDate(fixed.dates());
		var structuredResult = structured.assess(scope.noticeVersionId(), profile, referenceDate);
		var judged = judgments.judge(fixed.eligibilityRules(), new ServerEligibilityJudgments.Inputs(companyInput.performance().records(),
			certifications(profile.items()), companySize(profile.items()), sizeMemberInput(profile.items()), fixed.dates(), scope.dataBasis(), structuredResult,
			companySizeEvidence(profile.items()), itemEvidence(profile.items())));

		List<ClassificationInput.EligibilityRule> rules = new ArrayList<>();
		for (var rule : fixed.eligibilityRules()) {
			var refs = new LinkedHashSet<EvidenceRef>();
			for (UUID span : rule.evidenceSpanIds()) refs.addAll(spanRefs.getOrDefault(span, Set.of()));
			rules.add(new ClassificationInput.EligibilityRule(rule.ruleId(), rule.parentRuleId(), rule.kind(), rule.logicalOperator(), rule.mandatory(),
				rule.requirement(), rule.applicationScope(), List.copyOf(refs)));
		}

		var versions = new ClassificationInput.FixedVersions(scope.profileRevisionId(), row.profileVersion(), row.profileHash(), scope.noticeVersionId(),
			row.noticeVersionNo(), String.valueOf(fixed.pointerSeq()), row.noticeInputHash(), row.structureVersion(), row.canonicalHash());
		var selection = new ClassificationInput.EvidenceSelection(manifest.evidenceSelection().method(), manifest.evidenceSelection().selectorVersion(),
			manifest.budget().maxCandidatesPerQuery());
		var seed = new ClassificationInput(UUID.fromString(classificationRequestId), scope.analysisId(), row.inputHash(), scope.companyId(),
			scope.dataBasis(), withNoticeScale(withCompanyScale(withNoticeDates(row.applicationContext(), fixed.dates()), companyInput),
				noticeAmounts(scope.noticeVersionId())), versions, catalogVersion, policyVersion, manifest.classification().promptVersion(),
			catalog.catalog(catalogVersion), rules, List.of(), List.of(), List.of(), companyEvidence(companyInput), selection, List.of());

		return new NoticeExtractionApproval.Approved(extractionChecksum, seed, candidateIds, methods,
			judged.outcome().judgments(), judged.outcome().summary(), scoringPolicy, citationSpans, judged.supportingEvidence());
	}

	/** Server-adopted facts, with only leaf methods supplemented by a separately recorded model response. */
	public NoticeExtractionApproval.Approved prepareAdopted(NoticeExtractionApproval.FixedScope scope,
			a509.sai42.analysis.llm.application.AdoptedNoticePreparation prepared) {
		var fixed=prepared.fixed();
		if(!scope.noticeVersionId().equals(fixed.noticeVersionId())||!scope.bundleId().equals(fixed.bundleId())||scope.pointerSeq()!=fixed.pointerSeq())
			throw notReady("ADOPTION_CHANGED: adopted source differs from the fixed scope");
		Map<UUID,Set<EvidenceRef>> refs=new LinkedHashMap<>();
		prepared.evidence().byEntity().values().forEach(spans->spans.forEach(s->refs.computeIfAbsent(s.spanId(),k->new java.util.LinkedHashSet<>())
			.add(a509.sai42.analysis.llm.application.AdoptedNoticePreparation.allowed(s).ref())));
		Map<UUID,String> serverMethods=new LinkedHashMap<>();prepared.scored().stream().filter(prepared::price).forEach(c->serverMethods.put(c.criterionId(),"PRICE"));
		var base=approve(scope,fixed,refs,Map.of(),serverMethods,Map.of(),null,prepared.checksum());
		return adoptedFacts(base,prepared,serverMethods);
	}

	public NoticeExtractionApproval.Approved assembleAdopted(NoticeExtractionApproval.FixedScope scope,
			a509.sai42.analysis.llm.application.AdoptedNoticePreparation prepared, Map<UUID,String> supplemented, String methodResponseChecksum) {
		var fixed=prepared.fixed();
		if(!scope.noticeVersionId().equals(fixed.noticeVersionId())||!scope.bundleId().equals(fixed.bundleId())||scope.pointerSeq()!=fixed.pointerSeq())
			throw notReady("ADOPTION_CHANGED: adopted source differs from the fixed scope");
		var expected=prepared.methodTargets().stream().map(c->c.criterionId()).collect(java.util.stream.Collectors.toSet());
		if(!supplemented.keySet().equals(expected)||supplemented.values().stream().anyMatch(v->!Set.of("QUALITATIVE","QUANTITATIVE").contains(v)))
			throw notReady("METHOD_MISSING: every non-price adopted leaf needs a verified method");
		Map<UUID,String> methods=new LinkedHashMap<>(supplemented);
		prepared.scored().stream().filter(prepared::price).forEach(c->methods.put(c.criterionId(),"PRICE"));
		Map<UUID,String> leafMethods=new LinkedHashMap<>();prepared.leaves().forEach(c->leafMethods.put(c.criterionId(),methods.get(c.criterionId())));
		Map<UUID,Set<EvidenceRef>> spanRefs=new LinkedHashMap<>();
		prepared.evidence().byEntity().values().forEach(spans->spans.forEach(s->spanRefs.computeIfAbsent(s.spanId(),k->new java.util.LinkedHashSet<>())
			.add(a509.sai42.analysis.llm.application.AdoptedNoticePreparation.allowed(s).ref())));
		String checksum=CanonicalHashing.sha256(Map.of("source",a509.sai42.analysis.llm.application.AdoptedNoticePreparation.VERSION,
			"adoptedInput",prepared.checksum(),"methodResponse",methodResponseChecksum));
		var accepted=approve(scope,fixed,spanRefs,Map.of(),methods,Map.of(),scoringPolicy(leafMethods),checksum);
		var full=adoptedFacts(accepted,prepared,methods);
		accepted.scoringPolicy().validate(full.fixedInput().officialCriteria());
		return full;
	}

	private static NoticeExtractionApproval.Approved adoptedFacts(NoticeExtractionApproval.Approved accepted,
			a509.sai42.analysis.llm.application.AdoptedNoticePreparation prepared,Map<UUID,String> methods) {
		var seed=accepted.fixedInput();var fixed=prepared.fixed();
		var official=prepared.scored().stream().map(c->new ClassificationInput.OfficialCriterion(c.criterionId(),
			a509.sai42.analysis.llm.application.AdoptedNoticePreparation.scoredParent(fixed,c),c.title(),c.officialPoints(),c.unit(),methods.get(c.criterionId()),
			c.scoringMethodText()==null?c.detail():java.util.Objects.toString(c.detail(),"")+" / "+c.scoringMethodText(),prepared.refs(c.criterionId()))).toList();
		var tasks=fixed.tasks().stream().map(t->new ClassificationInput.Task(t.taskId(),t.purpose(),t.technology(),t.deliverables(),t.scope(),prepared.refs(t.taskId()))).toList();
		var allowed=new ArrayList<>(seed.allowedEvidence());allowed.addAll(prepared.allowedEvidence());
		var full=new ClassificationInput(seed.classificationRequestId(),seed.analysisId(),seed.inputHash(),seed.companyId(),seed.dataBasis(),seed.applicationContext(),
			seed.fixedVersions(),seed.criteriaCatalogVersion(),seed.classificationPolicyVersion(),seed.promptVersion(),seed.criteriaCatalog(),seed.eligibilityRules(),official,tasks,
			seed.company(),allowed,seed.evidenceSelection(),seed.inputCoverage());
		return new NoticeExtractionApproval.Approved(accepted.extractionChecksum(),full,Map.of(),methods,accepted.judgments(),accepted.eligibilitySummary(),accepted.scoringPolicy(),Map.of(),accepted.judgmentEvidence());
	}

	/** 규모 항목(050 companySize)의 056 근거(규모 충족 판정의 근거, 11-13). */
	static List<UUID> companySizeEvidence(List<ProfileItem> items) {
		return items.stream().filter(i -> ProfileFields.COMPANY_SIZE.equals(i.field())).flatMap(i -> i.evidenceIds().stream()).distinct().toList();
	}

	/** 프로필 항목 ID → 056 근거 ID(정형 제한 충족 판정이 쓴 항목의 근거를 찾는다, 11-13). */
	static Map<UUID, List<UUID>> itemEvidence(List<ProfileItem> items) {
		Map<UUID, List<UUID>> evidence = new LinkedHashMap<>();
		for (var item : items) if (item.itemId() != null && !item.evidenceIds().isEmpty()) evidence.put(item.itemId(), List.copyOf(item.evidenceIds()));
		return evidence;
	}

	/** 공식 채점 정책(AI 확인 11-12): 정량·가격 → 정량, 그 밖 → 정성. 정성 최저점은 추출 계약에 칸이 없어 null. */
	static OfficialScoringPolicy scoringPolicy(Map<UUID, String> methods) {
		Map<UUID, OfficialScoringPolicy.Criterion> criteria = new LinkedHashMap<>();
		methods.forEach((id, method) -> criteria.put(id, new OfficialScoringPolicy.Criterion(
			"QUANTITATIVE".equals(method) || "PRICE".equals(method) ? OfficialScoringPolicy.Kind.QUANTITATIVE : OfficialScoringPolicy.Kind.QUALITATIVE,
			null)));
		return new OfficialScoringPolicy(criteria);
	}

	/**
	 * 공식 항목의 방식은 부모까지 보존하지만 정책은 실제 채점 잎만 담는다.
	 * ExtractedCriteriaAssembler와 같이 배점 없는 조상은 건너뛴다. 배점 없는 자식만 남은 부모는 자기 배점으로 잎이 된다.
	 * 누락된 잎의 방식이나 100점이 아닌 합계는 기존 OfficialScoringPolicy.validate가 계속 거절한다.
	 */
	static OfficialScoringPolicy scoringPolicy(Map<UUID, String> methods, DocumentExtractionResponse response, CandidateMapping mapping) {
		Map<String, DocumentExtractionResponse.Candidate> official = new LinkedHashMap<>();
		response.candidates().stream().filter(c -> c.kind().official()).forEach(c -> official.put(c.candidateId(), c));
		Set<UUID> parents = new LinkedHashSet<>();
		for (var candidate : official.values()) {
			if (candidate.maxScore() == null) continue;
			String parent = candidate.parentId();
			Set<String> visited = new LinkedHashSet<>();
			while (parent != null) {
				if (!visited.add(parent)) throw notReady("OFFICIAL_CRITERIA_CYCLE: official hierarchy has a cycle");
				var ancestor = official.get(parent);
				if (ancestor == null) throw notReady("OFFICIAL_CRITERIA_PARENT_MISSING: official parent is outside the extraction");
				if (ancestor.maxScore() != null) {
					UUID id = mapping.candidateIds().get(parent);
					if (id == null) throw notReady("OFFICIAL_CRITERIA_PARENT_UNMAPPED: official parent has no fixed identity");
					parents.add(id);
					break;
				}
				parent = ancestor.parentId();
			}
		}
		Map<UUID, String> leaves = new LinkedHashMap<>(methods);
		parents.forEach(leaves::remove);
		return scoringPolicy(leaves);
	}

	/** span ID → 그 span에 대응한 추출 인용 참조({@code ExtractedCriteriaAssembler}와 같은 식: 조각 {@code p{쪽}:{위치}}, 해시는 인용 문장). */
	static Map<UUID, Set<EvidenceRef>> spanRefs(DocumentExtractionResponse candidates, CandidateMapping mapping) {
		Map<UUID, Set<EvidenceRef>> refs = new LinkedHashMap<>();
		for (var candidate : candidates.candidates()) {
			var spans = mapping.citationSpans().get(candidate.candidateId());
			if (spans == null) continue;
			for (var citation : candidate.citations()) {
				for (var span : spans) {
					if (!span.matches(citation.documentId(), citation.page(), citation.location())) continue;
					refs.computeIfAbsent(span.spanId(), k -> new LinkedHashSet<>())
						.add(AllowedEvidence.ref(EvidenceDomain.NOTICE, span.spanId(), "p" + citation.page() + ":" + citation.location(), citation.quote()));
				}
			}
		}
		return refs;
	}

	/**
	 * 공고 날짜(11-16): 3단계 채점이 "공고일 기준 최근 N년" 같은 정량 기준을 계산하도록 고정 공고 날짜를 KST 날짜로 문맥에 싣는다
	 * ({@link a509.sai42.analysis.llm.application.AssessmentPromptFactory#NOTICE_DATES_CONTEXT_KEY}, 정렬된 JSON 문자열).
	 * {@code noticeDate}는 "공고일 기준" 판정과 같은 값(최초 게시일), 없는 날짜는 싣지 않으며 날짜가 하나도 없으면 문맥을 그대로 둔다.
	 */
	static Map<String, String> withNoticeDates(Map<String, String> context, a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates dates) {
		if (dates == null) return context;
		Map<String, String> values = new TreeMap<>();
		putKst(values, "noticeDate", dates.noticeDateBasis());
		putKst(values, "noticePublishedDate", dates.noticePublishedAt());
		putKst(values, "registrationDeadlineDate", dates.registrationDeadlineAt());
		putKst(values, "bidDeadlineDate", dates.bidDeadlineAt());
		if (values.isEmpty()) return context;
		Map<String, String> result = new TreeMap<>(context);
		result.put(a509.sai42.analysis.llm.application.AssessmentPromptFactory.NOTICE_DATES_CONTEXT_KEY, CanonicalHashing.canonicalJson(values));
		return result;
	}

	/** 공고 금액 한 줄(BE2 025 notice_amount, 나라장터 원천 값). */
	record NoticeAmount(String amountType, java.math.BigDecimal amount, String currency) {}

	/**
	 * 공고 금액(11-17): 나라장터 원천 값(추정가격·배정예산 등, BE2 025 notice_amount)을 읽는다. 그 공고 버전에 행이 없으면
	 * 부모 공고 버전(신청 단위)의 행을 쓴다. 금액이 비었거나 해석되지 않은 행은 뺀다. 통화가 비었고 원천이 나라장터면 KRW로 둔다
	 * (BE2 공고 목록 조회와 같은 규칙).
	 * 현재 공고 금액을 직접 조회한다. 공고 금액 조회 포트가 제공되면 해당 포트로 전환한다.
	 */
	List<NoticeAmount> noticeAmounts(UUID noticeVersionId) {
		var rows = jdbc.queryForList("""
			WITH target AS (
			    SELECT CASE WHEN EXISTS (SELECT 1 FROM notice_amount a WHERE a.opportunity_revision_id = r.id AND a.amount IS NOT NULL)
			                THEN r.id ELSE COALESCE(r.parent_opportunity_revision_id, r.id) END AS revision_id
			    FROM opportunity_revision r WHERE r.id = :rev)
			SELECT a.amount_type::text AS amount_type, a.amount,
			       CASE WHEN a.currency IS NULL AND o.source_system = 'G2B' THEN 'KRW' ELSE a.currency END AS currency
			FROM target t
			JOIN notice_amount a ON a.opportunity_revision_id = t.revision_id AND a.amount IS NOT NULL
			JOIN opportunity_revision r ON r.id = t.revision_id
			JOIN opportunity o ON o.id = r.opportunity_id
			ORDER BY a.amount_type::text
			""", new MapSqlParameterSource("rev", noticeVersionId));
		List<NoticeAmount> amounts = new ArrayList<>();
		if (rows == null) return amounts;
		for (var r : rows) {
			if (r.get("amount_type") == null || !(r.get("amount") instanceof Number n)) continue;
			amounts.add(new NoticeAmount((String) r.get("amount_type"), new java.math.BigDecimal(n.toString()), (String) r.get("currency")));
		}
		return amounts;
	}

	/**
	 * 사업 규모(11-17): 공고 금액을 적용 문맥에 싣는다({@link a509.sai42.analysis.llm.application.AssessmentPromptFactory#NOTICE_SCALE_CONTEXT_KEY},
	 * 정렬된 JSON 문자열). 3단계 채점이 "해당 사업 규모 대비 실적 비율"처럼 원문에 분모가 따로 없는 기준을 계산할 때 쓴다.
	 * 키는 금액 유형(ESTIMATED_PRICE 추정가격, ALLOCATED_BUDGET 배정예산 등)이고 값은 금액(소수 0 제거)과 통화다. 합치거나 고르지 않는다.
	 * 금액이 없으면 문맥을 그대로 둔다.
	 */
	static Map<String, String> withNoticeScale(Map<String, String> context, List<NoticeAmount> amounts) {
		if (amounts == null || amounts.isEmpty()) return context;
		Map<String, Map<String, Object>> scale = new TreeMap<>();
		for (var a : amounts) {
			Map<String, Object> entry = new TreeMap<>();
			entry.put("amount", a.amount().stripTrailingZeros().toPlainString());
			if (a.currency() != null) entry.put("currency", a.currency());
			scale.put(a.amountType(), entry);
		}
		Map<String, String> result = new TreeMap<>(context);
		result.put(a509.sai42.analysis.llm.application.AssessmentPromptFactory.NOTICE_SCALE_CONTEXT_KEY, CanonicalHashing.canonicalJson(scale));
		return result;
	}

	/** 3단계 채점 문맥에 싣는 고정 프로필의 규모·재무 항목(11-16). 순서는 표시 순서다. */
	static final List<String> COMPANY_SCALE_FIELDS = List.of(ProfileFields.COMPANY_SIZE, ProfileFields.EMPLOYEE_COUNT,
		ProfileFields.ESTABLISHED_DATE, ProfileFields.ANNUAL_REVENUE, ProfileFields.CAPITAL_AMOUNT, ProfileFields.TOTAL_ASSETS,
		ProfileFields.TOTAL_LIABILITIES, ProfileFields.TOTAL_EQUITY, ProfileFields.CREDIT_RATING, ProfileFields.SW_ENGINEER_COUNT,
		ProfileFields.QUALIFIED_STAFF_COUNT);

	/**
	 * 고정 프로필의 기업 규모(규모 구분·직원 수·설립일·매출·자본·자산·부채·자본총계·신용등급·인력)를 적용 문맥에 싣는다(scoring-v6, 11-16).
	 * 회사 투영(assessmentCompany)과 같은 기준으로, 근거가 있고 그 근거가 모두 사용 가능한 항목만 넣는다. 값·범위·출처·검증 상태·기준일을
	 * 그대로 옮기며 합산하거나 고르지 않는다. 넣을 항목이 없으면 문맥을 바꾸지 않는다.
	 */
	static Map<String, String> withCompanyScale(Map<String, String> context, CompanyAnalysisInputAssembler.Input input) {
		if (input == null || input.profile() == null) return context;
		Map<String, List<Map<String, Object>>> scale = new TreeMap<>();
		for (var item : input.profile().items()) {
			if (!COMPANY_SCALE_FIELDS.contains(item.field()) || item.value() == null) continue;
			if (item.evidenceIds().isEmpty() || !input.usableEvidenceIds().containsAll(item.evidenceIds())) continue;
			Map<String, Object> entry = new TreeMap<>();
			entry.put("value", item.value());
			if (!item.scope().isEmpty()) entry.put("scope", item.scope());
			entry.put("sourceType", item.sourceType());
			entry.put("verificationStatus", item.verificationStatus());
			if (item.effectiveDate() != null) entry.put("effectiveDate", item.effectiveDate().toString());
			scale.computeIfAbsent(item.field(), k -> new ArrayList<>()).add(entry);
		}
		if (scale.isEmpty()) return context;
		Map<String, String> result = new TreeMap<>(context);
		result.put(a509.sai42.analysis.llm.application.AssessmentPromptFactory.COMPANY_SCALE_CONTEXT_KEY, CanonicalHashing.canonicalJson(scale));
		return result;
	}

	private static void putKst(Map<String, String> values, String key, java.time.Instant at) {
		if (at != null) values.put(key, at.atZone(java.time.ZoneId.of("Asia/Seoul")).toLocalDate().toString());
	}

	/** 고정 프로필의 사용 가능한 056 근거(본문 해시 확인된 것)를 회사 허용 근거로. */
	static List<AllowedEvidence> companyEvidence(CompanyAnalysisInputAssembler.Input input) {
		List<AllowedEvidence> evidence = new ArrayList<>();
		for (UUID id : new java.util.TreeSet<>(input.usableEvidenceIds())) {
			FixedRevisionEvidence fixed = input.evidenceTexts().get(id);
			if (fixed == null || fixed.content() == null || fixed.content().canonicalText() == null) continue;
			var content = fixed.content();
			var ref = AllowedEvidence.ref(EvidenceDomain.COMPANY, id, COMPANY_FRAGMENT, content.canonicalText());
			Map<String, Object> scope = new TreeMap<>();
			if (content.field() != null) scope.put("field", content.field());
			evidence.add(new AllowedEvidence(ref, content.canonicalText(), content.source() == null ? "UNKNOWN" : content.source().kind().name(), scope,
				"company_profile_revision_evidence/" + id));
		}
		return evidence;
	}

	/**
	 * 고정 프로필의 인증({@code certifications}, 범위 {@code certType}). 날짜 칸은 BE1 인증 유효기간과 같은 이름({@code validFrom}·{@code validUntil}·
	 * {@code issueDate}·{@code noExpiry})으로 읽고, 없거나 형식이 틀리면 null(판정기가 판정 불가·보완 안내로 처리).
	 */
	static List<CertificationJudge.CompanyCertification> certifications(List<ProfileItem> items) {
		List<CertificationJudge.CompanyCertification> result = new ArrayList<>();
		for (var item : items) {
			if (!ProfileFields.CERTIFICATIONS.equals(item.field()) || item.scope() == null) continue;
			Object type = item.scope().get("certType");
			if (!(type instanceof String code) || code.isBlank()) continue;
			Map<?, ?> value = item.value() instanceof Map<?, ?> map ? map : Map.of();
			result.add(new CertificationJudge.CompanyCertification(code, date(value.get("issueDate")), date(value.get("validFrom")),
				date(value.get("validUntil")), Boolean.TRUE.equals(value.get("noExpiry")), MEMBER_SOURCES.contains(item.sourceType()), item.evidenceIds()));
		}
		return result;
	}

	static String companySize(List<ProfileItem> items) {
		return items.stream().filter(i -> ProfileFields.COMPANY_SIZE.equals(i.field())).map(i -> i.value() instanceof String s ? s : null)
			.filter(Objects::nonNull).findFirst().orElse(null);
	}

	static boolean sizeMemberInput(List<ProfileItem> items) {
		return items.stream().anyMatch(i -> ProfileFields.COMPANY_SIZE.equals(i.field()) && MEMBER_SOURCES.contains(i.sourceType()));
	}

	private static LocalDate date(Object value) {
		if (!(value instanceof String text) || text.isBlank()) return null;
		try {
			return LocalDate.parse(text.length() > 10 ? text.substring(0, 10) : text);
		} catch (DateTimeParseException e) {
			return null;
		}
	}

	record AnalysisRow(String inputHash, Map<String, String> applicationContext, JsonNode execution, long profileVersion, String profileHash,
		long noticeVersionNo, String noticeInputHash, String structureVersion, String canonicalHash) {
	}

	private AnalysisRow analysisRow(NoticeExtractionApproval.FixedScope input) {
		var rows = jdbc.queryForList("""
			SELECT a.input_hash, a.application_context_json::text AS context, (a.fixed_input_json->'execution')::text AS execution,
			    a.company_profile_revision_id AS profile, a.data_basis::text AS basis, p.company_id AS company, p.revision_no AS profile_version,
			    p.profile_hash, n.revision_no AS notice_version_no, n.input_hash AS notice_input_hash, n.structure_version, n.canonical_hash
			FROM company_opportunity_analyses a
			JOIN company_profile_revisions p ON p.id=a.company_profile_revision_id
			JOIN opportunity_revision n ON n.id=a.opportunity_revision_id
			WHERE a.id=:analysis AND a.opportunity_revision_id=:notice
			""", new MapSqlParameterSource("analysis", input.analysisId()).addValue("notice", input.noticeVersionId()));
		if (rows.size() != 1) throw notReady("ANALYSIS_NOT_FIXED: the analysis draft or notice version is not readable");
		var r = rows.getFirst();
		if (!input.profileRevisionId().equals(r.get("profile")) || !input.companyId().equals(r.get("company"))
			|| !input.dataBasis().name().equals(r.get("basis"))) {
			throw new AssessmentFailure(AssessmentFailure.Stage.EXTRACTION, AssessmentFailure.Kind.VALIDATION,
				"Extraction input is not linked to the fixed analysis profile");
		}
		Map<String, String> context = new TreeMap<>();
		JsonNode contextNode = r.get("context") == null ? null : json.readTree((String) r.get("context"));
		if (contextNode != null && contextNode.isObject()) {
			for (var entry : contextNode.properties()) context.put(entry.getKey(), entry.getValue().isString() ? entry.getValue().asString() : entry.getValue().toString());
		}
		JsonNode execution = r.get("execution") == null ? null : json.readTree((String) r.get("execution"));
		return new AnalysisRow((String) r.get("input_hash"), context, execution, ((Number) r.get("profile_version")).longValue(), (String) r.get("profile_hash"),
			((Number) r.get("notice_version_no")).longValue(), (String) r.get("notice_input_hash"), (String) r.get("structure_version"),
			(String) r.get("canonical_hash"));
	}

	private static String text(JsonNode node, String field) {
		JsonNode v = node.get(field);
		return v != null && v.isString() && !v.asString().isBlank() ? v.asString() : null;
	}

	private static AssessmentFailure notReady(String message) {
		return new AssessmentFailure(AssessmentFailure.Stage.PLAN, AssessmentFailure.Kind.PLAN_NOT_READY, message);
	}

}
