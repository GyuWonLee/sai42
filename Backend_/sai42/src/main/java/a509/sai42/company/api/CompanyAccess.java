package a509.sai42.company.api;

import java.util.Objects;
import java.util.UUID;

/**
 * 요청 기업에 현재 연결된 회원·관리자로 확인된 결과.
 */
public record CompanyAccess(UUID userId, UUID companyId, CompanyRole companyRole) {

	public CompanyAccess {
		Objects.requireNonNull(userId, "userId");
		Objects.requireNonNull(companyId, "companyId");
		Objects.requireNonNull(companyRole, "companyRole");
	}
}
