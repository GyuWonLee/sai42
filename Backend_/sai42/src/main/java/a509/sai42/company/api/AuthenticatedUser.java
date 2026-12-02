package a509.sai42.company.api;

import java.util.Objects;
import java.util.UUID;

/**
 * ACTIVE 계정으로 확인된 사용자.
 */
public record AuthenticatedUser(UUID userId, ServiceRole serviceRole) {

	public AuthenticatedUser {
		Objects.requireNonNull(userId, "userId");
		Objects.requireNonNull(serviceRole, "serviceRole");
	}
}
