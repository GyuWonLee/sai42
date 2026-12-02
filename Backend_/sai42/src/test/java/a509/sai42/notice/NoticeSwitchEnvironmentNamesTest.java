package a509.sai42.notice;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * 운영에서 켜는 BE2 스위치가 정해진 환경변수 이름(application.yml)으로 연결되는지 확인한다. 기본값은 모두 꺼짐(READY 발송만 켜짐).
 */
class NoticeSwitchEnvironmentNamesTest {

	private static final Map<String, String> SWITCHES = Map.ofEntries(
		Map.entry("NOTICE_COLLECTION_ENABLED", "integration.procurement.bid-notice.collection.enabled"),
		Map.entry("NOTICE_FINALIZATION_ENABLED", "sai42.notice.finalization.enabled"),
		Map.entry("NOTICE_RECHECK_ENABLED", "sai42.notice.recheck.enabled"),
		Map.entry("NOTICE_APPLICATION_UNIT_BACKFILL_ENABLED", "sai42.notice.application-unit-backfill.enabled"),
		Map.entry("NOTICE_CLASSIFICATION_BACKFILL_ENABLED", "sai42.notice.classification-backfill.enabled"),
		Map.entry("NOTICE_RESTRICTION_BACKFILL_ENABLED", "sai42.notice.restriction-backfill.enabled"),
		Map.entry("NOTICE_CANCELLATION_ENABLED", "sai42.notice.cancellation.enabled"),
		Map.entry("NOTICE_REVIEW_ENABLED", "sai42.notice.review.enabled"),
		Map.entry("NOTICE_ATTACHMENT_ENABLED", "sai42.notice.attachment.enabled"),
		Map.entry("NOTICE_QUALITY_BLOCK_RECOMMENDATIONS_ENABLED", "sai42.notice.quality.block-recommendations-enabled"),
		Map.entry("NOTICE_PRE_ORDER_COLLECTION_ENABLED", "sai42.notice.pre-order.collection.enabled"),
		Map.entry("NOTICE_PRE_ORDER_ATTACHMENT_ENABLED", "sai42.notice.pre-order.attachment.enabled"));

	@Test
	void 스위치는_기본_꺼짐이고_정해진_환경변수로_켠다() throws IOException {
		StandardEnvironment defaults = environment(Map.of());
		SWITCHES.values().forEach(key -> assertThat(defaults.getProperty(key, Boolean.class)).as(key).isFalse());
		assertThat(defaults.getProperty("sai42.notice.outbox.ready-dispatch-enabled", Boolean.class)).isTrue();
		assertThat(defaults.getProperty("sai42.notice.pre-order.collection.cron")).isEqualTo("0 0 4 * * *");

		Map<String, Object> on = new java.util.HashMap<>();
		SWITCHES.keySet().forEach(name -> on.put(name, "true"));
		on.put("NOTICE_READY_DISPATCH_ENABLED", "false");
		StandardEnvironment enabled = environment(on);
		SWITCHES.forEach((name, key) -> assertThat(enabled.getProperty(key, Boolean.class)).as(name + " → " + key).isTrue());
		assertThat(enabled.getProperty("sai42.notice.outbox.ready-dispatch-enabled", Boolean.class)).isFalse();
	}

	private static StandardEnvironment environment(Map<String, Object> variables) throws IOException {
		StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
		environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
		environment.getPropertySources().addFirst(new MapPropertySource("env", variables));
		new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
			.forEach(environment.getPropertySources()::addLast);
		return environment;
	}
}
