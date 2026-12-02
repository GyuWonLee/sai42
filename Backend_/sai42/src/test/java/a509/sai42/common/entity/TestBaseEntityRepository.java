package a509.sai42.common.entity;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

interface TestBaseEntityRepository extends JpaRepository<TestBaseEntity, UUID> {
}
