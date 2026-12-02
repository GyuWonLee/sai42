package a509.sai42.common.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 컨트롤러 파라미터(UUID)에 로그인 사용자 ID를 넣는다.
 * 기업 역할은 JWT로 판단하지 않으므로, 기업 권한은 각 API에서 권한 확인 메서드로 따로 검사한다.
 *
 * <pre>
 * &#64;GetMapping("/users/me")
 * ApiResponse&lt;MeResponse&gt; me(&#64;CurrentUser UUID userId) { ... }
 * </pre>
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface CurrentUser {
}
