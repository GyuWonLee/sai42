package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * BE2 SQL이 의존하는 공통·BE1 객체보다 뒤에 적용되고, BE2 이후에 추가된 공통·BE1 SQL도 순서대로 이어서 적용되어야 한다.
 *
 * <p>고정된 최신 버전에 의존하지 않도록 기준선은 첫 BE2 파일 이전의 공통·BE1 파일로 계산한다.
 * 이미 배포 DB에 적용된 최신 버전보다 새 파일을 뒤에 두는 규칙은 병합 시점에 확인한다.
 */
class Be2MigrationOrderTest {

	private static final String BE2_SUFFIX = ".02";

	@Test
	void 빈_DB와_공통_기준선이_먼저_적용된_DB_모두_순서대로_적용된다() {
		try (var postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))) {
			postgres.start();
			Flyway fresh = configure(postgres, "fresh_install").load();
			List<MigrationVersion> versions = Arrays.stream(fresh.info().all())
				.map(MigrationInfo::getVersion)
				.toList();

			// 담당 구분 접미사(_00 공통, _01 BE1, _02 BE2, _03 BE3, _04 C 대화)로 BE2 파일을 가르므로 접미사 규칙을 먼저 확인한다.
			assertThat(versions).doesNotHaveDuplicates()
				.allMatch(version -> version.getVersion().matches("\\d{12}\\.0[0-4]"));
			List<MigrationVersion> be2Versions = versions.stream()
				.filter(version -> version.getVersion().endsWith(BE2_SUFFIX))
				.toList();
			assertThat(be2Versions).isNotEmpty();
			MigrationVersion firstBe2Version = be2Versions.getFirst();
			List<MigrationVersion> baselineVersions = versions.stream()
				.filter(version -> version.compareTo(firstBe2Version) < 0)
				.toList();
			// BE2가 쓰는 공통 DOMAIN·함수와 BE1 테이블이 기준선에 있어야 한다.
			assertThat(baselineVersions).isNotEmpty();

			// 순서대로 처음부터 적용해야 BE2가 뒤 파일의 객체를 먼저 참조하거나 뒤 파일이 BE2와 충돌하는 경우를 잡는다.
			fresh.migrate();
			assertThat(fresh.validateWithResult().validationSuccessful).isTrue();

			Flyway baseline = configure(postgres, "baseline_first").target(baselineVersions.getLast()).load();
			baseline.migrate();
			// 별도 스키마 생성 기록은 버전이 없는 Flyway 내부 기록이므로 제외한다.
			assertThat(Arrays.stream(baseline.info().applied())
				.filter(migration -> migration.getVersion() != null).count()).isEqualTo(baselineVersions.size());

			Flyway upgrade = configure(postgres, "baseline_first").load();
			assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(versions.size() - baselineVersions.size());
			assertThat(upgrade.validateWithResult().validationSuccessful).isTrue();
			assertThat(upgrade.info().pending()).isEmpty();
			assertThat(upgrade.info().applied()).hasSize(fresh.info().applied().length);
			assertThat(upgrade.migrate().migrationsExecuted).isZero();
		}
	}

	private org.flywaydb.core.api.configuration.FluentConfiguration configure(
		PostgreSQLContainer postgres, String schema) {
		return Flyway.configure()
			.dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
			.locations("classpath:db/migration")
			.defaultSchema(schema)
			.schemas(schema)
			.outOfOrder(false);
	}
}
