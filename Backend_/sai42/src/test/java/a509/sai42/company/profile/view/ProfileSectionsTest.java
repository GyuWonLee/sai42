package a509.sai42.company.profile.view;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.sync.ProfileSource;

class ProfileSectionsTest {

	// 섹션에 넣지 않는 키: 사업자번호는 응답 최상위, 관심 분야는 /interests API
	private static final Set<String> EXCLUDED = Set.of(ProfileFields.BUSINESS_REGISTRATION_NO,
		ProfileFields.INTEREST_INDUSTRIES);

	@Test
	void 항목_사전의_모든_키는_한_섹션에만_있거나_제외_목록에_있다() throws IllegalAccessException {
		List<String> sectioned = Stream.of(ProfileSections.values()).flatMap(section -> section.fields().stream())
			.toList();
		assertThat(sectioned).doesNotHaveDuplicates();

		for (Field constant : ProfileFields.class.getFields()) {
			if (!Modifier.isStatic(constant.getModifiers()) || "VERSION".equals(constant.getName())) {
				continue;
			}
			String key = (String)constant.get(null);
			assertThat(sectioned.contains(key) || EXCLUDED.contains(key)).as(key).isTrue();
		}
		assertThat(sectioned).containsAll(ProfileSections.MEMBER_ONLY);
	}

	// 섹션 수집 상태 이름은 확정의 출처·도메인 이름(출처_도메인)과 같아야 응답에서 빠지지 않는다
	@Test
	void 섹션_수집_상태_이름은_모두_실제_출처_도메인이다() {
		List<String> coverageNames = Stream.of(ProfileSource.values())
			.flatMap(source -> source.domains().stream().map(domain -> source.name() + "_" + domain))
			.toList();

		for (ProfileSections section : ProfileSections.values()) {
			assertThat(coverageNames).as(section.name()).containsAll(section.sources());
		}
	}
}
