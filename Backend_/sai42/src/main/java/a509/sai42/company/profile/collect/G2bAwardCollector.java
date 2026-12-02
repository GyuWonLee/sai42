package a509.sai42.company.profile.collect;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.collection.SourceCollector;
import a509.sai42.collection.SyncJob;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.profile.collect.G2bAwardHistoryRepository.Unfinished;
import a509.sai42.company.profile.collect.ProcurementProjects.SavedAward;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.integration.procurement.award.G2bAwardClient;
import a509.sai42.integration.procurement.award.G2bAwardClient.AwardRecord;
import a509.sai42.integration.procurement.award.G2bAwardClient.Page;
import a509.sai42.integration.procurement.contract.G2bContractClient;
import a509.sai42.integration.support.ExternalLookupException;
import a509.sai42.integration.support.RecordedLookup.Recorded;

/**
 * 나라장터 용역 낙찰 수집(G2B/AWARD). 최근 3년을 공고게시일 기준 7일씩 조회해 이 기업이 낙찰자인 건을 091에 넣는다
 * (나라장터 조회 기간 상한, {@link G2bAwardClient#MAX_PERIOD_DAYS}).
 * <ul>
 *   <li>수집 기간: 처음 수집(작업 범위 mode가 INITIAL_BUILD, 실패한 수집도 이어 받지 않음)이거나 공공 자료 기준 시각 뒤에
 *       성공한 낙찰 수집이 없으면 3년 전체({@code range=FULL}, 시작일은 {@link #floor}로 180일 앞당김). 그 밖(30일 정기 갱신 등)은 지난 성공 수집이 받은 끝 날짜 {@value #RECENT_OVERLAP_DAYS}일 전부터
 *       오늘까지({@code range=RECENT}, 3년 시작일보다 앞서지 않음). 공고 게시 뒤 최종 낙찰까지 실측 최대 172일(2026-11-13,
 *       공고 1,143건)이라 그 사이 낙찰된 지난 공고를 놓치지 않게 겹쳐 받는다. 받지 않은 이전 구간의 실적은 그대로 남는다
 *       (프로필은 프로젝트별 최신 관측을 쓰고 지우지 않는다)</li>
 *   <li>최근 구간으로 받을 때는 그 밖의 진행 중 계약(종료일 없음 또는 수집 시작일 이후 종료)을 공고번호로 다시 조회해 변경계약
 *       (증액·기간 연장)을 반영한다. 계약이 안 나오면 기존 실적을 그대로 둔다(완료 기록 {@code contractsRechecked}은 다시 조회한 수,
 *       {@code contractsUpdated}는 그중 실제로 반영한 수)</li>
 *   <li>진행 위치(checkpoint): {@code periodFrom}·{@code periodTo}·{@code range}(수집 기간, 첫 실행 때 정해 고정)와
 *       {@code nextFrom}(다음에 받을 구간의 첫날). 한 구간을 받고 적재한 뒤 옮기므로 실패하면 그 구간부터 다시 한다</li>
 *   <li>최종 실패로 끝나면 받지 못한 기간({@code nextFrom}~{@code periodTo})을 프로필 수집 상태 PARTIAL로 알린다.
 *       다음 수집 작업은 그 기간·범위를 이어 받아 {@code nextFrom}부터 오늘까지 받는다(나라장터 일일 호출 한도, 2026-11-13
 *       기준 하루 약 1,000번이라 3년 첫 수집 약 157구간이 여러 날에 걸칠 수 있다)</li>
 *   <li>낙찰자는 대표사만 오므로 공동수급 구성원으로만 참여한 건은 수집하지 못한다(알려진 한계)</li>
 *   <li>구간마다 낙찰을 넣은 뒤 그 공고의 계약을 조회해 수행 이력(066~069, 089·090, 049)을 만든다({@link ProcurementProjects})</li>
 * </ul>
 */
@Component
public class G2bAwardCollector implements SourceCollector {

	static final String DOMAIN = "AWARD";
	static final int YEARS = 3;
	static final String PERIOD_FROM = "periodFrom";
	static final String PERIOD_TO = "periodTo";
	static final String NEXT_FROM = "nextFrom";
	static final String RANGE = "range";
	static final int RECENT_OVERLAP_DAYS = 180;

