package a509.sai42.company.interest;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.company.BusinessField;
import a509.sai42.company.BusinessFieldKind;
import a509.sai42.company.BusinessFieldRepository;

/**
 * 선택할 수 있는 관심 분야 코드(ERD 059). 활성 코드 중 그룹이거나 활성 그룹 아래 세부만 고를 수 있다.
 * 목록 API와 가입·변경 시 코드 검사가 같은 기준을 쓴다(목록에 없는 코드로 저장되지 않게). 변경에서 이미 고른 코드만 예외다.
 */
@Service
public class InterestFieldCatalog {

	// 가입(6.2)·변경 요청 본문의 필드 이름
	static final String FIELD = "interestIndustries";

	private static final Comparator<BusinessField> DISPLAY_ORDER = Comparator
		.comparingInt(BusinessField::getDisplayOrder)
		.thenComparing(BusinessField::getFieldCode);

	private final BusinessFieldRepository businessFields;

	public InterestFieldCatalog(BusinessFieldRepository businessFields) {
		this.businessFields = businessFields;
	}

	/**
	 * 그룹 아래에 세부를 넣은 목록. 그룹·세부 모두 표시 순서, 같으면 코드 순서다.
	 */
	@Transactional(readOnly = true)
	public List<InterestFieldGroup> groups() {
		List<BusinessField> selectable = selectable();
		Map<UUID, List<InterestFieldItem>> children = selectable.stream()
			.filter(field -> !field.isGroup())
			.sorted(DISPLAY_ORDER)
			.collect(Collectors.groupingBy(BusinessField::getParentFieldId,
				Collectors.mapping(InterestFieldItem::of, Collectors.toList())));
		return selectable.stream()
			.filter(BusinessField::isGroup)
			.sorted(DISPLAY_ORDER)
			.map(group -> InterestFieldGroup.of(group, children.getOrDefault(group.getId(), List.of())))
			.toList();
	}

	/**
	 * 가입에서 받은 관심 분야 코드를 검사해 ID로 바꾼다. 중복 코드는 한 번만 센다. 선택할 수 없는 코드는 없는 코드,
	 * 비활성 코드, 비활성 그룹 아래 세부다. 기술 분야(그룹·세부)가 1개 이상 있어야 한다.
	 * 산업 분야는 정렬 가점에만 쓰여 산업만 고르면 추천 필터에 걸리는 공고가 없기 때문이다.
	 *
	 * @throws BusinessException 422 VALIDATION_ERROR(interestIndustries). 선택할 수 없는 코드가 섞였거나 기술 분야가 없음
	 */
	@Transactional(readOnly = true)
	public List<UUID> requireSelectable(Collection<String> fieldCodes) {
		return require(fieldCodes, selectable().stream());
	}

	/**
	 * 변경용. 이미 고른 코드는 비활성이 됐어도(비활성 그룹 아래 세부 포함) 그대로 둘 수 있고, 새로 고르는 코드만
	 * {@link #requireSelectable(Collection)}과 같은 기준이다(기존 선택 유지·삭제 허용, 신규 선택만 제한).
	 * 기술 분야 1개 이상 규칙에는 그대로 둔 비활성 코드도 센다.
	 *
	 * @param currentFieldIds 이 기업이 지금 고른 코드 ID
	 * @throws BusinessException 422 VALIDATION_ERROR(interestIndustries). 선택할 수 없는 코드가 섞였거나 기술 분야가 없음
	 */
	@Transactional(readOnly = true)
	public List<UUID> requireSelectable(Collection<String> fieldCodes, Collection<UUID> currentFieldIds) {
		return require(fieldCodes,
			Stream.concat(selectable().stream(), businessFields.findAllById(currentFieldIds).stream()));
	}

	private static List<UUID> require(Collection<String> fieldCodes, Stream<BusinessField> allowed) {
		// 지금 고른 코드가 아직 활성이면 두 번 들어온다
		Map<String, BusinessField> byCode = allowed
			.collect(Collectors.toMap(BusinessField::getFieldCode, Function.identity(), (first, second) -> first));
		List<String> distinct = fieldCodes.stream().distinct().toList();
		if (!byCode.keySet().containsAll(distinct)) {
			throw invalid("사용할 수 없는 관심 분야 코드가 있습니다.");
		}
		List<BusinessField> fields = distinct.stream().map(byCode::get).toList();
		if (fields.stream().noneMatch(field -> field.getFieldKind() == BusinessFieldKind.TECH)) {
			throw invalid("기술 분야를 1개 이상 골라야 합니다.");
		}
		return fields.stream().map(BusinessField::getId).toList();
	}

	private static BusinessException invalid(String reason) {
		return new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
			List.of(new FieldErrorDetail(FIELD, reason)));
	}

	private List<BusinessField> selectable() {
		Map<UUID, BusinessField> active = businessFields.findByActiveTrue().stream()
			.collect(Collectors.toMap(BusinessField::getId, Function.identity()));
		return active.values().stream()
			.filter(field -> field.isGroup() || active.containsKey(field.getParentFieldId()))
			.toList();
	}

	/**
	 * @param kind     TECH 기술, INDUSTRY 산업. 세부는 그룹과 구분이 같다(DB 복합 FK)
	 * @param children 이 그룹 아래 선택할 수 있는 세부. 없으면 빈 목록
	 */
	public record InterestFieldGroup(String code, String name, BusinessFieldKind kind, String description,
									 List<InterestFieldItem> children) {

		public InterestFieldGroup {
			children = List.copyOf(children);
		}

		static InterestFieldGroup of(BusinessField group, List<InterestFieldItem> children) {
			return new InterestFieldGroup(group.getFieldCode(), group.getFieldName(), group.getFieldKind(),
				group.getDescription(), children);
		}
	}

	public record InterestFieldItem(String code, String name, String description) {

		static InterestFieldItem of(BusinessField field) {
			return new InterestFieldItem(field.getFieldCode(), field.getFieldName(), field.getDescription());
		}
	}
}
