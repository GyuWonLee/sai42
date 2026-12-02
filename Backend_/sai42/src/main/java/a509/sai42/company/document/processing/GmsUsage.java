package a509.sai42.company.document.processing;

import java.math.BigDecimal;
import java.math.RoundingMode;

import a509.sai42.company.document.processing.GmsBudgetProperties.Price;
import tools.jackson.databind.JsonNode;

/**
 * GMS(Responses API) 요청의 예상 비용과 응답 usage의 실제 비용. 크레딧은 소수 셋째 자리에서 올림한다(보수적).
 * 추론 토큰(output_tokens_details.reasoning_tokens)은 output_tokens에 이미 들어 있어 따로 더하지 않는다.
 */
final class GmsUsage {

	private static final int SCALE = 3;

	private GmsUsage() {
	}

	static String model(JsonNode request) {
		return request.path("model").asString(null);
	}

	/** 예상 비용: 요청 글자 수 × 계수(입력 토큰 추정) × 입력 단가 + 최대 출력 토큰 × 출력 단가. 최대 출력이 없으면 null. */
	static BigDecimal estimate(JsonNode request, Price price, BigDecimal inputTokensPerChar) {
		JsonNode maxOutput = request.path("max_output_tokens");
		if (!maxOutput.canConvertToLong() || maxOutput.asLong() <= 0) {
			return null;
		}
		BigDecimal inputTokens = BigDecimal.valueOf(request.toString().length()).multiply(inputTokensPerChar)
			.setScale(0, RoundingMode.CEILING);
		return credits(inputTokens, BigDecimal.valueOf(maxOutput.asLong()), price);
	}

	/** 응답 usage. 입력·출력 토큰이 모두 있어야 한다. 없으면 null(과금 여부 확인 대기). */
	static Tokens tokens(JsonNode response) {
		JsonNode usage = response == null ? null : response.path("usage");
		if (usage == null || !usage.path("input_tokens").canConvertToLong()
			|| !usage.path("output_tokens").canConvertToLong()) {
			return null;
		}
		JsonNode reasoning = usage.path("output_tokens_details").path("reasoning_tokens");
		return new Tokens(usage.path("input_tokens").asLong(), usage.path("output_tokens").asLong(),
			reasoning.canConvertToLong() ? reasoning.asLong() : null);
	}

	static BigDecimal credits(Tokens tokens, Price price) {
		return credits(BigDecimal.valueOf(tokens.input()), BigDecimal.valueOf(tokens.output()), price);
	}

	private static BigDecimal credits(BigDecimal inputTokens, BigDecimal outputTokens, Price price) {
		return inputTokens.multiply(price.input()).add(outputTokens.multiply(price.output()))
			.setScale(SCALE, RoundingMode.CEILING);
	}

	/**
	 * @param reasoning 추론 토큰(output에 포함, 기록용). 없으면 null
	 */
	record Tokens(long input, long output, Long reasoning) {
	}
}
