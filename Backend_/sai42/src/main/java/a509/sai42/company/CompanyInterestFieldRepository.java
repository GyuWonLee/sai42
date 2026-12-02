package a509.sai42.company;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface CompanyInterestFieldRepository extends JpaRepository<CompanyInterestField, CompanyInterestField.Key> {

	List<CompanyInterestField> findByIdCompanyId(UUID companyId);
}
