package a509.sai42.company;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.membership.DbMembershipQueryService;
import a509.sai42.company.membership.TemporaryMembershipQueryService;
import a509.sai42.company.profile.DbCompanyProfileQueryService;
import a509.sai42.company.profile.TemporaryCompanyProfileQueryService;

/**
 * 임시 구현은 local·test에만 생긴다. 권한 확인·기업 프로필 조회는 모든 프로필에 실제 구현이 있고,
 * local·test에서는 개발용 덮어쓰기(헤더·개발용 기업 샘플)가 우선한다.
 */
class TemporaryCompanyApiProfileTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withUserConfiguration(TemporaryMembershipQueryService.class, TemporaryCompanyProfileQueryService.class)
		.withBean(DbMembershipQueryService.class, () -> mock(DbMembershipQueryService.class))
		.withBean(DbCompanyProfileQueryService.class, () -> mock(DbCompanyProfileQueryService.class))
		.withPropertyValues("sai42.dev-stub.company-id=00000000-0000-4000-8000-000000000042");

	@Test
	void dev_prod에서는_임시_구현이_만들어지지_않고_실제_구현을_쓴다() {
		for (String profile : new String[] {"dev", "prod"}) {
			runner.withInitializer(context -> context.getEnvironment().setActiveProfiles(profile))
				.run(context -> {
					assertThat(context).doesNotHaveBean(TemporaryMembershipQueryService.class);
					assertThat(context).doesNotHaveBean(TemporaryCompanyProfileQueryService.class);
					assertThat(context.getBean(MembershipQueryService.class)).isInstanceOf(DbMembershipQueryService.class);
					assertThat(context.getBean(CompanyProfileQueryService.class))
						.isInstanceOf(DbCompanyProfileQueryService.class);
				});
		}
	}

	@Test
	void local_test에서는_개발용_덮어쓰기가_우선한다() {
		for (String profile : new String[] {"local", "test"}) {
			runner.withInitializer(context -> context.getEnvironment().setActiveProfiles(profile))
				.run(context -> {
					assertThat(context.getBean(MembershipQueryService.class))
						.isInstanceOf(TemporaryMembershipQueryService.class);
					assertThat(context.getBean(CompanyProfileQueryService.class))
						.isInstanceOf(TemporaryCompanyProfileQueryService.class);
				});
		}
	}
}
