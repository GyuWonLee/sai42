package a509.sai42.user;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.audit.OperatorAuditLogRepository;
import a509.sai42.company.api.ServiceRole;
import a509.sai42.user.OperatorBootstrapProperties.Account;

/**
 * 운영자 계정 초기 생성(초기 관리자 부트스트랩). 가입은 기업 연결이 필수라 운영자는 가입으로 만들 수 없어, 서버가 시작할 때
 * 운영 설정({@link OperatorBootstrapProperties})의 계정이 없으면 기업 연결 없는 OPERATOR로 만든다. 로그인은 기존 로그인 API다.
 * <ul>
 *   <li>이미 운영자면 그대로 둔다(다시 시작해도 하나)</li>
 *   <li>같은 이메일의 일반 사용자가 있으면 바꾸지 않고 경고만 남긴다(설정 실수로 일반 사용자가 운영자가 되지 않게)</li>
 *   <li>설정이 잘못되면(이메일 형식, BCrypt 해시가 아닌 비밀번호) 서버를 시작하지 않는다</li>
 *   <li>여러 서버가 동시에 시작해도 이메일 UNIQUE(uqx_users_active_email)로 하나만 만들어진다</li>
 *   <li>설정에서 빼도 자동으로 회수하지 않는다(회수는 운영 절차)</li>
 * </ul>
 */
@Component
@EnableConfigurationProperties(OperatorBootstrapProperties.class)
class OperatorBootstrap implements ApplicationRunner {

	static final String TARGET_TYPE = "USER";
	static final String ACTION = "OPERATOR_BOOTSTRAPPED";
	private static final Logger log = LoggerFactory.getLogger(OperatorBootstrap.class);
	private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
	private static final Pattern BCRYPT = Pattern.compile("^\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}$");

	private final OperatorBootstrapProperties properties;
	private final UserRepository users;
	private final OperatorAuditLogRepository auditLogs;
	private final TransactionTemplate transactions;
	private final Clock clock;

	OperatorBootstrap(OperatorBootstrapProperties properties, UserRepository users,
		OperatorAuditLogRepository auditLogs, TransactionTemplate transactions, Clock clock) {
		this.properties = properties;
		this.users = users;
		this.auditLogs = auditLogs;
		this.transactions = transactions;
		this.clock = clock;
	}

	@Override
	public void run(ApplicationArguments args) {
		properties.bootstrap().forEach(this::ensure);
	}

	/**
	 * @return 새로 만들었으면 true
	 */
	boolean ensure(Account account) {
		String email = validEmail(account);
		String name = validName(account);
		String passwordHash = validHash(account);
		try {
			return Boolean.TRUE.equals(transactions.execute(status -> create(email, name, passwordHash)));
		} catch (DataIntegrityViolationException e) {
			// 다른 서버가 먼저 만들었다
			log.info("운영자 계정이 이미 있습니다(다른 서버가 먼저 생성): {}", masked(email));
			return false;
		}
	}

	private boolean create(String email, String name, String passwordHash) {
		var existing = users.findNotWithdrawnByEmail(email);
		if (existing.isPresent()) {
			if (existing.get().getServiceRole() != ServiceRole.OPERATOR) {
				log.warn("운영자 초기 생성 대상 이메일이 일반 사용자 계정이라 바꾸지 않았습니다: {}", masked(email));
			}
			return false;
		}
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		User operator = users.saveAndFlush(User.operator(email, name, passwordHash, now));
		auditLogs.record(operator.getId(), null, TARGET_TYPE, operator.getId(), ACTION, null,
			"{\"serviceRole\":\"OPERATOR\"}", "운영 설정으로 운영자 계정 초기 생성");
		log.info("운영자 계정을 만들었습니다: {}", masked(email));
		return true;
	}

	private static String validEmail(Account account) {
		String email = account.email() == null ? "" : account.email().strip().toLowerCase(Locale.ROOT);
		if (!EMAIL.matcher(email).matches()) {
			throw new IllegalStateException("운영자 초기 생성 설정의 이메일 형식이 올바르지 않습니다.");
		}
		return email;
	}

	private static String validName(Account account) {
		if (account.name() == null || account.name().isBlank()) {
			throw new IllegalStateException("운영자 초기 생성 설정에 이름이 없습니다.");
		}
		return account.name().strip();
	}

	// 원문 비밀번호가 설정에 들어가지 않게 BCrypt 해시만 받는다
	private static String validHash(Account account) {
		String hash = account.passwordHash() == null ? "" : account.passwordHash().strip();
		if (!BCRYPT.matcher(hash).matches()) {
			throw new IllegalStateException("운영자 초기 생성 설정의 비밀번호는 BCrypt 해시여야 합니다(원문 금지).");
		}
		return hash;
	}

	private static String masked(String email) {
		int at = email.indexOf('@');
		return email.charAt(0) + "***" + email.substring(at);
	}
}
