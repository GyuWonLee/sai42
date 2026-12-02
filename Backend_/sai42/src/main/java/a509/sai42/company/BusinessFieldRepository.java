package a509.sai42.company;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface BusinessFieldRepository extends JpaRepository<BusinessField, UUID> {

	/**
	 * 가입 시 받은 관심 분야 코드 중 활성 코드만. 요청 코드 수와 결과 수가 다르면 없는 코드나 비활성 코드가 섞인 것이다.
	 */
	List<BusinessField> findByFieldCodeInAndActiveTrue(Collection<String> fieldCodes);

	/**
	 * 활성 코드 전체. 코드가 수십 개라 목록·선택 검사에서 한 번에 읽는다.
	 */
	List<BusinessField> findByActiveTrue();
}
