package a509.sai42.analysis.service;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;

import a509.sai42.analysis.api.AnalysisNoticeSource;
import a509.sai42.analysis.repository.AnalysisQueryRepository;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.recommendation.api.NoticeCardSource;

/** 테스트에서 고정 시계로 서비스를 만든다. */
public final class RequiredInformationQueryServiceTestAccess {

	private RequiredInformationQueryServiceTestAccess() {
	}

	public static RequiredInformationQueryService create(MembershipQueryService memberships, AnalysisQueryRepository repository,
		ObjectProvider<AnalysisNoticeSource> notices, ObjectProvider<NoticeCardSource> cards, CompanyProfileQueryService profiles,
		Clock clock) {
		return new RequiredInformationQueryService(memberships, repository, notices, cards, profiles, clock);
	}
}