	private final G2bAwardClient client;
	private final G2bContractClient contractClient;
	private final ProcurementProjects projects;
	private final SourceRecords records;
	private final G2bAwardHistoryRepository history;
	private final NamedParameterJdbcTemplate jdbc;

	public G2bAwardCollector(G2bAwardClient client, G2bContractClient contractClient, ProcurementProjects projects,
		SourceRecords records, G2bAwardHistoryRepository history, NamedParameterJdbcTemplate jdbc) {
		this.client = client;
		this.contractClient = contractClient;
		this.projects = projects;
		this.records = records;
		this.history = history;
		this.jdbc = jdbc;
	}

	@Override
	public String sourceSystem() {
		return G2bAwardClient.SOURCE;
	}

	@Override
	public String domainCode() {
		return DOMAIN;
	}

	@Override
	public Outcome collect(SyncJob job, Progress progress) {
		String bizno = SourceRecords.bizno(job);
		Period period = period(job);
		LocalDate next = period.next();
		// 첫 실행이면 외부 호출 전에 기간을 저장해 첫 구간에서 실패해도 재시도가 같은 기간을 받게 한다
		if (job.checkpoint().get(PERIOD_FROM) == null && !progress.save(checkpoint(period, next))) {
			return new LeaseLost();
		}
		int saved = 0;
		int rechecked = 0;
		int updated = 0;
		Set<String> fetchedNotices = new HashSet<>();
		try {
			while (!next.isAfter(period.to())) {
				LocalDate windowEnd = next.plusDays(G2bAwardClient.MAX_PERIOD_DAYS - 1);
				LocalDate to = windowEnd.isAfter(period.to()) ? period.to() : windowEnd;
				List<Recorded<Page>> pages = pages(bizno, next, to, job);
				Optional<List<SavedAward>> stored = progress.storeResult(() -> save(job, bizno, pages));
				if (stored.isEmpty()) {
					return new LeaseLost();
				}
				List<SavedAward> awards = stored.get();
				saved += awards.size();
				// 그 구간 낙찰의 계약을 조회해 수행 이력을 만든다. 외부 호출은 트랜잭션 밖, 적재는 낙찰마다 짧은 트랜잭션
				for (SavedAward award : awards) {
					List<Recorded<G2bContractClient.Page>> contracts = contracts(award, bizno, job);
					if (!progress.store(() -> projects.save(job.companyId(), bizno, award, contracts))) {
						return new LeaseLost();
					}
					fetchedNotices.add(noticeKey(award));
				}
				next = to.plusDays(1);
				if (!progress.save(checkpoint(period, next))) {
					return new LeaseLost();
				}
			}
			if (period.range() == Range.RECENT) {
				// 최근 구간 밖의 진행 중 계약은 낙찰을 다시 받지 않으니 계약만 다시 본다(변경계약 증액·기간 연장 반영)
				for (SavedAward award : history.openContractAwards(job.companyId(), period.from(), floor(period.to()))) {
					if (!fetchedNotices.add(noticeKey(award))) {
						continue;
					}
					List<Recorded<G2bContractClient.Page>> contracts = contracts(award, bizno, job);
					Optional<Boolean> applied = progress.storeResult(
						() -> projects.saveContractIfPresent(job.companyId(), bizno, award, contracts));
					if (applied.isEmpty()) {
						return new LeaseLost();
					}
					rechecked++;
					if (applied.get()) {
						updated++;
					}
				}
			}
		} catch (ExternalLookupException e) {
			return new Failed(NtsBusinessStatusCollector.LOOKUP_FAILED, e.getMessage(), true);
		}
		// contractsRechecked = 계약을 다시 조회한 낙찰 수, contractsUpdated = 그중 계약이 나와 실제로 반영한 수
		return new Completed(Map.of(PERIOD_FROM, period.from().toString(), PERIOD_TO, period.to().toString(),
			RANGE, period.range().name(), "awards", saved, "contractsRechecked", rechecked, "contractsUpdated", updated));
	}

	private static String noticeKey(SavedAward award) {
		return award.record().noticeNo() + "-" + (award.record().noticeOrder() == null ? "" : award.record().noticeOrder());
	}

