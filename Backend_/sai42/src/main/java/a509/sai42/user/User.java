package a509.sai42.user;

import java.time.Instant;
import java.util.UUID;

import a509.sai42.common.entity.BaseEntity;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.api.ServiceRole;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 사용자 계정(ERD 043). 이메일 소유 인증(Redis proof)을 소비한 가입에서만 만든다.
 */
@Entity
@Table(name = "users")
public class User extends BaseEntity<UUID> {

	// 탈퇴 계정 이메일 도메인. .invalid는 실제로 존재할 수 없는 예약 도메인이다(RFC 2606)
	static final String WITHDRAWN_EMAIL_DOMAIN = "deleted.invalid";

	@Id
	private UUID id;

	@Column(name = "email_normalized", nullable = false)
	private String emailNormalized;

	@Column(name = "email_domain", nullable = false)
	private String emailDomain;

	@Column(name = "display_name", nullable = false)
	private String displayName;

	@Column(name = "password_hash", nullable = false)
	private String passwordHash;

	@Enumerated(EnumType.STRING)
	@Column(name = "service_role", nullable = false)
	private ServiceRole serviceRole;

	@Enumerated(EnumType.STRING)
	@Column(name = "account_status", nullable = false, columnDefinition = "d_account_status")
	private AccountStatus accountStatus;

	@Column(name = "email_verified_at", nullable = false)
	private Instant emailVerifiedAt;

	@Column(name = "last_login_at")
	private Instant lastLoginAt;

	@Column(name = "withdrawn_at")
	private Instant withdrawnAt;

	protected User() {
	}

	private User(String emailNormalized, String displayName, String passwordHash, Instant emailVerifiedAt) {
		this.id = IdGenerator.newId();
		this.emailNormalized = emailNormalized;
		this.emailDomain = emailNormalized.substring(emailNormalized.indexOf('@') + 1);
		this.displayName = displayName;
		this.passwordHash = passwordHash;
		this.serviceRole = ServiceRole.USER;
		this.accountStatus = AccountStatus.ACTIVE;
		this.emailVerifiedAt = emailVerifiedAt;
	}

	/**
	 * 가입 계정. 이메일은 소문자로 정규화된 값을 받는다.
	 *
	 * @param passwordHash 인코딩된 비밀번호(원문 금지)
	 */
	public static User signUp(String emailNormalized, String displayName, String passwordHash, Instant emailVerifiedAt) {
		return new User(emailNormalized, displayName, passwordHash, emailVerifiedAt);
	}

	/**
	 * 서비스 운영자 계정(기업 연결 없음). 가입은 기업 연결이 필수라 운영 설정으로만 만든다(운영자 계정 초기 생성).
	 *
	 * @param passwordHash 인코딩된 비밀번호(원문 금지)
	 */
	public static User operator(String emailNormalized, String displayName, String passwordHash, Instant createdAt) {
		User user = new User(emailNormalized, displayName, passwordHash, createdAt);
		user.serviceRole = ServiceRole.OPERATOR;
		return user;
	}

	public void recordLogin(Instant loggedInAt) {
		this.lastLoginAt = loggedInAt;
	}

	/**
	 * 표시 이름 변경(계정 설정). 호출자가 앞뒤 공백을 지우고 길이를 검사한 값을 넘긴다.
	 */
	public void rename(String displayName) {
		if (displayName == null || displayName.isBlank()) {
			throw new IllegalArgumentException("이름이 비어 있습니다.");
		}
		this.displayName = displayName;
	}

	/**
	 * 비밀번호 변경(계정 설정). 호출자가 현재 비밀번호 확인과 정책 검사를 마친 뒤 인코딩한 값을 넘긴다.
	 *
	 * @param passwordHash 인코딩된 새 비밀번호(원문 금지)
	 */
	public void changePassword(String passwordHash) {
		if (passwordHash == null || passwordHash.isBlank()) {
			throw new IllegalArgumentException("비밀번호 해시가 비어 있습니다.");
		}
		this.passwordHash = passwordHash;
	}

	public boolean isActive() {
		return accountStatus == AccountStatus.ACTIVE;
	}

	/**
	 * 회원 탈퇴(API 6.19). 작성자 기록(FK)이 이 행을 가리켜 행은 남기고, 개인정보 칸은 바로 식별할 수 없는 값으로 덮어쓴다
	 * (개인정보보호법 21조 지체 없는 파기). 같은 이메일로 다시 가입하면 새 계정이다.
	 *
	 * @param unusablePasswordHash 아무도 모르는 값을 인코딩한 해시(로그인 비교가 항상 실패)
	 */
	public void withdraw(Instant now, String unusablePasswordHash) {
		if (accountStatus == AccountStatus.WITHDRAWN) {
			throw new IllegalStateException("이미 탈퇴한 계정입니다.");
		}
		this.accountStatus = AccountStatus.WITHDRAWN;
		this.withdrawnAt = now;
		this.emailNormalized = "withdrawn-" + id + "@" + WITHDRAWN_EMAIL_DOMAIN;
		this.emailDomain = WITHDRAWN_EMAIL_DOMAIN;
		this.displayName = UserDisplayNames.WITHDRAWN_NAME;
		this.passwordHash = unusablePasswordHash;
		this.lastLoginAt = null;
	}

	@Override
	public UUID getId() {
		return id;
	}

	public String getEmailNormalized() {
		return emailNormalized;
	}

	public String getEmailDomain() {
		return emailDomain;
	}

	public String getDisplayName() {
		return displayName;
	}

	public String getPasswordHash() {
		return passwordHash;
	}

	public ServiceRole getServiceRole() {
		return serviceRole;
	}

	public AccountStatus getAccountStatus() {
		return accountStatus;
	}

	public Instant getEmailVerifiedAt() {
		return emailVerifiedAt;
	}

	public Instant getLastLoginAt() {
		return lastLoginAt;
	}
}
