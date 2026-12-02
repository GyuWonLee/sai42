package a509.sai42.common.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;

/**
 * Swagger UI. local·dev에서만 켜지고 prod는 springdoc 설정으로 경로 자체를 끈다.
 * Authorize 버튼에 access JWT를 넣거나, local에서는 X-Dev-User-Id 헤더로 임시 인증한다.
 */
@Configuration(proxyBeanMethods = false)
public class OpenApiConfig {

	private static final String BEARER = "bearerAuth";
	private static final String DEV_USER = "devUserId";

	@Bean
	OpenAPI sai42OpenApi() {
		return new OpenAPI()
			.info(new Info()
				.title("사이42 백엔드 API")
				.description("공통 응답 형식과 오류 코드는 API 명세서 3장을 따른다.")
				.version("v1"))
			.components(new Components()
				.addSecuritySchemes(BEARER, new SecurityScheme()
					.type(SecurityScheme.Type.HTTP)
					.scheme("bearer")
					.bearerFormat("JWT"))
				.addSecuritySchemes(DEV_USER, new SecurityScheme()
					.type(SecurityScheme.Type.APIKEY)
					.in(SecurityScheme.In.HEADER)
					.name("X-Dev-User-Id")
					.description("local·test 프로필 전용 임시 인증(사용자 UUID)")))
			.addSecurityItem(new SecurityRequirement().addList(BEARER))
			.addSecurityItem(new SecurityRequirement().addList(DEV_USER));
	}
}
