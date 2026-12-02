package a509.sai42.notice.attachment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 실제 앱 컨텍스트의 트랜잭션 관리자(자동 구성)에서 첨부 저장이 쓰는 전파 방식이 동작하는지 확인한다.
 * 전파 방식만 보는 검사라 UPLOAD_PENDING이 필요 없는 002 행으로 확인한다(007 예약·정리 경합은 {@code NoticeAttachmentStorageTest}).
 */
@IntegrationTest
class NoticeAttachmentAppTransactionManagerTest {

	@Autowired
	PlatformTransactionManager transactionManager;

	@Autowired
	JdbcTemplate jdbcTemplate;

	private final List<UUID> created = new ArrayList<>();

	@AfterEach
	void cleanUp() {
		created.forEach(id -> jdbcTemplate.update("DELETE FROM opportunity WHERE id = ?", id));
	}

	@Test
	void 앱의_트랜잭션_관리자는_JPA_관리자이고_NESTED를_허용하지_않는다() {
		// 첨부 저장은 NESTED를 쓰지 않는다. 이 설정이 바뀌면 트랜잭션 경계 설계를 다시 검토한다.
		assertThat(transactionManager).isInstanceOf(JpaTransactionManager.class);
		assertThat(((AbstractPlatformTransactionManager) transactionManager).isNestedTransactionAllowed()).isFalse();
	}

	@Test
	void 트랜잭션_밖_기본_전파는_새_트랜잭션으로_커밋하고_롤백_전용이면_전체를_되돌린다() {
		TransactionTemplate required = TransactionBoundaries.required(new TransactionTemplate(transactionManager));
		UUID committed = UUID.randomUUID();
		UUID rolledBack = UUID.randomUUID();

		required.executeWithoutResult(status -> insertOpportunity(committed));
		required.executeWithoutResult(status -> {
			insertOpportunity(rolledBack);
			status.setRollbackOnly();
		});

		assertThat(exists(committed)).isTrue();
		assertThat(exists(rolledBack)).isFalse();
	}

	@Test
	void REQUIRES_NEW는_바깥이_롤백돼도_커밋된다() {
		TransactionTemplate outer = new TransactionTemplate(transactionManager);
		TransactionTemplate requiresNew = TransactionBoundaries.requiresNew(outer);
		UUID outerRow = UUID.randomUUID();
		UUID ownRow = UUID.randomUUID();

		outer.executeWithoutResult(status -> {
			insertOpportunity(outerRow);
			requiresNew.executeWithoutResult(inner -> insertOpportunity(ownRow));
			status.setRollbackOnly();
		});

		assertThat(exists(ownRow)).isTrue();
		assertThat(exists(outerRow)).isFalse();
	}

	private void insertOpportunity(UUID id) {
		created.add(id);
		jdbcTemplate.update("""
				INSERT INTO opportunity (id, source_system, first_seen_at, last_seen_at, record_status, opportunity_kind,
				                         unit_type, source_record_key, source_unit_key)
				VALUES (?, 'G2B', now(), now(), 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
				""", id, id.toString());
	}

	private boolean exists(UUID id) {
		Integer count = jdbcTemplate.queryForObject("SELECT count(*) FROM opportunity WHERE id = ?", Integer.class, id);
		return count != null && count == 1;
	}
}
