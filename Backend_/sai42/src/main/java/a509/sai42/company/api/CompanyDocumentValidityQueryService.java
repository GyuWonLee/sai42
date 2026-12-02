package a509.sai42.company.api;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * `notice` 모듈의 보관 자료 제안(PRE-003B)용 문서별 확인된 인증 유효기간·서류상 기업명 조회. 문서·추출·확인·보완 테이블(075·077·078·079·050)을
 * 직접 읽지 않고 이 조회를 쓴다. 권한 확인은 호출 모듈 책임이다. readOnly이며 잠금을 잡지 않는다. 조회 장애는 예외로 던진다.
 */
public interface CompanyDocumentValidityQueryService {

	/** 한 번에 조회할 수 있는 문서 수 */
	int MAX_DOCUMENTS = 100;

	/**
	 * 회원이 확인한 인증 값만 준다(AI 추출만 된 값은 주지 않는다).
	 * <ul>
	 *   <li>결과에 넣는 문서: 이 기업의 삭제되지 않은 문서. 다른 기업·삭제·없는 문서 ID는 뺀다</li>
	 *   <li>확인 전·인증서 아님·확인 거절·회원이 항목을 지운 문서는 {@code certifications}가 빈 목록이다</li>
	 *   <li>순서는 입력 순서, 같은 ID는 한 번만</li>
	 * </ul>
	 *
	 * @throws IllegalArgumentException 서로 다른 문서 ID가 {@link #MAX_DOCUMENTS}개를 넘을 때
	 */
	List<DocumentValidity> findConfirmed(UUID companyId, Collection<UUID> documentIds);
}
