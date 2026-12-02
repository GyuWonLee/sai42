package a509.sai42.common.entity;

import java.time.Instant;

import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.domain.Persistable;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import jakarta.persistence.Column;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Transient;

/**
 * created_at만 있는 추가 전용 테이블(감사 로그, 상태 이벤트, 이력 등)의 기반 클래스.
 * updated_at이 있는 테이블은 BaseEntity를 쓴다.
 *
 * PK를 앱이 발급하므로 Persistable로 새 엔티티 여부를 알려 save() 시 불필요한 SELECT(merge)를 막는다.
 * 하위 클래스는 생성자에서 IdGenerator.newId()로 id를 채운다.
 */
@MappedSuperclass
@EntityListeners(AuditingEntityListener.class)
public abstract class CreatedOnlyEntity<ID> implements Persistable<ID> {

	@CreatedDate
	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	@Transient
	private boolean newEntity = true;

	public Instant getCreatedAt() {
		return createdAt;
	}

	@Override
	public boolean isNew() {
		return newEntity;
	}

	@PostPersist
	@PostLoad
	void markNotNew() {
		this.newEntity = false;
	}
}
