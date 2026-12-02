package a509.sai42.integration.ai.extraction;

/** AI/BE가 함께 승인한 모델 요청 계약. 같은 버전의 모델/한도는 바꾸지 않는다. */
public enum CompanyModelContract {

	V1("company-model-request-v1", "gpt-6.1-sol", 4000);

	private final String version;
	private final String model;
	private final int maxOutputTokens;

	CompanyModelContract(String version, String model, int maxOutputTokens) {
		this.version = version;
		this.model = model;
		this.maxOutputTokens = maxOutputTokens;
	}

	static CompanyModelContract require(String version) {
		for (CompanyModelContract contract : values()) {
			if (contract.version.equals(version)) {
				return contract;
			}
		}
		throw CompanyTransmissionPolicy.rejected();
	}

	String model() {
		return model;
	}

	int maxOutputTokens() {
		return maxOutputTokens;
	}
}
