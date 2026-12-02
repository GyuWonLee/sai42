package a509.sai42.company.profile.supplement;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.company.api.CompanyDocumentValidityQueryService;
import a509.sai42.company.api.DocumentValidity;
import a509.sai42.company.api.DocumentValidity.CertificationValidity;
import a509.sai42.company.api.DocumentValidity.Source;

/**
 * 문서별 확인된 인증 유효기간·기업명(`notice` 모듈 보관 자료 제안용). 값은 인증 항목(050 certifications)의 최신 버전에서 읽는다.
 * 날짜는 저장할 때 형식을 검사했다(6.11 검사). 그래도 형식이 틀린 값은 그 값만 null로 두고 경고 로그를 남긴다.
 * 관리자 변경 재확인 보류 중인 인증은 값에서 빠지고 문서에 보류 여부를 표시한다(ACC-010, API 6.18A).
 */
@Service
public class DocumentValidityService implements CompanyDocumentValidityQueryService {

	private static final Logger log = LoggerFactory.getLogger(DocumentValidityService.class);

	private final ProfileItemRepository items;

	DocumentValidityService(ProfileItemRepository items) {
		this.items = items;
	}

	@Override
	@Transactional(readOnly = true)
	public List<DocumentValidity> findConfirmed(UUID companyId, Collection<UUID> documentIds) {
		Set<UUID> ids = new LinkedHashSet<>(documentIds);
		if (ids.size() > MAX_DOCUMENTS) {
			throw new IllegalArgumentException("한 번에 조회할 수 있는 문서는 " + MAX_DOCUMENTS + "개까지입니다: " + ids.size());
		}
		if (ids.isEmpty()) {
			return List.of();
		}
		Map<UUID, List<CertificationValidity>> found = new HashMap<>();
		Set<UUID> reviewPending = new HashSet<>();
		for (ProfileItemRepository.CertificationRow row : items.findCertificationsFromDocuments(companyId, ids)) {
			if (row.reviewPending()) {
				reviewPending.add(row.documentId());
			}
			List<CertificationValidity> certifications = found.computeIfAbsent(row.documentId(),
				id -> new ArrayList<>());
			if (row.itemId() != null) {
				certifications.add(new CertificationValidity(row.itemId(), row.name(), row.certType(),
					date(row.validFrom(), row.itemId(), "validFrom"),
					date(row.validUntil(), row.itemId(), "validUntil"), row.noExpiry(), row.holderName(),
					row.edited() ? Source.MEMBER_EDITED : Source.DOCUMENT_REVIEW));
			}
		}
		// 입력 순서대로, 결과에 없는 문서(다른 기업·삭제·없음)는 뺀다
		List<DocumentValidity> result = new ArrayList<>();
		for (UUID id : ids) {
			List<CertificationValidity> certifications = found.get(id);
			if (certifications != null) {
				result.add(new DocumentValidity(id, List.copyOf(certifications), reviewPending.contains(id)));
			}
		}
		return result;
	}

	// 저장할 때 형식을 검사했지만, 잘못된 값 하나로 조회 전체(`notice` 모듈 제안·자료함 목록)가 실패하지 않게 그 값만 null로 둔다
	private static LocalDate date(String value, UUID itemId, String field) {
		if (value == null || value.isBlank()) {
			return null;
		}
		try {
			return LocalDate.parse(value);
		} catch (DateTimeParseException e) {
			log.warn("인증 항목 날짜 형식이 잘못돼 값 없음으로 둡니다: itemId={}, field={}", itemId, field);
			return null;
		}
	}
}
