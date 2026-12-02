package a509.sai42.company.profile.sync;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 공개 정보 정기 갱신 스케줄. 매일 {@code sai42.profile-refresh.cron}(기본 03:30, Asia/Seoul)에 한 번 돈다.
 * {@code sai42.profile-refresh.enabled=false}면 빈이 만들어지지 않는다(local·test). 테스트는 서비스를 직접 부른다.
 */
@Component
@ConditionalOnProperty(prefix = "sai42.profile-refresh", name = "enabled", havingValue = "true", matchIfMissing = true)
class ProfileRefreshScheduler {

	private final ProfileRefreshService service;

	ProfileRefreshScheduler(ProfileRefreshService service) {
		this.service = service;
	}

	@Scheduled(cron = "${sai42.profile-refresh.cron:0 30 3 * * *}", zone = "${sai42.profile-refresh.zone:Asia/Seoul}")
	void refreshDaily() {
		service.refreshDue();
	}
}
