package a509.sai42.company.document.processing;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.document.processing.DocumentProcessingRepository.ClaimedRun;
import a509.sai42.company.document.processing.GmsBudgetProperties.Price;
import a509.sai42.company.document.processing.GmsBudgetRepository.Reservation;
import a509.sai42.company.document.processing.GmsUsage.Tokens;
import a509.sai42.integration.ai.gms.GmsResponsesClient.Outcome;
import tools.jackson.databind.JsonNode;

/**
 * 기업 문서 값 추출 GMS 예산. 호출 전에 예상 비용을 예약하고 호출 뒤 usage로 정산한다.
 * <ul>
 *   <li>예약: 사용 + 미정산 예약 + 새 예약이 하루 한도(한국 날짜)·누적 한도를 넘으면 보내지 않고 기다린다. 예약은 모두 공용 잠금으로
 *       줄을 서서(자정 앞뒤로 날짜가 달라도) 서버 여러 대여도 넘지 않는다</li>
 *   <li>예약과 호출 수 세기는 한 트랜잭션이다. 호출 수를 못 세면(점유를 잃었거나 호출 수 한도) 예약도 남지 않는다. 남은 예약은 모두
 *       보냈을 수 있는 호출이라 돌려주지 않는다(보내기 전 종료로 예약만 남는 일이 없다)</li>
 *   <li>호출 1번 예상액이 상한을 넘거나 같은 기업의 같은 파일 누적이 한도에 닿으면 그 문서는 보내지 않는다(근거를 잘라 보내지
 *       않는다. 지우고 다시 올린 같은 파일도 이어서 센다)</li>
 *   <li>요청 모델의 단가가 없으면 보내지 않고 기다린다(단가 확인 없이 유료 실행하지 않는다)</li>
 *   <li>정산: usage가 있으면 실제액(예약보다 커도 그대로), usage가 없거나 결과를 모르면 예약을 유지한 채 확인 대기, 요청이 가지
 *       않은 실패·429만 환급</li>
 *   <li>응답을 남기기 전에 종료돼 결과 없이 남은 예약은 같은 시도를 다시 예약할 때 확인 대기(UNCONFIRMED)로 닫는다. 금액은 그대로다.
 *       점유(2분)가 GMS 호출 대기 한도보다 길어 다시 잡을 때 남은 예약은 끝난 호출이다</li>
 * </ul>
 */
@Component
@EnableConfigurationProperties(GmsBudgetProperties.class)
class GmsBudget {

	static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 누적 한도·단가 미설정은 설정이 바뀌어야 풀리므로 자주 보지 않고 1시간마다 다시 본다
	private static final Duration RECHECK = Duration.ofHours(1);
	private static final Logger log = LoggerFactory.getLogger(GmsBudget.class);

	private final GmsBudgetProperties properties;
	private final GmsBudgetRepository ledger;
	private final TransactionTemplate transactions;

	GmsBudget(GmsBudgetProperties properties, GmsBudgetRepository ledger, TransactionTemplate transactions) {
		this.properties = properties;
		this.ledger = ledger;
		this.transactions = transactions;
	}

	/**
	 * 호출 전 예약. 예약했거나, 기다리거나, 이 문서는 보내지 않거나, 호출 수를 못 세어 그만둔다.
	 *
	 * @param countCall 예약과 같은 트랜잭션에서 호출 1번을 센다. false면 예약도 취소한다
	 */
	Decision reserve(ClaimedRun run, JsonNode modelRequest, Instant now, BooleanSupplier countCall) {
		String model = GmsUsage.model(modelRequest);
		Price price = properties.price(model);
		if (price == null) {
			return Decision.waitUntil(DocumentProcessingReasons.GMS_PRICE_NOT_SET, now.plus(RECHECK));
		}
		BigDecimal estimate = GmsUsage.estimate(modelRequest, price, properties.inputTokensPerChar());
		if (estimate == null) {
			return Decision.refuse(DocumentProcessingReasons.GMS_ESTIMATE_UNAVAILABLE);
		}
		if (estimate.compareTo(properties.callCreditLimit()) > 0) {
			log.info("GMS 호출 1번 예상액이 상한을 넘어 보내지 않음 runId={} estimate={}", run.runId(), estimate);
			return Decision.refuse(DocumentProcessingReasons.GMS_CALL_ESTIMATE_OVER_LIMIT);
		}
		LocalDate day = LocalDate.ofInstant(now, KST);
		return transactions.execute(status -> {
			ledger.lockReservations();
			BigDecimal today = ledger.lockDay(day);
			closeUnfinished(run, day);
			if (ledger.sameFileTotal(run.companyId(), run.fileHash()).add(estimate)
				.compareTo(properties.documentVersionCreditLimit()) > 0) {
				return Decision.refuse(DocumentProcessingReasons.GMS_DOCUMENT_BUDGET_REACHED);
			}
			if (properties.totalCreditLimit() != null && ledger.total().add(properties.priorUsedCredits()).add(estimate)
				.compareTo(properties.totalCreditLimit()) > 0) {
				log.warn("GMS 누적 한도 도달: 기업 문서 값 추출을 멈춤 limit={}", properties.totalCreditLimit());
				return Decision.waitUntil(DocumentProcessingReasons.GMS_TOTAL_LIMIT, now.plus(RECHECK));
			}
			if (today.add(estimate).compareTo(properties.dailyCreditLimit()) > 0) {
				log.warn("GMS 하루 한도 도달: 기업 문서 값 추출을 내일로 미룸 day={} limit={}", day,
					properties.dailyCreditLimit());
				return Decision.waitUntil(DocumentProcessingReasons.GMS_DAILY_LIMIT, nextDay(now));
			}
			if (!countCall.getAsBoolean()) {
				status.setRollbackOnly();
				return Decision.notCounted();
			}
			Reservation reservation = new Reservation(IdGenerator.newId(), run.runId(), run.documentId(),
				run.contentVersion(), day, model, properties.priceVersion(), estimate);
			ledger.reserve(reservation);
			return Decision.reserved(reservation);
		});
	}

