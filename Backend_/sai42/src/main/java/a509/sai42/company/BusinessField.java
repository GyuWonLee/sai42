package a509.sai42.company;

import java.util.UUID;

import a509.sai42.common.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 관심 분야 코드(ERD 059). 그룹+세부 2단계이며 그룹은 parentFieldId가 없다. 기업은 그룹·세부 중 자유롭게 고른다.
 * 코드 데이터는 목록 확정 후 별도 마이그레이션으로 넣는다(테스트는 testmigration 코드).
 */
@Entity
@Table(name = "business_fields")
public class BusinessField extends BaseEntity<UUID> {

	@Id
	private UUID id;

	@Column(name = "field_code", nullable = false)
	private String fieldCode;

	@Column(name = "field_name", nullable = false)
	private String fieldName;

	@Column
	private String description;

	@Column(name = "is_active", nullable = false)
	private boolean active;

	@Column(name = "display_order", nullable = false)
	private int displayOrder;

	@Column(name = "parent_field_id")
	private UUID parentFieldId;

	@Enumerated(EnumType.STRING)
	@Column(name = "field_kind", nullable = false, columnDefinition = "d_business_fields_field_kind")
	private BusinessFieldKind fieldKind;

	protected BusinessField() {
	}

	@Override
	public UUID getId() {
		return id;
	}

	public String getFieldCode() {
		return fieldCode;
	}

	public String getFieldName() {
		return fieldName;
	}

	public String getDescription() {
		return description;
	}

	public boolean isActive() {
		return active;
	}

	public int getDisplayOrder() {
		return displayOrder;
	}

	/**
	 * 세부 항목이 속한 그룹. 그룹이면 null.
	 */
	public UUID getParentFieldId() {
		return parentFieldId;
	}

	public boolean isGroup() {
		return parentFieldId == null;
	}

	public BusinessFieldKind getFieldKind() {
		return fieldKind;
	}
}
