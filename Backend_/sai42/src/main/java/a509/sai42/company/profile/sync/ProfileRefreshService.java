package a509.sai42.company.profile.sync;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import a509.sai42.company.profile.collect.SourceRecords;

/**
 * 공개 정보 정기 갱신(매일 1회, ProfileRefreshScheduler). 연결 회원이 있고 수집 중이 아닌 기업마다 출처·도메인별 마지막 성공
 * 수집 시각으로 주기가 된 도메인만 다시 수집한다(ProfileRefreshPlanner). 수집이 끝나면 기존 자동 확정(ProfileFinalizeWorker)이
 * 확정하고, 값이 바뀌었을 때만 재분석 요청이 나간다.
 * <ul>
 *   <li>한 기업이 실패해도 다른 기업은 계속한다(기업마다 트랜잭션)</li>
 *   <li>실패한 수집은 기존 작업자가 재시도하고, 끝내 실패하면 마지막 성공 시각이 그대로라 다음 날 다시 고른다</li>
 *   <li>휴·폐업이 나와도 계정·연결은 바꾸지 않는다(수집만 한다)</li>
 * </ul>
 */
@Service
@EnableConfigurationProperties(ProfileRefreshProperties.class)
public class ProfileRefreshService {

	private static final Logger log = LoggerFactory.getLogger(ProfileRefreshService.class);

	private final ProfileRefreshRepository repository;
	private final ProfileSyncService syncs;
	private final ProfileRefreshProperties properties;
	private final Clock clock;

	public ProfileRefreshService(ProfileRefreshRepository repository, ProfileSyncService syncs,
		ProfileRefreshProperties properties, Clock clock) {
		this.repository = repository;
		this.syncs = syncs;
		this.properties = properties;
		this.clock = clock;
	}

	/**
	 * @return 수집을 시작한 기업 수와 등록한 도메인 수
	 */
	public RunReport refreshDue() {
		LocalDate today = LocalDate.now(clock.withZone(SourceRecords.KST));
		int companies = 0;
		int domains = 0;
		int failed = 0;
		for (Map.Entry<UUID, Map<String, Instant>> target : repository.findTargets().entrySet()) {
			if (companies >= properties.maxCompanies()) {
				break;
			}
			Set<String> due = new LinkedHashSet<>();
			for (ProfileSource source : ProfileSource.values()) {
				for (String domain : source.domains()) {
					String key = source.name() + "/" + domain;
					if (ProfileRefreshPlanner.due(key, target.getValue().get(key), today, properties)) {
						due.add(key);
					}
				}
			}
			if (due.isEmpty()) {
				continue;
			}
			try {
				if (syncs.startScheduledRefresh(target.getKey(), due, today).isPresent()) {
					companies++;
					domains += due.size();
				}
			} catch (RuntimeException e) {
				failed++;
				log.warn("정기 갱신 등록 실패. companyId={}", target.getKey(), e);
			}
		}
		RunReport report = new RunReport(today, companies, domains, failed);
		log.info("공개 정보 정기 갱신: {}", report);
		return report;
	}

	/**
	 * @param companies 수집을 시작한 기업 수
	 * @param domains   주기가 된 도메인 수(켜진 수집기가 없는 도메인은 작업이 생기지 않는다)
	 * @param failed    등록 중 오류가 난 기업 수
	 */
	public record RunReport(LocalDate date, int companies, int domains, int failed) {
	}
}
