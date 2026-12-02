package a509.sai42.company.api;

import java.util.Objects;
import java.util.UUID;

import a509.sai42.common.domain.DataBasis;

/**
 * 기업 공개 조회 권한 확인 결과. 조회는 반드시 이 dataBasis로만 한다(클라이언트가 지정할 수 없음).
 * 관리자 후보는 PUBLIC_ONLY, 회원·관리자는 COMPANY_SHARED.
 */
public record PublicViewerAccess(UUID userId, UUID companyId, CompanyRole companyRole, DataBasis dataBasis) {

	public PublicViewerAccess {
		Objects.requireNonNull(userId, "userId");
		Objects.requireNonNull(companyId, "companyId");
		Objects.requireNonNull(companyRole, "companyRole");
		Objects.requireNonNull(dataBasis, "dataBasis");
	}
}
