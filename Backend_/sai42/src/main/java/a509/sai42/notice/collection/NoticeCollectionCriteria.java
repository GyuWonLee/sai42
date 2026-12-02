package a509.sai42.notice.collection;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 공고 수집 작업의 완료 기준(047 {@code completion_criteria_json}, ERD 5.2.2). 등록 후 바뀌지 않는다.
 *
 * <p>ERD 5.2.2 필수 구조: policy_version, source_system/service/operation, adapter_version, 고정 조회 시작/종료,
 * partition, stop_rule, mandatory_record_validation=true, require_outbox_registration=true.
 * 값(정책 버전·partition·stop_rule)은 운영 정책이 정해지지 않아 등록하는 쪽이 넘긴다.</p>
 *
 * @param policyVersion 수집 정책 버전. 041 {@code policy_version}에도 같은 값을 쓴다
 * @param adapterVersion 원천 어댑터 버전. 041 {@code adapter_version}에도 같은 값을 쓴다
 * @param inquiryFrom    고정 조회 시작(포함)
 * @param inquiryTo      고정 조회 종료
 * @param partition      이 작업이 맡는 범위 구분
 * @param stopRule       종료 판정 방식(ERD 5.2.2의 세 값 중 하나)
 * @param noticeNo       공고번호 재확인 작업이면 그 공고번호(NTC-001, 기간 대신 {@code inqryDiv=2}로 조회). 기간 수집이면 null
 */
public record NoticeCollectionCriteria(String policyVersion, String sourceSystem, String serviceName,
									   String operationName, String adapterVersion, Instant inquiryFrom,
									   Instant inquiryTo, String partition, StopRule stopRule, String noticeNo) {

	public NoticeCollectionCriteria(String policyVersion, String sourceSystem, String serviceName, String operationName,
		String adapterVersion, Instant inquiryFrom, Instant inquiryTo, String partition, StopRule stopRule) {
		this(policyVersion, sourceSystem, serviceName, operationName, adapterVersion, inquiryFrom, inquiryTo, partition,
			stopRule, null);
	}

	public NoticeCollectionCriteria {
		if (noticeNo != null && noticeNo.isBlank()) {
			throw new IllegalArgumentException("재확인 공고번호가 비었습니다.");
		}
		requireText(policyVersion, "policyVersion");
		requireText(sourceSystem, "sourceSystem");
		requireText(serviceName, "serviceName");
		requireText(operationName, "operationName");
		requireText(adapterVersion, "adapterVersion");
		requireText(partition, "partition");
		Objects.requireNonNull(inquiryFrom, "inquiryFrom");
		Objects.requireNonNull(inquiryTo, "inquiryTo");
		Objects.requireNonNull(stopRule, "stopRule");
		if (inquiryFrom.isAfter(inquiryTo)) {
			throw new IllegalArgumentException("조회 시작은 종료보다 늦을 수 없습니다.");
		}
	}

	/**
	 * 047에 저장할 본문(schema_version 제외). 필수 불리언 두 값은 항상 true다.
	 */
	Map<String, Object> toJson() {
		Map<String, Object> json = new LinkedHashMap<>();
		json.put("policy_version", policyVersion);
		json.put("source_system", sourceSystem);
		json.put("service_name", serviceName);
		json.put("operation_name", operationName);
		json.put("adapter_version", adapterVersion);
		json.put("inquiry_from", inquiryFrom.toString());
		json.put("inquiry_to", inquiryTo.toString());
		json.put("partition", partition);
		json.put("stop_rule", stopRule.name());
		if (noticeNo != null) {
			json.put("notice_no", noticeNo);
		}
		json.put("mandatory_record_validation", true);
		json.put("require_outbox_registration", true);
		return json;
	}

	static NoticeCollectionCriteria fromJson(Map<String, Object> json) {
		if (!Boolean.TRUE.equals(json.get("mandatory_record_validation"))
			|| !Boolean.TRUE.equals(json.get("require_outbox_registration"))) {
			throw new IllegalStateException("완료 기준의 필수 검증·outbox 등록 값이 true가 아닙니다.");
		}
		return new NoticeCollectionCriteria(text(json, "policy_version"), text(json, "source_system"),
			text(json, "service_name"), text(json, "operation_name"), text(json, "adapter_version"),
			Instant.parse(text(json, "inquiry_from")), Instant.parse(text(json, "inquiry_to")),
			text(json, "partition"), StopRule.valueOf(text(json, "stop_rule")),
			json.get("notice_no") instanceof String noticeNo ? noticeNo : null);
	}

	private static String text(Map<String, Object> json, String key) {
		Object value = json.get(key);
		if (!(value instanceof String text)) {
			throw new IllegalStateException("완료 기준에 " + key + " 문자열이 없습니다.");
		}
		return text;
	}

	private static void requireText(String value, String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException(name + "은(는) 비어 있을 수 없습니다.");
		}
	}

	/**
	 * ERD 5.2.2 stop_rule. 어댑터별로 검증된 방식만 쓴다. 이 클래스는 어느 방식도 판정하지 않는다.
	 */
	public enum StopRule {
		NEXT_CURSOR_ABSENT,
		DOCUMENTED_EMPTY_PAGE,
		SNAPSHOT_TOTAL_REACHED
	}
}
