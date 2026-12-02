package a509.sai42.company.profile.supplement;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Component;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.profile.supplement.ProfileItemRepository.NewRow;
import a509.sai42.company.profile.supplement.SupplementFields.Normalized;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 문서 값 확인(6.13)으로 프로필 보완값(050 DOCUMENT_REVIEW)을 만든다. 값 형식은 직접 보완(6.11)과 같은 검사를 쓴다.
 * 확인 기록(079)에 실제로 저장할 값을 남겨야 해서 검사·정리(prepare)와 저장(insert)을 나눈다: prepare → 079 기록 → insert.
 * 공공 값 충돌 확인은 하지 않는다(문서가 근거). 기업 잠금·재확정·재분석 요청은 호출한 쪽이 한다.
 */
@Component
public class DocumentReviewSupplements {

	/** 수행 이력(6.11 PROJECT_HISTORY) 항목 */
	public static final String PROJECT = SupplementFields.PROJECT;
	/** 문서 값 확인으로 다시 확정할 때의 053 change_reason */
	public static final String CHANGE_REASON = "DOCUMENT_REVIEW";

	private final ProfileItemRepository items;
	private final JsonMapper jsonMapper;

	DocumentReviewSupplements(ProfileItemRepository items, JsonMapper jsonMapper) {
		this.items = items;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * 항목·범위·값을 6.11과 같이 검사하고, 새 항목 ID로 범위를 정리한다(번호 없는 인증·수행 이력은 itemKey).
	 *
	 * @throws a509.sai42.common.exception.BusinessException 422 VALIDATION_ERROR(어느 칸인지 fieldErrors)
	 */
	public Prepared prepare(String field, JsonNode scope, JsonNode value) {
		UUID itemId = IdGenerator.newId();
		Normalized normalized = SupplementFields.validate(field, null, scope, value, itemId);
		return new Prepared(field, itemId, jsonMapper.writeValueAsString(normalized.scope()),
			items.canonicalJson(jsonMapper.writeValueAsString(normalized.value())));
	}

	/**
	 * 준비한 값을 문서 확인 보완값으로 저장한다(첫 버전, ACTIVE, 검증 전).
	 *
	 * @param reviewId 이 값을 정한 확인 기록(079). 같은 기업 문서의 기록인지는 호출한 쪽이 확인했다
	 */
	public void insert(Prepared prepared, UUID companyId, UUID userId, UUID reviewId, Instant now) {
		items.insert(new NewRow(IdGenerator.newId(), companyId, userId, prepared.field(), prepared.valueJson(),
			prepared.scopeJson(), now, null, prepared.itemId(), 1, ProfileItemService.ACTIVE, null,
			Objects.requireNonNull(reviewId, "reviewId")));
	}

	/**
	 * 문서를 지울 때 함께 뺄 항목: 이 문서의 확인값으로 만든 항목 중 최신 버전이 아직 그 확인값이고 ACTIVE인 것.
	 * 확인 뒤 회원이 6.11로 고친 항목은 회원 입력이라 남긴다.
	 */
	public List<DocumentItem> findDocumentItems(UUID companyId, UUID documentId) {
		return items.findLatestFromDocument(companyId, documentId).stream().map(this::item).toList();
	}

	/**
	 * 문서별 프로필 반영 현황(자료함 목록·상세, 삭제 영향). 문서 수와 상관없이 한 문장으로 읽어 두 값이 같은 시점이다.
	 * <ul>
	 *   <li>applied: findDocumentItems와 같은 기준(지금 프로필에 이 문서 확인값으로 들어가 있는 항목, 문서를 지우면 빠짐)</li>
	 *   <li>editedCount: 이 문서 확인값으로 시작했지만 회원이 6.11로 고쳐 문서를 지워도 남는 항목 수</li>
	 * </ul>
	 * 관리자 변경 재확인 보류(6.18A) 항목도 포함한다(삭제하면 함께 빠지므로).
	 *
	 * @return 받은 문서 ID마다 값이 있다(반영된 항목이 없으면 빈 목록·0)
	 */
	public Map<UUID, DocumentItems> appliedByDocument(UUID companyId, Collection<UUID> documentIds) {
		Map<UUID, List<DocumentItem>> applied = new HashMap<>();
		Map<UUID, Integer> edited = new HashMap<>();
		for (ProfileItemRepository.DocumentItemRow row : items.findDocumentItems(companyId, documentIds)) {
			if (row.edited()) {
				edited.merge(row.documentId(), 1, Integer::sum);
			} else {
				applied.computeIfAbsent(row.documentId(), id -> new ArrayList<>()).add(item(row.row()));
			}
		}
		Map<UUID, DocumentItems> result = new HashMap<>();
		for (UUID documentId : documentIds) {
			result.put(documentId, new DocumentItems(List.copyOf(applied.getOrDefault(documentId, List.of())),
				edited.getOrDefault(documentId, 0)));
		}
		return result;
	}

	/** 문서 한 건의 프로필 반영 현황(appliedByDocument와 같은 기준). */
	public DocumentItems applied(UUID companyId, UUID documentId) {
		return appliedByDocument(companyId, List.of(documentId)).get(documentId);
	}

	private DocumentItem item(ProfileItemRepository.DocumentRow row) {
		return new DocumentItem(row.itemId(), row.field(), jsonMapper.readTree(row.valueJson()));
	}

	/**
	 * 그 항목들(findDocumentItems와 같은 기준)에 다음 버전을 DELETED로 추가한다(6.11 삭제와 같은 방식, 이전 버전·과거 확정본은
	 * 남음). 무효화·기업 잠금·재확정은 호출한 쪽이 한다(같은 트랜잭션, 기업 잠금 뒤).
	 *
	 * @param actorId 지운 회원. 시스템 정리(마지막 회원 탈퇴 등)면 null이고, 그때는 항목의 마지막 작성자로 남긴다
	 * @return 지운 항목 ID
	 */
	public List<UUID> deleteDocumentItems(UUID companyId, UUID documentId, UUID actorId, Instant now) {
		List<ProfileItemRepository.DocumentRow> rows = items.findLatestFromDocument(companyId, documentId);
		for (ProfileItemRepository.DocumentRow row : rows) {
			items.insert(new NewRow(IdGenerator.newId(), companyId, actorId == null ? row.authorId() : actorId,
				row.field(), row.valueJson(), row.scopeJson(), now, row.rowId(), row.itemId(), row.itemVersion() + 1,
				ProfileItemService.DELETED, null));
		}
		return rows.stream().map(ProfileItemRepository.DocumentRow::itemId).toList();
	}

	/**
	 * 문서 확인으로 만든 항목(삭제 영향 안내).
	 *
	 * @param itemId 6.11 항목 ID
	 * @param value  지금 값(실적 title·인증 name 등 화면 안내용)
	 */
	public record DocumentItem(UUID itemId, String field, JsonNode value) {

		/** 화면 안내용 이름: 실적은 제목, 인증은 인증명. 그 밖에는 null */
		public String label() {
			return value.path("title").asString(value.path("name").asString(null));
		}
	}

	/**
	 * @param applied     지금 프로필에 이 문서 확인값으로 들어가 있는 항목(문서를 지우면 빠짐)
	 * @param editedCount 이 문서에서 시작했지만 회원이 고쳐 문서를 지워도 남는 항목 수
	 */
	public record DocumentItems(List<DocumentItem> applied, int editedCount) {
	}

	/**
	 * @param itemId    새 보완 항목 ID(6.11 항목 ID)
	 * @param valueJson 저장할 값(정규화한 JSON). 확인 기록의 최종값으로도 쓴다
	 */
	public record Prepared(String field, UUID itemId, String scopeJson, String valueJson) {
	}
}
