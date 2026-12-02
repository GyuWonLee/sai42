-- 151 email_verification_challenges에 비밀번호 재설정(로그인 전 메일 코드) 용도를 더한다.
-- 가입 인증과 같은 표·상태 전이(발급·재발송·코드 확인·소비)·보관 기간(절대 수명 30분)을 쓰고 용도로만 나눈다.
-- 미소비 행은 (email_fp, purpose)당 하나라서 같은 이메일의 가입 인증과 재설정은 서로 지우지 않는다.

ALTER TABLE email_verification_challenges
    DROP CONSTRAINT ck_email_challenges_purpose;

ALTER TABLE email_verification_challenges
    ADD CONSTRAINT ck_email_challenges_purpose CHECK (purpose IN ('SIGNUP_EMAIL', 'PASSWORD_RESET'));
