package a509.sai42.company.document.processing;

import java.math.BigDecimal;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 기업 문서 값 추출 GMS 예산(`company` 문서 추출 몫). 단위는 GMS 크레딧이다.
 *
 * @param dailyCreditLimit           한국 날짜 하루 한도(사용 + 미정산 예약 + 새 예약)
 * @param totalCreditLimit           프로젝트 누적 한도(이전 사용액 포함). 비우면 검사하지 않는다
 * @param priorUsedCredits           이 장부 이전에 이미 쓴 크레딧(누적을 0부터 세지 않게, 잔액 대조 뒤 넣는다)
 * @param callCreditLimit            호출 1번 예약 상한. 추정액이 넘으면 그 문서는 호출하지 않는다
 * @param documentVersionCreditLimit 같은 기업의 같은 파일(내용 해시) 누적(예약 + 사용) 한도. 지우고 다시 올려도 이어서 센다
 * @param inputTokensPerChar         입력 토큰 추정 계수(요청 글자 수 × 계수). 한국어를 고려해 보수적으로 잡는다
 * @param priceVersion               단가 버전(기록에 남긴다)
 * @param prices                     모델별 토큰당 크레딧(모델명에 점이 있어 목록으로 받는다, 예: SAI42_DOCUMENT_GMSBUDGET_PRICES_0_MODEL).
 *                                   요청 모델의 단가가 없으면 호출하지 않는다
 */
@ConfigurationProperties(prefix = "sai42.document.gms-budget")
record GmsBudgetProperties(BigDecimal dailyCreditLimit, BigDecimal totalCreditLimit, BigDecimal priorUsedCredits,
						   BigDecimal callCreditLimit, BigDecimal documentVersionCreditLimit,
						   BigDecimal inputTokensPerChar, String priceVersion, List<Price> prices) {

	GmsBudgetProperties {
		dailyCreditLimit = dailyCreditLimit == null ? BigDecimal.ZERO : dailyCreditLimit;
		priorUsedCredits = priorUsedCredits == null ? BigDecimal.ZERO : priorUsedCredits;
		callCreditLimit = callCreditLimit == null ? BigDecimal.ZERO : callCreditLimit;
		documentVersionCreditLimit = documentVersionCreditLimit == null ? BigDecimal.ZERO : documentVersionCreditLimit;
		inputTokensPerChar = inputTokensPerChar == null ? BigDecimal.ONE : inputTokensPerChar;
		priceVersion = priceVersion == null || priceVersion.isBlank() ? "unset" : priceVersion;
		prices = prices == null ? List.of() : List.copyOf(prices);
	}

	/** 요청 모델의 단가. 없으면 null. */
	Price price(String model) {
		return model == null ? null : prices.stream().filter(price -> model.equals(price.model())).findFirst().orElse(null);
	}

	/**
	 * @param model  GMS 요청의 model 값
	 * @param input  입력 토큰 1개당 크레딧
	 * @param output 출력 토큰 1개당 크레딧(추론 토큰 포함)
	 */
	record Price(String model, BigDecimal input, BigDecimal output) {
	}
}
