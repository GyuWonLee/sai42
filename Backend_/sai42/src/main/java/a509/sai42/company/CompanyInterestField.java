package a509.sai42.company;

import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;

import a509.sai42.common.entity.CreatedOnlyEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

/**
 * 기업 관심 분야(ERD 058). 기업과 관심 분야 코드의 연결이며 변경은 목록 전체를 지우고 같은 변경자·시각으로 다시 넣는다.
 * 그래서 어느 행이든 selectedBy·selectedAt이 마지막 변경자·시각이다(관심 분야를 빼기만 해도 기록이 남는다).
 */
@Entity
@Table(name = "company_interest_fields")
public class CompanyInterestField extends CreatedOnlyEntity<CompanyInterestField.Key> {

	@EmbeddedId
	private Key id;

	@Column(name = "selected_at", nullable = false)
	private Instant selectedAt;

	@Column(name = "selected_by_user_id", nullable = false)
	private UUID selectedByUserId;

	protected CompanyInterestField() {
	}

	public CompanyInterestField(UUID companyId, UUID businessFieldId, UUID selectedByUserId, Instant selectedAt) {
		this.id = new Key(companyId, businessFieldId);
		this.selectedByUserId = selectedByUserId;
		this.selectedAt = selectedAt;
	}

	@Override
	public Key getId() {
		return id;
	}

	public Instant getSelectedAt() {
		return selectedAt;
	}

	public UUID getSelectedByUserId() {
		return selectedByUserId;
	}

	@Embeddable
	public record Key(
		@Column(name = "company_id", nullable = false) UUID companyId,
		@Column(name = "business_field_id", nullable = false) UUID businessFieldId) implements Serializable {
	}
}
