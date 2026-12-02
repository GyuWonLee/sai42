package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * 복구 설정을 환경변수 이름 그대로(application.yml과 같은 키) 넣어 기동을 확인한다(AI 11-12 확인 요청 2번).
 * 일부만 넣으면 기동 실패, 모두 비우면(운영 기본) 정상 기동·복구 없음, 모두 넣으면 그 버전만 고정 추출 버전.
 */
class StructuringRecoveryBindingTest {

	@Configuration(proxyBeanMethods = false)
	@EnableConfigurationProperties(StructuringRecovery.class)
	static class Config {
	}

	private static final String P = "sai42.notice.structuring.recovery.";
	private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Config.class);
	private final String rev = "01a1aa5a-d809-7121-ad4f-6a575adef48d";

	@Test
	void 값을_모두_비우면_정상_기동하고_복구_대상이_없다() {
		// application.yml처럼 키는 있고 값이 빈 상태
		runner.withPropertyValues(P + "revision-id=", P + "profile=", P + "schema-version=", P + "segmentation-version=",
				P + "stage1-prompt-version=", P + "stage2-prompt-version=", P + "schema-major=")
			.run(context -> {
				assertThat(context).hasNotFailed();
				StructuringRecovery recovery = context.getBean(StructuringRecovery.class);
				assertThat(recovery.revisionId()).isNull();
				assertThat(recovery.pinnedFor(UUID.fromString(rev))).isEmpty();
			});
		runner.run(context -> assertThat(context).hasNotFailed());
	}

	@Test
	void 값을_모두_넣으면_그_버전만_고정_추출_버전이다() {
		runner.withPropertyValues(P + "revision-id=" + rev, P + "profile=v4.3", P + "schema-version=notice-structure-0.1",
				P + "segmentation-version=seg-v2", P + "stage1-prompt-version=v4.3-s1-b8f2f9bc2ff7",
				P + "stage2-prompt-version=v4.3-s2-337526b1707d", P + "schema-major=2")
			.run(context -> {
				assertThat(context).hasNotFailed();
				StructuringRecovery recovery = context.getBean(StructuringRecovery.class);
				assertThat(recovery.pinnedFor(UUID.fromString(rev))).hasValueSatisfying(e -> {
					assertThat(e.profile()).isEqualTo("v4.3");
					assertThat(e.schemaMajor()).isEqualTo(2);
					assertThat(e.stage2PromptVersion()).isEqualTo("v4.3-s2-337526b1707d");
				});
				assertThat(recovery.pinnedFor(UUID.randomUUID())).isEmpty();
			});
	}

	@Test
	void 일부만_넣으면_기동에_실패한다() {
		// 버전 하나 누락
		runner.withPropertyValues(P + "revision-id=" + rev, P + "profile=v4.3", P + "schema-version=notice-structure-0.1",
				P + "segmentation-version=seg-v2", P + "stage1-prompt-version=v4.3-s1-b8f2f9bc2ff7", P + "schema-major=2")
			.run(context -> assertThat(context).hasFailed());
		// major 누락
		runner.withPropertyValues(P + "revision-id=" + rev, P + "profile=v4.3", P + "schema-version=notice-structure-0.1",
				P + "segmentation-version=seg-v2", P + "stage1-prompt-version=a", P + "stage2-prompt-version=b")
			.run(context -> assertThat(context).hasFailed());
		// 지원하지 않는 major
		runner.withPropertyValues(P + "revision-id=" + rev, P + "profile=v4.3", P + "schema-version=notice-structure-0.1",
				P + "segmentation-version=seg-v2", P + "stage1-prompt-version=a", P + "stage2-prompt-version=b", P + "schema-major=9")
			.run(context -> assertThat(context).hasFailed());
		// 대상 id 형식 오류
		runner.withPropertyValues(P + "revision-id=not-a-uuid").run(context -> assertThat(context).hasFailed());
	}
}