	/**
	 * 수집 시작일(공고게시일 기준): 3년 전 그 달 1일에서 {@value #RECENT_OVERLAP_DAYS}일 더 앞. 조회는 공고게시일로 하지만
	 * 실적의 "최근 3년"은 낙찰·계약일로 세므로, 공고 뒤 낙찰까지 걸리는 시간(실측 최대 172일)만큼 앞당겨 3년 안에 낙찰된 건이
	 * 빠지지 않게 한다. 여러 해짜리 사업처럼 공고가 그보다 오래된 건은 3년 수집 범위의 한계다.
	 */
	static LocalDate floor(LocalDate today) {
		return YearMonth.from(today.minusYears(YEARS)).atDay(1).minusDays(RECENT_OVERLAP_DAYS);
	}

	/**
	 * 이 작업이 받을 기간과 시작 위치. 진행 위치에 있으면 그대로(재시도는 같은 기간), 없으면 첫 실행이라 여기서 정한다.
	 * 마지막 성공 뒤에 실패로 끝난 수집이 있으면 그 기간·범위를 이어 받아 받은 데 다음부터 오늘까지 받는다(일일 호출 한도로
	 * 3년 첫 수집이 하루에 끝나지 않아도 며칠에 걸쳐 끝나게).
	 */
	private Period period(SyncJob job) {
		Map<String, Object> checkpoint = job.checkpoint();
		LocalDate fixedFrom = date(checkpoint.get(PERIOD_FROM), null);
		LocalDate fixedTo = date(checkpoint.get(PERIOD_TO), null);
		if (fixedFrom != null && fixedTo != null) {
			return new Period(fixedFrom, fixedTo, range(checkpoint.get(RANGE)), date(checkpoint.get(NEXT_FROM), fixedFrom));
		}
		LocalDate today = records.today();
		LocalDate floor = floor(today);
		// 처음부터 다시 수집(INITIAL_BUILD)은 실패한 수집을 이어 받지 않고 늘 3년 전체를 받는다
		if (SourceRecords.initialBuild(job)) {
			return new Period(floor, today, Range.FULL, floor);
		}
		Optional<Unfinished> unfinished = history.lastUnfinished(job.companyId());
		if (unfinished.isPresent()) {
			Unfinished left = unfinished.get();
			return new Period(left.from(), today, range(left.range()), left.next());
		}
		return history.lastCoveredUntil(job.companyId())
			.map(covered -> {
				LocalDate from = covered.minusDays(RECENT_OVERLAP_DAYS);
				LocalDate start = from.isBefore(floor) ? floor : from;
				return new Period(start, today, Range.RECENT, start);
			})
			.orElseGet(() -> new Period(floor, today, Range.FULL, floor));
	}

	// 범위 표시가 생기기 전 작업은 늘 3년 전체였다
	private static Range range(Object value) {
		return value == null ? Range.FULL : Range.valueOf(value.toString());
	}

	/** 수집 범위: 3년 전체 또는 지난 성공 뒤 최근 구간. 진행 위치와 완료 기록에 남겨 운영에서 어느 쪽으로 받았는지 본다. */
	enum Range {
		FULL, RECENT
	}

	/**
	 * @param next 이번 실행이 받을 첫 구간의 시작일(재시도·이어 받기면 받은 데 다음 날)
	 */
	private record Period(LocalDate from, LocalDate to, Range range, LocalDate next) {
	}

	private List<Recorded<Page>> pages(String bizno, LocalDate from, LocalDate to, SyncJob job) {
		List<Recorded<Page>> pages = new ArrayList<>();
		Recorded<Page> page = client.collect(bizno, from, to, 1, job.id());
		pages.add(page);
		while (page.value().hasNext()) {
			page = client.collect(bizno, from, to, page.value().pageNo() + 1, job.id());
			pages.add(page);
		}
		return pages;
	}

	private List<Recorded<G2bContractClient.Page>> contracts(SavedAward award, String bizno, SyncJob job) {
		List<Recorded<G2bContractClient.Page>> pages = new ArrayList<>();
		Recorded<G2bContractClient.Page> page = contractClient.collect(award.record().noticeNo(), bizno, 1, job.id());
		pages.add(page);
		while (page.value().hasNext()) {
			page = contractClient.collect(award.record().noticeNo(), bizno, page.value().pageNo() + 1, job.id());
			pages.add(page);
		}
		return pages;
	}

