package a509.sai42.company;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

public interface CompanyRepository extends JpaRepository<Company, UUID> {

	Optional<Company> findByBusinessRegistrationNo(String businessRegistrationNo);

	/**
	 * 같은 사업자번호로 동시에 가입해도 기업이 하나만 생기도록, 이미 있으면 아무것도 하지 않는다.
	 * 반환값이 0이면 다른 트랜잭션이 먼저 만든 것이므로 findByBusinessRegistrationNo로 다시 읽는다.
	 * 영속성 컨텍스트를 거치지 않는 INSERT라 created_at·updated_at은 DB 기본값이 채운다.
	 */
	@Modifying
	@Query(value = """
		INSERT INTO companies (id, business_registration_no, company_name_cache, company_status)
		VALUES (:id, :brn, :name, 'UNKNOWN')
		ON CONFLICT (business_registration_no) DO NOTHING
		""", nativeQuery = true)
	int insertIfAbsent(@Param("id") UUID id, @Param("brn") String businessRegistrationNo,
		@Param("name") String companyName);

	/**
	 * 기업 행 잠금(SELECT ... FOR UPDATE). 최초 관리자 확정·후보 전환처럼 "현재 관리자 없음"을 다시 확인하고
	 * 바꾸는 작업을 같은 기업 단위로 직렬화한다(service-rules 140).
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select c from Company c where c.id = :id")
	Optional<Company> findByIdForUpdate(@Param("id") UUID id);
}
