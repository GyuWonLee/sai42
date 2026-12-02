package a509.sai42.company.profile.workplace;

import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.collection.SyncJobService;
import a509.sai42.collection.SyncJobService.JobSummary;
import a509.sai42.company.api.CompanyNpsEnrollmentQueryService;
import a509.sai42.company.api.NpsEnrollment;
import a509.sai42.company.api.NpsEnrollment.Reason;
import a509.sai42.company.profile.collect.SourceRecords;
import a509.sai42.company.profile.workplace.NpsEnrollmentRepository.Candidate;

/**
 * 국민연금 사업장 가입 확인 판정(규칙 nps-enrollment-v1). 순서대로 처음 맞는 규칙을 쓴다.
 * <ol>
 *   <li>국민연금 수집이 성공한 적 없음: 실패만 있으면 COLLECTION_FAILED, 그 밖(요청 없음·수집 중)은 NOT_COLLECTED</li>
 *   <li>후보가 없음: NO_WORKPLACE_FOUND</li>
 *   <li>승인 후보가 없음: CANDIDATE_REVIEW_PENDING</li>
 *   <li>승인 사업장의 가장 최근 성공 관측(같은 월이어도 나중 수집)이 탈퇴: WORKPLACE_WITHDRAWN</li>
 *   <li>승인 후보의 자료 월이 최신 자료 월보다 이전: CANDIDATE_REVIEW_PENDING(최신 월에서 자동 승인되지 않아 회원 확인이 필요)</li>
 *   <li>승인 자료 월이 현재 월(KST)보다 {@value #MAX_AGE_MONTHS}개월 넘게 이전: DATA_STALE</li>
 *   <li>그 밖: ACTIVE_WORKPLACE. 수집기는 가입 중인 사업장만 승인하므로 승인 = 그 월 가입 중이다. 가입자 수 0명이어도 같다</li>
 * </ol>
 * 수집이 나중에 실패해도 이전 성공 자료로 판정한다(실패를 미가입으로 바꾸지 않음). 승인 사업장은 기업당 하나다(회원이 다른 사업장을 승인하면 앞선 승인은 거절된다).
 */
@Service
public class NpsEnrollmentService implements CompanyNpsEnrollmentQueryService {

	static final String POLICY_VERSION = "nps-enrollment-v1";
	// 국민연금 자료는 약 2개월 늦게 나온다(2026-11-03 수집 최신 2026-09). 한 달 여유를 더 둔다
	static final int MAX_AGE_MONTHS = 3;

	private static final Set<String> RUNNING = Set.of("QUEUED", "PROCESSING");
	private static final DateTimeFormatter DATA_MONTH = DateTimeFormatter.ofPattern("yyyyMM");

	private final SyncJobService syncJobs;
	private final NpsEnrollmentRepository repository;
	private final Clock clock;

	public NpsEnrollmentService(SyncJobService syncJobs, NpsEnrollmentRepository repository, Clock clock) {
		this.syncJobs = syncJobs;
		this.repository = repository;
		this.clock = clock;
	}

	@Override
	@Transactional(readOnly = true)
	public NpsEnrollment findCurrent(UUID companyId) {
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		List<JobSummary> jobs = syncJobs.findCompanyJobs(companyId, Map.of()).stream()
			.filter(job -> "NPS".equals(job.sourceSystem()) && "WORKPLACE".equals(job.domainCode()))
			.toList();
		Optional<Instant> collectedAt = jobs.stream()
			.filter(job -> "SUCCEEDED".equals(job.jobStatus()) && job.completedAt() != null)
			.map(JobSummary::completedAt).max(Comparator.naturalOrder());
		if (collectedAt.isEmpty()) {
			boolean failedOnly = jobs.stream().anyMatch(job -> "FAILED".equals(job.jobStatus()))
				&& jobs.stream().noneMatch(job -> RUNNING.contains(job.jobStatus()));
			return result(companyId, failedOnly ? Reason.COLLECTION_FAILED : Reason.NOT_COLLECTED, null, now);
		}

		List<Candidate> candidates = repository.candidates(companyId);
		if (candidates.isEmpty()) {
			return result(companyId, Reason.NO_WORKPLACE_FOUND, collectedAt.get(), now);
		}
		Optional<Candidate> approved = candidates.stream().filter(Candidate::approved).findFirst();
		if (approved.isEmpty()) {
			return result(companyId, Reason.CANDIDATE_REVIEW_PENDING, collectedAt.get(), now);
		}
		Candidate workplace = approved.get();
		// 후보는 최근 관측 순이라 같은 사업장의 첫 행이 가장 최근 관측이다. 탈퇴 행은 승인되지 않으므로 따로 본다
		boolean withdrawn = candidates.stream().filter(row -> row.seq().equals(workplace.seq())).findFirst()
			.map(row -> !row.active()).orElse(false);
		if (withdrawn) {
			return result(companyId, Reason.WORKPLACE_WITHDRAWN, collectedAt.get(), now);
		}
		if (workplace.dataMonth().compareTo(candidates.getFirst().dataMonth()) < 0) {
			return result(companyId, Reason.CANDIDATE_REVIEW_PENDING, collectedAt.get(), now);
		}
		YearMonth basisMonth = YearMonth.parse(workplace.dataMonth(), DATA_MONTH);
		Reason reason = basisMonth.plusMonths(MAX_AGE_MONTHS).isBefore(YearMonth.from(now.atZone(SourceRecords.KST)))
			? Reason.DATA_STALE : Reason.ACTIVE_WORKPLACE;
		return new NpsEnrollment(companyId, reason, basisMonth, workplace.subscriberCount(),
			collectedAt.get(), now, POLICY_VERSION);
	}

	private static NpsEnrollment result(UUID companyId, Reason reason, Instant collectedAt, Instant now) {
		return new NpsEnrollment(companyId, reason, null, null, collectedAt, now, POLICY_VERSION);
	}
}
