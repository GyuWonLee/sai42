package a509.sai42.auth;

import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.ConnectionStatus;
import a509.sai42.company.api.ServiceRole;
import a509.sai42.company.membership.CompanyMember;

/**
 * 가입·로그인·내 정보 응답의 기업 연결 상태(API 명세 6.2 membership 형식, 4.1 화면 표현).
 */
public record MembershipView(ServiceRole serviceRole, CompanyRole companyRole, ConnectionStatus connectionStatus,
							 String displayStatus, boolean domainVerified) {

	public static MembershipView of(ServiceRole serviceRole, CompanyRole companyRole,
		ConnectionStatus connectionStatus, boolean domainVerified) {
		return new MembershipView(serviceRole, companyRole, connectionStatus, displayStatus(connectionStatus),
			domainVerified);
	}

	public static MembershipView of(ServiceRole serviceRole, CompanyMember member) {
		return of(serviceRole, member.getCompanyRole(), member.getConnectionStatus(), member.isDomainVerified());
	}

	/**
	 * 활성 기업 연결이 없음(가입 요청 취소 후 포함. 가입 반려는 REJECTED로 남는다).
	 */
	public static MembershipView unlinked(ServiceRole serviceRole) {
		return of(serviceRole, CompanyRole.NONE, ConnectionStatus.UNLINKED, false);
	}

	private static String displayStatus(ConnectionStatus status) {
		return switch (status) {
			case UNLINKED -> "기업 연결 필요";
			case AFFILIATION_REQUIRED -> "소속 확인 필요";
			case AFFILIATION_IN_PROGRESS -> "확인 진행 중";
			case JOIN_APPROVAL_PENDING -> "가입 승인 대기";
			case CONNECTED -> "연결 완료";
			case REJECTED -> "가입 또는 확인 반려";
		};
	}
}
