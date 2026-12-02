package a509.sai42.notice.preparation;

import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.CompanyDocumentValidityQueryService;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.DocumentValidity;
import a509.sai42.company.api.DocumentValidity.CertificationValidity;
import a509.sai42.company.api.ProfileFields;

/**
 * PRE-003B 2차: 보관 자료(문서)의 인증 유효기간·서류상 기업명 판정(BE1 6.12D 조회, 11-07 합의).
 *
 * <ul>
 *   <li>값: BE1 {@link CompanyDocumentValidityQueryService#findConfirmed}(회원이 확인한 인증 값만). BE1 테이블을 직접 읽지 않는다.
 *       한 번에 {@value CompanyDocumentValidityQueryService#MAX_DOCUMENTS}개씩 나눠 부른다(결과는 입력 순서).</li>
 *   <li>기준일: 공고 대표 마감 시각을 <b>한국 날짜</b>로 바꾼 날. 대표 마감이 미확정이면 오늘(한국 날짜).</li>
 *   <li>판정: {@code validFrom ≤ 기준일 ≤ validUntil}(당일 포함)이면 VALID, 시작일이 기준일 뒤면 NOT_YET_VALID,
 *       유효기간이 기준일 전이면 EXPIRED, 인증 값이 없거나 끝나는 날이 없으면 UNKNOWN. 무기한 인증({@code noExpiry}, BE1 11-11)은
 *       끝나는 날 조건을 통과로 보아 VALID이고, 시작일 조건(NOT_YET_VALID)은 따로 본다.</li>
 *   <li>인증이 여럿이면 제출 항목(제목·설명)과 맞는 인증({@code certType}·{@code name})을 고르고, 고를 수 없으면 가장 빨리 끝나는
 *       유효기간의 인증으로 본다(자료함과 같은 기준).</li>
 *   <li>기업명: 고른 인증의 {@code holderName}과 우리 기업 공식 이름(BE1 프로필 {@code companyName}, COMPANY_SHARED)을
 *       "(주)"·"㈜"·"주식회사"·공백·문장부호를 뺀 뒤 비교한다. 둘 중 하나라도 없으면 비교하지 않는다.</li>
 *   <li>새 추천에서는 EXPIRED·NOT_YET_VALID·기업명 불일치·관리자 변경 재확인 보류(BE1 {@code adminChangeReviewPending}, 11-08 BE1)를
 *       뺀다. 이미 연결된 서류는 그대로 두고 상태만 보여 준다.</li>
 * </ul>
 */
@Component
class DocumentValidityJudge {

	static final ZoneId KOREA = ZoneId.of("Asia/Seoul");

	private static final Pattern NON_WORD = Pattern.compile("[^\\p{L}\\p{N}]+");
	private static final Pattern CORPORATE = Pattern.compile("\\(주\\)|㈜|주식회사|\\(유\\)|유한회사");

	enum Status {
		VALID,
		EXPIRED,
		// 유효기간 시작 전(시작일이 기준일보다 뒤)
		NOT_YET_VALID,
		// 회원이 확인한 유효기간 값이 없음(인증서 아님·확인 전·못 읽음)
		UNKNOWN
	}

	/**
	 * @param validUntil     판정에 쓴 인증의 끝나는 날. 없으면 null
	 * @param holderMismatch 서류상 기업명이 우리 기업 공식 이름과 다름
	 * @param reviewPending  관리자 변경으로 새 관리자의 재확인을 기다리는 서류(BE1 {@code adminChangeReviewPending}, ACC-010).
	 *                       보류 중인 인증 값은 BE1이 이미 빼서 주므로 유효 상태는 대개 UNKNOWN이다
	 */
	record Judgement(Status validity, LocalDate validUntil, boolean holderMismatch, boolean reviewPending) {

		static final Judgement UNKNOWN = new Judgement(Status.UNKNOWN, null, false, false);

		Judgement(Status validity, LocalDate validUntil, boolean holderMismatch) {
			this(validity, validUntil, holderMismatch, false);
		}

		/** 새 추천에 넣어도 되는지(만료·시작 전·기업명 불일치·관리자 변경 재확인 보류 제외). */
		boolean suggestable() {
			return validity != Status.EXPIRED && validity != Status.NOT_YET_VALID && !holderMismatch && !reviewPending;
		}
	}

	/** 한 판정 묶음의 기준(기준일·우리 기업 이름·문서별 확인 값). */
	record Basis(LocalDate referenceDate, String companyName, Map<UUID, DocumentValidity> documents) {

