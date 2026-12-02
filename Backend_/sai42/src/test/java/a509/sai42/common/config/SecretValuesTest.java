package a509.sai42.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 비밀값 기동 검사: 짧은 값과 .env.example의 공개된 예시 값을 거절한다.
 */
class SecretValuesTest {

	@Test
	void 없거나_32바이트보다_짧으면_거절한다() {
		assertThatThrownBy(() -> SecretValues.require(null, "JWT_SECRET")).hasMessageContaining("JWT_SECRET");
		assertThatThrownBy(() -> SecretValues.require("short", "JWT_SECRET")).hasMessageContaining("32바이트");
	}

	@Test
	void 예시_값은_길이가_충분해도_거절하고_오류에_값을_넣지_않는다() {
		String example = "Your_JWT_Secret_At_Least_32_Bytes";

		assertThatThrownBy(() -> SecretValues.require(example, "JWT_SECRET"))
			.hasMessageContaining("예시 값")
			.message().doesNotContain(example);
	}

	@Test
	void 직접_만든_무작위_값은_통과한다() {
		SecretValues.require("q3v8Jk2mZ0pL7sXwR4tY9uB6nC1dF5gH8jK2lM4nP6r=", "JWT_SECRET");
	}

	@Test
	void env_example의_비밀값_예시는_모두_기동_검사에서_거절된다() throws IOException {
		List<String> secrets = Files.readAllLines(Path.of(".env.example"), StandardCharsets.UTF_8).stream()
			.map(String::strip)
			.filter(line -> line.matches("^[A-Z_]+_SECRET=.*"))
			.toList();

		assertThat(secrets).isNotEmpty();
		for (String line : secrets) {
			String name = line.substring(0, line.indexOf('='));
			String value = line.substring(line.indexOf('=') + 1);
			assertThatThrownBy(() -> SecretValues.require(value, name)).as(name).isInstanceOf(IllegalStateException.class);
		}
	}
}
