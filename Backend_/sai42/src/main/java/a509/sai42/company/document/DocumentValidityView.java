package a509.sai42.company.document;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import a509.sai42.company.api.DocumentValidity.CertificationValidity;

/**
 * 자료 보관함의 인증 유효기간 표시(6.12-1). 기준은 오늘(한국 날짜)이고, 시작일부터 마지막 날까지 유효하다.
 * 회원이 확인한 인증 값만 본다(6.12D와 같은 값). 준비 화면은 공고 마감을 기준으로 따로 판정한다.
 */
public final class DocumentValidityView {

	// 문서 한 줄 표시에서 먼저 보이는 순서
	private static final List<Status> SUMMARY_ORDER = List.of(Status.EXPIRED, Status.NOT_YET_VALID, Status.VALID);

	private DocumentValidityView() {
	}

	/**
	 * 문서 한 줄 표시: 인증 하나라도 지났으면 만료, 아니면 하나라도 시작 전이면 시작 전, 아니면 유효.
	 *
	 * @param validUntil 가장 빨리 끝나는 유효기간 마지막 날. 마지막 날 값이 하나도 없으면 null
	 */
	public record Summary(Status validity, LocalDate validUntil) {

		static Summary of(List<CertificationValidity> certifications, LocalDate today) {
			List<Status> statuses = certifications.stream()
				.map(c -> status(c.validFrom(), c.validUntil(), c.noExpiry(), today)).toList();
			Status validity = SUMMARY_ORDER.stream().filter(statuses::contains).findFirst().orElse(Status.UNKNOWN);
			LocalDate validUntil = certifications.stream().map(CertificationValidity::validUntil)
				.filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null);
			return new Summary(validity, validUntil);
		}
	}

	/**
	 * 상세의 인증별 표시.
	 *
	 * @param itemId     프로필 항목 ID(6.11)
	 * @param holderName 서류에 적힌 인증 대상 기업명
	 */
	public record Certification(UUID itemId, String name, String certType, LocalDate validFrom, LocalDate validUntil,
								boolean noExpiry, String holderName, Status validity) {

		static List<Certification> of(List<CertificationValidity> certifications, LocalDate today) {
			return certifications.stream().map(c -> new Certification(c.itemId(), c.name(), c.certType(),
				c.validFrom(), c.validUntil(), c.noExpiry(), c.holderName(),
				status(c.validFrom(), c.validUntil(), c.noExpiry(), today))).toList();
		}
	}

	public enum Status {
		VALID,
		EXPIRED,
		// 시작일이 아직 오지 않음
		NOT_YET_VALID,
		// 회원이 확인한 유효기간 마지막 날이 없고 무기한도 아님(인증서 아님, 확인 전, 못 읽음)
		UNKNOWN
	}

	// 지난 것이 먼저(시작일이 마지막 날보다 늦게 잘못 적혀 있어도 만료). 시작일만 있고 마지막 날이 없으면 시작 전 또는 UNKNOWN
	// 무기한은 마지막 날이 없어도 시작했으면 유효다
	private static Status status(LocalDate validFrom, LocalDate validUntil, boolean noExpiry, LocalDate today) {
		if (validUntil != null && validUntil.isBefore(today)) {
			return Status.EXPIRED;
		}
		if (validFrom != null && validFrom.isAfter(today)) {
			return Status.NOT_YET_VALID;
		}
		return validUntil == null && !noExpiry ? Status.UNKNOWN : Status.VALID;
	}
}
