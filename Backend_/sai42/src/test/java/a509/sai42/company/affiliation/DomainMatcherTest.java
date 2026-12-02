package a509.sai42.company.affiliation;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import a509.sai42.company.affiliation.DomainMatcher.HomepageOutcome;

class DomainMatcherTest {

	private final DomainMatcher matcher = new DomainMatcher(new AffiliationProperties(Duration.ofSeconds(10), "v1",
		List.of("naver.com", "gmail.com", "hanmail.net"), List.of("aiibook.net", "tistory.com", "naver.com")));

	@Test
	void 국가_도메인이_있어도_등록_도메인을_정확히_구한다() {
		assertThat(matcher.registrableDomain("mail.sai42.co.kr")).hasValue("sai42.co.kr");
		assertThat(matcher.registrableDomain("www.sai42.co.kr/about")).hasValue("sai42.co.kr");
		assertThat(matcher.registrableDomain("https://WWW.Samsung.com/sec")).hasValue("samsung.com");
		assertThat(matcher.registrableDomain("http://shop.sai42.or.kr:8080/main?x=1")).hasValue("sai42.or.kr");
		assertThat(matcher.registrableDomain("sai42.kr")).hasValue("sai42.kr");
	}

	@Test
	void 해석할_수_없는_주소는_빈_값이다() {
		assertThat(matcher.registrableDomain("")).isEmpty();
		assertThat(matcher.registrableDomain("http://192.168.0.1/")).isEmpty();
		assertThat(matcher.registrableDomain("co.kr")).isEmpty();
		assertThat(matcher.registrableDomain("not a url")).isEmpty();
	}

	@Test
	void 무료_메일은_서브도메인까지_판정한다() {
		assertThat(matcher.isFreeEmail("naver.com")).isTrue();
		assertThat(matcher.isFreeEmail("Gmail.com")).isTrue();
		assertThat(matcher.isFreeEmail("sai42.co.kr")).isFalse();
	}

	@Test
	void 홈페이지를_이메일_등록_도메인과_비교하고_공용_플랫폼은_일치로_보지_않는다() {
		assertThat(matcher.check("www.sai42.co.kr", "sai42.co.kr").outcome()).isEqualTo(HomepageOutcome.MATCHED);
		assertThat(matcher.check("https://other.co.kr", "sai42.co.kr").outcome()).isEqualTo(HomepageOutcome.MISMATCHED);
		// 나라장터 조달업체 홈페이지에 쇼핑몰 빌더 주소가 들어 있는 실제 사례(삼성전자 hmpgAdrs)
		assertThat(matcher.check("http://samsung.aiibook.net/b2b/", "aiibook.net").outcome())
			.isEqualTo(HomepageOutcome.PLATFORM);
		assertThat(matcher.check("blog.naver.com/sai42", "naver.com").outcome()).isEqualTo(HomepageOutcome.PLATFORM);
		assertThat(matcher.check(null, "sai42.co.kr").outcome()).isEqualTo(HomepageOutcome.NOT_FOUND);
		assertThat(matcher.check("http://10.0.0.1", "sai42.co.kr").outcome()).isEqualTo(HomepageOutcome.INVALID);
	}
}