	// 이 기업이 낙찰자인 건만 넣는다(조회 필터를 그대로 믿지 않음)
	private List<SavedAward> save(SyncJob job, String bizno, List<Recorded<Page>> pages) {
		List<SavedAward> saved = new ArrayList<>();
		for (Recorded<Page> page : pages) {
			Source source = new Source(job.companyId(), page.callId(), G2bAwardClient.SOURCE,
				G2bAwardClient.OPERATION);
			for (AwardRecord award : page.value().items()) {
				if (bizno.equals(award.winnerBusinessNo()) && award.noticeNo() != null) {
					insert(source, award).ifPresent(id -> saved.add(new SavedAward(id, page.callId(), award)));
				}
			}
		}
		return saved;
	}

	private Optional<UUID> insert(Source source, AwardRecord award) {
		String locator = "/response/body/items/" + award.index();
		String key = businessKey(award);
		LocalDate awardDate = SourceRecords.parseIsoDate(award.awardDate());
		return jdbc.queryForList("""
			INSERT INTO procurement_awards (id, source_system, verified_award_business_key, notice_no, notice_order,
			    bid_classification_no, rebid_no, notice_title, awarded_at, award_amount, award_amount_raw, award_rate,
			    currency, winner_business_no, winner_name, demand_organization_name, identity_status, observed_at,
			    api_call_id, source_business_key, record_locator, source_ref_json, source_field_path)
			VALUES (:id, :source, :key, :noticeNo, :noticeOrder, :classification, :rebid, :title, :awardedAt, :amount,
			        :amountRaw, :rate, 'KRW', :winnerNo, :winnerName, :demand, 'VERIFIED', :observedAt, :callId, :key,
			        :locator, CAST(:ref AS jsonb), '/')
			ON CONFLICT ON CONSTRAINT uq_procurement_awards DO NOTHING
			RETURNING id
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId())
			.addValue("source", G2bAwardClient.SOURCE).addValue("key", key).addValue("noticeNo", award.noticeNo())
			.addValue("noticeOrder", award.noticeOrder()).addValue("classification", award.classificationNo())
			.addValue("rebid", award.rebidNo()).addValue("title", award.noticeTitle())
			.addValue("awardedAt", awardDate == null ? null
				: Timestamp.from(awardDate.atStartOfDay(SourceRecords.KST).toInstant()))
			.addValue("amount", SourceRecords.decimal(award.awardAmount())).addValue("amountRaw", award.awardAmount())
			.addValue("rate", SourceRecords.decimal(award.awardRate())).addValue("winnerNo", award.winnerBusinessNo())
			.addValue("winnerName", award.winnerName()).addValue("demand", award.demandOrganizationName())
			.addValue("observedAt", Timestamp.from(records.now())).addValue("callId", source.apiCallId())
			.addValue("locator", locator).addValue("ref", records.sourceRef(source, locator, "/")), UUID.class)
			.stream().findFirst();
	}

	/**
	 * 같은 낙찰을 다시 받아도 묶을 수 있는 키: G2B:{공고번호}-{차수}-{분류}-{재입찰}.
	 */
	static String businessKey(AwardRecord award) {
		return "G2B:" + award.noticeNo() + "-" + nullToEmpty(award.noticeOrder()) + "-"
			+ nullToEmpty(award.classificationNo()) + "-" + nullToEmpty(award.rebidNo());
	}

	private static Map<String, Object> checkpoint(Period period, LocalDate next) {
		Map<String, Object> checkpoint = new LinkedHashMap<>();
		checkpoint.put(PERIOD_FROM, period.from().toString());
		checkpoint.put(PERIOD_TO, period.to().toString());
		checkpoint.put(RANGE, period.range().name());
		checkpoint.put(NEXT_FROM, next.toString());
		return checkpoint;
	}

	private static LocalDate date(Object value, LocalDate fallback) {
		return value == null ? fallback : LocalDate.parse(value.toString());
	}

	private static String nullToEmpty(String value) {
		return value == null ? "" : value;
	}
}
