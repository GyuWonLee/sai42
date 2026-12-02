package a509.sai42.user;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

public interface UserRepository extends JpaRepository<User, UUID> {

	/**
	 * 탈퇴하지 않은 계정 중 이메일이 같은 계정(uqx_users_active_email 범위). 정지 계정도 포함한다.
	 */
	@Query("""
		select u from User u
		where u.emailNormalized = :email and u.accountStatus <> a509.sai42.user.AccountStatus.WITHDRAWN
		""")
	Optional<User> findNotWithdrawnByEmail(@Param("email") String emailNormalized);

	/**
	 * 계정 행 잠금(회원 탈퇴). 같은 사용자의 탈퇴 요청이 겹쳐도 한 번만 처리한다.
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select u from User u where u.id = :id")
	Optional<User> findByIdForUpdate(@Param("id") UUID id);

	default boolean existsNotWithdrawnByEmail(String emailNormalized) {
		return findNotWithdrawnByEmail(emailNormalized).isPresent();
	}
}
