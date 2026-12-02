package a509.sai42.notice.version;

import java.util.Objects;

/**
 * 공고(ERD 002 opportunity)의 불변 식별 키와 표시용 공고번호.
 *
 * <p>근거: ERD 002 {@code UNIQUE (source_system, source_record_key, source_unit_key)},
 * {@code CHECK (unit_type <> 'ANNOUNCEMENT' OR source_unit_key = '')}, 식별 키 INSERT 후 변경 금지.
 * 기능명세 NTC-001 "논리 공고는 공고번호로 식별하고 차수({@code bidNtceOrd})는 해당 공고의 버전으로 관리한다".</p>
 */
public record NoticeIdentity(
		String sourceSystem,
		String sourceRecordKey,
		String sourceUnitKey,
		OpportunityKind opportunityKind,
		UnitType unitType,
		String noticeNo
) {

	public NoticeIdentity {
		requireText(sourceSystem, "sourceSystem");
		requireText(sourceRecordKey, "sourceRecordKey");
		Objects.requireNonNull(sourceUnitKey, "sourceUnitKey");
		Objects.requireNonNull(opportunityKind, "opportunityKind");
		Objects.requireNonNull(unitType, "unitType");
		if (unitType == UnitType.ANNOUNCEMENT && !sourceUnitKey.isEmpty()) {
			throw new IllegalArgumentException("ANNOUNCEMENT 공고의 sourceUnitKey는 빈 문자열이어야 합니다.");
		}
		if (noticeNo != null && noticeNo.isBlank()) {
			throw new IllegalArgumentException("noticeNo는 null이거나 공백이 아니어야 합니다.");
		}
	}

	private static void requireText(String value, String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException(name + "는 비어 있을 수 없습니다.");
		}
	}

	/** ERD d_opportunity_kind. */
	public enum OpportunityKind {
		PROCUREMENT, GOVERNMENT_RND, OTHER_RND
	}

	/** ERD d_unit_type. */
	public enum UnitType {
		ANNOUNCEMENT, APPLICATION_UNIT
	}
}
