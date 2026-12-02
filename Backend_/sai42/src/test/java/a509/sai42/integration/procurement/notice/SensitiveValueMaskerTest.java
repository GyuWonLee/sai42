package a509.sai42.integration.procurement.notice;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;

import org.junit.jupiter.api.Test;

class SensitiveValueMaskerTest {

	private static final String SECRET = "Ab+cd/ef==";
	private final SensitiveValueMasker masker = new SensitiveValueMasker(SECRET);

	@Test
	void 키_원문과_URL_인코딩_형태를_가린다() {
		assertThat(masker.mask("key=" + SECRET)).isEqualTo("key=****");
		assertThat(masker.mask("x Ab%2Bcd%2Fef%3D%3D y")).isEqualTo("x **** y");
	}

	@Test
	void 키를_모르더라도_serviceKey_쿼리_파라미터_값은_가린다() {
		SensitiveValueMasker unknownKeyMasker = new SensitiveValueMasker("");

		assertThat(unknownKeyMasker.mask("GET /op?serviceKey=other-value&pageNo=1"))
				.isEqualTo("GET /op?serviceKey=****&pageNo=1");
		assertThat(unknownKeyMasker.mask("ServiceKey=abc service_key=def"))
				.isEqualTo("ServiceKey=**** service_key=****");
	}

	@Test
	void null과_빈_문자열은_그대로_둔다() {
		assertThat(masker.mask(null)).isNull();
		assertThat(masker.mask("")).isEmpty();
	}

	@Test
	void 예외_원인_체인의_메시지를_모두_가리고_스택_프레임은_유지한다() {
		IllegalStateException inner = new IllegalStateException("inner " + SECRET);
		RuntimeException outer = new RuntimeException("outer serviceKey=" + SECRET + "&x=1", inner);

		Throwable masked = masker.maskCauseChain(outer);

		assertThat(masked).isInstanceOf(SensitiveValueMasker.MaskedCause.class)
				.hasMessage("java.lang.RuntimeException: outer serviceKey=****&x=1");
		assertThat(masked.getCause()).hasMessage("java.lang.IllegalStateException: inner ****");
		assertThat(masked.getStackTrace()).isEqualTo(outer.getStackTrace());

		StringWriter writer = new StringWriter();
		masked.printStackTrace(new PrintWriter(writer));
		assertThat(writer.toString()).doesNotContain(SECRET);
	}

	@Test
	void 순환하는_원인_체인에서도_멈춘다() {
		RuntimeException a = new RuntimeException("a");
		RuntimeException b = new RuntimeException("b", a);
		a.initCause(b);

		Throwable masked = masker.maskCauseChain(a);

		assertThat(masked.getCause()).isNotNull();
		assertThat(masked.getCause().getCause()).isNull();
	}
}
