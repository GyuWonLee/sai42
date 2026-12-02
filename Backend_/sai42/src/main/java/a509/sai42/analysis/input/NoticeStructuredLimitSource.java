package a509.sai42.analysis.input;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * BE2 구현 포트: 나라장터 면허 제한·참가 가능 지역 정형값. BE3 서버 자격 판정({@code StructuredEligibilityJudge})의 공고 쪽 입력이다.
 * 채택 묶음({@link NoticeFixedInputSource})과 출처가 달라 별도 포트로 받는다: 면허·지역은 나라장터 조건 조회로 003
 * {@code input_components_json}의 {@code license_limit}·{@code participation_region} {@code content_sha256}에 봉인된다.
 * <ul>
 *   <li>신청 단위는 부모 공고 기준. {@code sourceVersionId}는 실제로 읽은 부모 003이다.</li>
 *   <li>{@link Status#EMPTY}: 제한 없음(판정 대상 아님). {@link Status#NOT_COLLECTED}: 알 수 없음(원문 확인).
 *       {@link Status#COLLECTED}인데 목록이 비어 있음: 11-05 이전 확정 버전의 백필 전(보류·원문 확인). 행이 없다고 제한 없음으로 보지 않는다.</li>
 *   <li>확정 003의 해시는 바뀌지 않는다. BE3는 {@code contentSha256}·{@code sourceVersionId}를 판정 근거·입력 고정에 남긴다.</li>
 * </ul>
 */
public interface NoticeStructuredLimitSource {

	StructuredLimits findStructuredLimits(UUID noticeVersionId);

	enum Status { COLLECTED, EMPTY, NOT_COLLECTED }

	record StructuredLimits(UUID noticeVersionId, UUID sourceVersionId, License license, Region region) {
		public StructuredLimits {
			Objects.requireNonNull(noticeVersionId);
			Objects.requireNonNull(sourceVersionId);
			Objects.requireNonNull(license);
			Objects.requireNonNull(region);
		}
	}

	/** 면허 제한 그룹(그룹 안 OR, 그룹끼리 AND). */
	record License(Status status, String contentSha256, List<Group> groups) {
		public License {
			Objects.requireNonNull(status);
			groups = groups == null ? List.of() : List.copyOf(groups);
		}
	}

	/** @param groupNo 원천 그룹 번호. 없으면 null(BE2 UNKNOWN 그룹 + review_required) */
	record Group(String groupNo, boolean reviewRequired, List<Item> items) {
		public Group { items = items == null ? List.of() : List.copyOf(items); }
	}

	/**
	 * @param industryCode        030 {@code industry_code}(형식이 달라 해석하지 못하면 null)
	 * @param parseStatus         030 {@code parse_status}(SUCCEEDED·FAILED·NOT_COLLECTED·NOT_APPLICABLE)
	 * @param mainFieldRestricted 나라장터 주력 분야 제한이 함께 걸림(BE2가 029 원문에만 보관). 코드가 맞아도 원문 확인
	 * @param industryName        030 {@code industry_name}(나라장터 업종 이름 원문, 해석하지 못하면 null). 화면 표시용이고 판정은 코드로 한다(BE3 11-12 요청)
	 */
	record Item(String industryCode, String parseStatus, boolean mainFieldRestricted, String industryName) {

		/** 업종 이름 없이 만드는 기존 생성자(호환). */
		public Item(String industryCode, String parseStatus, boolean mainFieldRestricted) {
			this(industryCode, parseStatus, mainFieldRestricted, null);
		}
	}

	/** @param names 020 {@code region_name}(나라장터 {@code prtcptPsblRgnNm} 원문) */
	record Region(Status status, String contentSha256, List<String> names) {
		public Region {
			Objects.requireNonNull(status);
			names = names == null ? List.of() : List.copyOf(names);
		}
	}
}
