package a509.sai42.common.entity;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "test_base_entity")
class TestBaseEntity extends BaseEntity<UUID> {

	@Id
	private UUID id;

	@Column(nullable = false)
	private String name;

	// DOMAIN 컬럼은 columnDefinition에 DOMAIN 이름을 적어야 ddl-auto=validate를 통과한다.
	@Enumerated(EnumType.STRING)
	@Column(nullable = false, columnDefinition = "d_call_status")
	private DomainStatus status = DomainStatus.IN_PROGRESS;

	protected TestBaseEntity() {
	}

	TestBaseEntity(String name) {
		this.id = IdGenerator.newId();
		this.name = name;
	}

	@Override
	public UUID getId() {
		return id;
	}

	void rename(String name) {
		this.name = name;
	}

	enum DomainStatus {
		IN_PROGRESS
	}
}