		Judgement judge(UUID documentId, String itemText) {
			DocumentValidity validity = documents.get(documentId);
			if (validity == null) {
				return Judgement.UNKNOWN;
			}
			Judgement judged = DocumentValidityJudge.judge(validity.certifications(), referenceDate, itemText, companyName);
			return validity.adminChangeReviewPending()
				? new Judgement(judged.validity(), judged.validUntil(), judged.holderMismatch(), true) : judged;
		}
	}

	private final CompanyDocumentValidityQueryService validities;
	private final CompanyProfileQueryService profiles;
	private final Clock clock;

	DocumentValidityJudge(CompanyDocumentValidityQueryService validities, CompanyProfileQueryService profiles,
		Clock clock) {
		this.validities = validities;
		this.profiles = profiles;
		this.clock = clock;
	}

	/**
	 * @param deadline 공고 대표 마감 시각. 미확정이면 null(오늘 기준)
	 */
	Basis basis(UUID companyId, Collection<UUID> documentIds, Instant deadline) {
		LocalDate reference = deadline == null ? LocalDate.now(clock.withZone(KOREA))
			: deadline.atZone(KOREA).toLocalDate();
		Map<UUID, DocumentValidity> found = new HashMap<>();
		List<UUID> ids = new ArrayList<>(new LinkedHashSet<>(documentIds));
		for (int from = 0; from < ids.size(); from += CompanyDocumentValidityQueryService.MAX_DOCUMENTS) {
			List<UUID> batch = ids.subList(from, Math.min(ids.size(),
				from + CompanyDocumentValidityQueryService.MAX_DOCUMENTS));
			for (DocumentValidity v : validities.findConfirmed(companyId, batch)) {
				found.put(v.documentId(), v);
			}
		}
		return new Basis(reference, found.isEmpty() ? null : companyName(companyId), Map.copyOf(found));
	}

	private String companyName(UUID companyId) {
		return profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED)
			.flatMap(p -> p.items().stream().filter(i -> ProfileFields.COMPANY_NAME.equals(i.field()))
				.map(i -> i.value() == null ? null : i.value().toString()).filter(Objects::nonNull).findFirst())
			.orElse(null);
	}

	static Judgement judge(List<CertificationValidity> certifications, LocalDate reference, String itemText,
		String companyName) {
		if (certifications == null || certifications.isEmpty()) {
			return Judgement.UNKNOWN;
		}
		String item = compact(itemText);
		List<CertificationValidity> matching = certifications.stream()
			.filter(c -> matches(item, c.certType()) || matches(item, c.name())).toList();
		// 가장 빨리 끝나는 인증을 고른다. 순서: 끝나는 날이 있는 것(빠른 순) → 끝나는 날을 모르는 것 → 무기한(BE1 noExpiry,
		// BE1 11-11). 끝나는 날을 모르는 인증은 더 일찍 끝날 수 있으므로 무기한보다 앞에 둔다(목록 순서에 따라 결과가 달라지지 않게)
		CertificationValidity chosen = (matching.isEmpty() ? certifications : matching).stream()
			.min(Comparator.<CertificationValidity>comparingInt(c -> c.noExpiry() ? 2 : c.validUntil() == null ? 1 : 0)
				.thenComparing(c -> c.noExpiry() ? null : c.validUntil(), Comparator.nullsLast(Comparator.naturalOrder())))
			.orElseThrow();
		Status status;
		if (chosen.validFrom() != null && chosen.validFrom().isAfter(reference)) {
			// 시작 조건은 무기한이어도 따로 본다
			status = Status.NOT_YET_VALID;
		} else if (chosen.noExpiry()) {
			// 끝나는 날 조건은 통과로 본다
			status = Status.VALID;
		} else if (chosen.validUntil() == null) {
			status = Status.UNKNOWN;
		} else {
			status = chosen.validUntil().isBefore(reference) ? Status.EXPIRED : Status.VALID;
		}
		String holder = companyNameKey(chosen.holderName());
		String ours = companyNameKey(companyName);
		boolean mismatch = !holder.isEmpty() && !ours.isEmpty() && !holder.equals(ours);
		return new Judgement(status, chosen.validUntil(), mismatch);
	}

	private static boolean matches(String item, String value) {
		String v = compact(value);
		return v.length() >= 3 && item.contains(v);
	}

	/** 기업명 비교 키: NFC·소문자, "(주)"·"㈜"·"주식회사"·"(유)"·"유한회사"·공백·문장부호 제거. */
	static String companyNameKey(String name) {
		if (name == null) {
			return "";
		}
		String s = Normalizer.normalize(name, Normalizer.Form.NFC);
		return compact(CORPORATE.matcher(s).replaceAll(""));
	}

	private static String compact(String text) {
		if (text == null) {
			return "";
		}
		return NON_WORD.matcher(Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT)).replaceAll("");
	}
}
