package a509.sai42.user.notification.delivery;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

import a509.sai42.auth.AuthProperties;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;

/**
 * 알림 메일 한 통을 SMTP로 보낸다(텍스트 + HTML). 보낸 사람은 가입 인증 메일과 같다(MAIL_FROM).
 * 결과를 다시 보내도 되는지에 따라 나눈다. 메일 서버에 붙기 전 실패(연결·인증)만 다시 보내도 되고, 그 밖의 전송 중 오류는 보냈는지
 * 알 수 없어 다시 보내지 않는다(ERD 147 UNKNOWN).
 */
@Component
class NotificationMailer {

	// JavaMailSenderImpl이 SMTP 연결에 실패했을 때의 메시지(메시지를 보내기 전)
	private static final String CONNECTION_FAILED = "Mail server connection failed";

	private final ObjectProvider<JavaMailSender> mailSender;
	private final String from;

	NotificationMailer(ObjectProvider<JavaMailSender> mailSender, AuthProperties authProperties) {
		this.mailSender = mailSender;
		this.from = authProperties.emailVerification().mailFrom();
	}

	boolean available() {
		return mailSender.getIfAvailable() != null;
	}

	Result send(Mail mail) {
		JavaMailSender sender = mailSender.getIfAvailable();
		if (sender == null) {
			return new Result(Outcome.RETRYABLE, null, "MAIL_NOT_CONFIGURED");
		}
		MimeMessage message = sender.createMimeMessage();
		try {
			MimeMessageHelper helper = new MimeMessageHelper(message, true, StandardCharsets.UTF_8.name());
			helper.setFrom(from);
			helper.setTo(mail.to());
			helper.setSubject(mail.subject());
			helper.setText(mail.text(), mail.html());
		} catch (MessagingException e) {
			return new Result(Outcome.FAILED, null, "MAIL_PREPARATION");
		}
		try {
			sender.send(message);
		} catch (MailAuthenticationException e) {
			return new Result(Outcome.RETRYABLE, null, "MAIL_AUTHENTICATION");
		} catch (MailSendException e) {
			return connectionFailed(e) ? new Result(Outcome.RETRYABLE, null, "MAIL_CONNECTION")
				: new Result(Outcome.UNKNOWN, null, "MAIL_SEND");
		} catch (MailException e) {
			return new Result(Outcome.UNKNOWN, null, e.getClass().getSimpleName());
		}
		return new Result(Outcome.SENT, messageId(message), null);
	}

	// 메일 서버에 붙지 못함(메시지를 보내기 전): 연결 예외 타입이나 JavaMailSenderImpl의 연결 실패 메시지로 판단한다
	static boolean connectionFailed(MailSendException e) {
		if (e.getMessage() != null && e.getMessage().startsWith(CONNECTION_FAILED)) {
			return true;
		}
		for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
			if (cause instanceof ConnectException || cause instanceof UnknownHostException
				|| cause.getClass().getSimpleName().equals("MailConnectException")) {
				return true;
			}
		}
		return false;
	}

	private static String messageId(MimeMessage message) {
		try {
			return message.getMessageID();
		} catch (MessagingException e) {
			return null;
		}
	}

	enum Outcome {
		SENT,
		/** 메일 서버에 붙기 전 실패: 다시 보내도 중복이 아니다 */
		RETRYABLE,
		/** 메시지를 만들지 못함: 보내지 않았다 */
		FAILED,
		/** 전송 중 오류: 보냈는지 모른다 */
		UNKNOWN
	}

	record Mail(String to, String subject, String text, String html) {
	}

	record Result(Outcome outcome, String messageId, String error) {
	}
}
