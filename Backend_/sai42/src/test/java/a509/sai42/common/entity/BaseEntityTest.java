package a509.sai42.common.entity;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.support.IntegrationTest;

@IntegrationTest
class BaseEntityTest {

	@Autowired
	TestBaseEntityRepository repository;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Test
	void 저장하면_생성_수정_시각이_채워지고_새_엔티티가_아니게_된다() {
		TestBaseEntity entity = new TestBaseEntity("사이42");
		assertThat(entity.isNew()).isTrue();

		TestBaseEntity saved = repository.save(entity);

		// 앱 발급 ID라도 isNew=true이므로 merge가 아닌 persist로 저장되어 같은 인스턴스가 반환된다.
		assertThat(saved).isSameAs(entity);
		assertThat(saved.isNew()).isFalse();
		assertThat(saved.getCreatedAt()).isNotNull();
		assertThat(saved.getUpdatedAt()).isNotNull();
	}

	@Test
	void 수정하면_updated_at이_바뀌고_created_at은_유지된다() throws InterruptedException {
		TestBaseEntity saved = repository.save(new TestBaseEntity("before"));
		Thread.sleep(5);

		transactionTemplate.executeWithoutResult(status -> {
			TestBaseEntity loaded = repository.findById(saved.getId()).orElseThrow();
			assertThat(loaded.isNew()).isFalse();
			loaded.rename("after");
		});

		TestBaseEntity reloaded = repository.findById(saved.getId()).orElseThrow();
		assertThat(reloaded.getCreatedAt()).isEqualTo(saved.getCreatedAt());
		assertThat(reloaded.getUpdatedAt()).isAfter(saved.getUpdatedAt());
	}
}
