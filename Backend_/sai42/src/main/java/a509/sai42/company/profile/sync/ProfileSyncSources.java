package a509.sai42.company.profile.sync;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import a509.sai42.collection.SourceCollector;

/**
 * 지금 수집할 수 있는 출처·도메인. 수집기(SourceCollector)가 등록된 도메인만 켜진 것으로 본다.
 * 수집기가 없는 도메인에 작업을 만들면 작업자가 바로 실패 처리하므로 등록하지 않는다.
 */
@Component
public class ProfileSyncSources {

	private final Set<String> collectable;

	public ProfileSyncSources(List<SourceCollector> collectors) {
		this.collectable = collectors.stream()
			.map(collector -> key(collector.sourceSystem(), collector.domainCode()))
			.collect(Collectors.toUnmodifiableSet());
	}

	/**
	 * 출처의 도메인 중 수집기가 있는 것. 비어 있으면 이 출처는 건너뛴다.
	 */
	public List<String> enabledDomains(ProfileSource source) {
		return source.domains().stream()
			.filter(domain -> collectable.contains(key(source.name(), domain)))
			.toList();
	}

	private static String key(String sourceSystem, String domainCode) {
		return sourceSystem + "/" + domainCode;
	}
}