	// 이 시도에서 결과 없이 남은 예약을 확인 대기로 닫는다(하루 행 금액은 그대로, 장부에서 결과 모름으로 보이게)
	private void closeUnfinished(ClaimedRun run, LocalDate lockedDay) {
		for (Reservation orphan : ledger.unfinishedReservations(run.runId())) {
			if (!orphan.day().equals(lockedDay)) {
				ledger.lockDay(orphan.day());
			}
			if (!ledger.finished(orphan.callId())) {
				log.warn("GMS 결과 없이 남은 예약을 확인 대기로 닫음 callId={} runId={}", orphan.callId(), run.runId());
				ledger.finish(orphan, "UNCONFIRMED", orphan.credits(), null);
			}
		}
	}

	/**
	 * 호출 결과로 정산한다. 같은 호출을 두 번 정산해도 한 번만 남는다(그날 행을 잠근 뒤 결과가 이미 있으면 그대로 둔다).
	 */
	void settle(Reservation reservation, Outcome outcome) {
		transactions.executeWithoutResult(status -> {
			ledger.lockDay(reservation.day());
			if (ledger.finished(reservation.callId())) {
				return;
			}
			if (outcome.responded()) {
				Tokens tokens = GmsUsage.tokens(outcome.response());
				if (tokens != null) {
					// 단가는 예약한 요청 모델 기준(응답 모델명은 날짜 붙은 스냅숏일 수 있다)
					ledger.finish(reservation, "SETTLED",
						GmsUsage.credits(tokens, properties.price(reservation.model())), tokens);
					return;
				}
			} else if (outcome.retryable()) {
				// 요청이 가지 않은 연결 실패·429: 과금되지 않았다
				ledger.finish(reservation, "RELEASED", BigDecimal.ZERO, null);
				return;
			}
			// usage 없음·타임아웃·그 밖의 실패: 과금 여부를 모르니 예약을 유지한다(시간이 지나도 돌려주지 않는다)
			log.warn("GMS 사용량 확인 대기 callId={} runId={}", reservation.callId(), reservation.runId());
			ledger.finish(reservation, "UNCONFIRMED", reservation.credits(), null);
		});
	}

	/**
	 * 보관한 원응답의 정산이 멈췄으면 이어서 한다(응답 보관 뒤 정산 실패·종료). GMS는 다시 부르지 않는다.
	 *
	 * @param callId 보관한 원응답의 호출. 없으면(이 장부 전에 보관한 응답) 아무것도 하지 않는다
	 */
	void settleSaved(UUID callId, JsonNode response) {
		if (callId == null) {
			return;
		}
		ledger.findReservation(callId).ifPresent(reservation ->
			settle(reservation, new Outcome(response, null, null, false, null)));
	}

	// 다음 한국 날짜 00:00
	static Instant nextDay(Instant now) {
		return LocalDate.ofInstant(now, KST).plusDays(1).atStartOfDay(KST).toInstant();
	}

	/**
	 * @param reservation 예약했으면 있다
	 * @param waitReason  기다릴 사유(077 wait_reason). 기다리면 있다
	 * @param retryAt     다시 볼 시각
	 * @param refuseCode  이 문서는 보내지 않을 사유(077 error_code). 있으면 직접 입력 안내로 닫는다
	 */
	record Decision(Reservation reservation, String waitReason, Instant retryAt, String refuseCode) {

		static Decision reserved(Reservation reservation) {
			return new Decision(reservation, null, null, null);
		}

		static Decision waitUntil(String reason, Instant retryAt) {
			return new Decision(null, reason, retryAt, null);
		}

		static Decision refuse(String code) {
			return new Decision(null, null, null, code);
		}

		// 호출 수를 못 셌다(점유를 잃었거나 호출 수 한도): 아무것도 남기지 않고 그만둔다
		static Decision notCounted() {
			return new Decision(null, null, null, null);
		}
	}
}
