package a509.sai42.common.entity;

import java.time.Instant;

import org.springframework.data.annotation.LastModifiedDate;

import jakarta.persistence.Column;
import jakarta.persistence.MappedSuperclass;

/**
 * created_at·updated_at이 모두 있는 수정 가능 테이블의 기반 클래스.
 * DB의 tg_touch_updated_at 트리거도 updated_at을 갱신하므로, 트리거가 없는 테이블에서도 같은 값이 남는다.
 */
@MappedSuperclass
public abstract class BaseEntity<ID> extends CreatedOnlyEntity<ID> {

	@LastModifiedDate
	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	public Instant getUpdatedAt() {
		return updatedAt;
	}
}
