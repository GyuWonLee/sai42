package a509.sai42.auth;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 인증 관련 호출 제한(ERD 11.6.2, API 6.1·6.21). 차원마다 독립 카운터이며 하나라도 넘으면 429다.
 *
 * @param emailSendPerEmail         이메일 인증 발급·재발송, 이메일당(KST 일 10회)
 * @param emailSendPerIp            이메일 인증 발급·재발송, IP당(1시간 30회)
 * @param emailVerifyPerEmail       인증 코드 확인, 이메일당(10분 20회). challenge 실패 5회 잠금과 별개
 * @param emailVerifyPerIp          인증 코드 확인, IP당(10분 100회)
 * @param loginPerAccount           로그인 시도, 계정(이메일)당(15분 10회). 계정 존재 여부와 무관하게 센다
 * @param loginPerIp                로그인 시도, IP당(15분 100회)
 * @param companyLookupPerChallenge 가입 중 기업 확인, 이메일 인증 challenge당(1분 10회)
 * @param companyLookupPerIp        가입 중 기업 확인, IP당(1분 60회)
 * @param companyLookupPerBusiness  가입 중 기업 확인, 사업자번호당(1분 20회)
 * @param passwordConfirmPerUser    로그인한 사용자의 현재 비밀번호 확인(비밀번호 변경·탈퇴 공용), 사용자당(15분 5회)
 */
@ConfigurationProperties(prefix = "sai42.auth.rate-limit")
public record AuthRateLimitProperties(Limit emailSendPerEmail, Limit emailSendPerIp, Limit emailVerifyPerEmail,
									  Limit emailVerifyPerIp, Limit loginPerAccount, Limit loginPerIp,
									  Limit companyLookupPerChallenge, Limit companyLookupPerIp,
									  Limit companyLookupPerBusiness, Limit passwordConfirmPerUser) {

	public AuthRateLimitProperties {
		require(emailSendPerEmail, "email-send-per-email");
		require(emailSendPerIp, "email-send-per-ip");
		require(emailVerifyPerEmail, "email-verify-per-email");
		require(emailVerifyPerIp, "email-verify-per-ip");
		require(loginPerAccount, "login-per-account");
		require(loginPerIp, "login-per-ip");
		require(companyLookupPerChallenge, "company-lookup-per-challenge");
		require(companyLookupPerIp, "company-lookup-per-ip");
		require(companyLookupPerBusiness, "company-lookup-per-business");
		require(passwordConfirmPerUser, "password-confirm-per-user");
	}

	private static void require(Limit limit, String name) {
		if (limit == null) {
			throw new IllegalStateException("sai42.auth.rate-limit." + name + " 설정이 필요합니다.");
		}
	}

	/**
	 * @param max    윈도 안에서 허용하는 횟수
	 * @param window 고정 윈도 길이. 일 단위(1d)면 한국 시각 자정에 바뀐다
	 */
	public record Limit(int max, Duration window) {

		public Limit {
			if (max < 1) {
				throw new IllegalStateException("호출 제한 max는 1 이상이어야 합니다.");
			}
			if (window == null || window.isNegative() || window.isZero() || window.toMillis() % 1000 != 0) {
				throw new IllegalStateException("호출 제한 window는 1초 단위의 양수여야 합니다.");
			}
		}
	}
}
