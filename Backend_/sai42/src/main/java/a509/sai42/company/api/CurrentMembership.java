package a509.sai42.company.api;

import java.util.Objects;
import java.util.UUID;

/**
 * 사용자의 현재 활성 기업 연결(종료되지 않은 연결 1건). 가입 승인 대기·관리자 후보도 포함한다.
 */
public record CurrentMembership(UUID companyId, CompanyRole companyRole, ConnectionStatus connectionStatus) {

	public CurrentMembership {
		Objects.requireNonNull(companyId, "companyId");
		Objects.requireNonNull(companyRole, "companyRole");
		Objects.requireNonNull(connectionStatus, "connectionStatus");
	}

	public boolean isConnectedMember() {
		return connectionStatus == ConnectionStatus.CONNECTED
			&& (companyRole == CompanyRole.MEMBER || companyRole == CompanyRole.ADMIN);
	}
}
