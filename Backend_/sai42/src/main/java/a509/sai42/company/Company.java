package a509.sai42.company;

import java.time.Instant;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import a509.sai42.common.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * 기업(ERD 042). 사업자등록번호(숫자 10자리)마다 하나다.
 * 같은 번호로 동시에 가입하는 경합은 CompanyRepository.insertIfAbsent로 처리하므로 새 기업은 그 경로로 만든다.
 */
@Entity
@Table(name = "companies")
public class Company extends BaseEntity<UUID> {

	@Id
	private UUID id;

	@Column(name = "business_registration_no", nullable = false, updatable = false)
	private String businessRegistrationNo;

	@Column(name = "company_name_cache")
	private String companyNameCache;

	@Enumerated(EnumType.STRING)
	@Column(name = "company_status", nullable = false, columnDefinition = "d_companies_company_status")
	private CompanyStatus companyStatus;

	@Column(name = "verified_at")
	private Instant verifiedAt;

	// 출처 위치 배열(JSON 원문)
	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "cache_source_refs_json")
	private String cacheSourceRefsJson;

	@Column(name = "cache_updated_at")
	private Instant cacheUpdatedAt;

	// 공공 자료 기준 시각(기업 정리 때 CompanyAbandonmentRepository가 쓴다). 엔티티는 읽기만 한다
	@Column(name = "public_data_reset_at", insertable = false, updatable = false)
	private Instant publicDataResetAt;

	@Version
	@Column(nullable = false)
	private long version;

	protected Company() {
	}

	/**
	 * 국세청 계속사업자 확인을 통과해 가입 중 확인된 기업 상태를 기록한다.
	 */
	public void markVerified(Instant verifiedAt) {
		this.companyStatus = CompanyStatus.ACTIVE;
		this.verifiedAt = verifiedAt;
	}

	/**
	 * 정리가 끝난 기업에 처음 가입하는 기업처럼 다시 연결한다. 기업명 캐시를 이번 확인의 정식 이름으로 바꾸고 확인 시각을
	 * 새로 남긴다(옛 이름·옛 확인 시각이 운영자 화면·알림·외부 검색어에 남지 않게).
	 */
	public void restart(String companyNameCache, Instant verifiedAt) {
		this.companyNameCache = companyNameCache;
		markVerified(verifiedAt);
	}

	@Override
	public UUID getId() {
		return id;
	}

	public String getBusinessRegistrationNo() {
		return businessRegistrationNo;
	}

	public String getCompanyNameCache() {
		return companyNameCache;
	}

	public CompanyStatus getCompanyStatus() {
		return companyStatus;
	}

	public Instant getVerifiedAt() {
		return verifiedAt;
	}

	/** 정리가 끝난 기업이면 정리 시각, 아니면 null. 이 시각 전 기록은 지금 연결된 사람에게 보이지 않는다. */
	public Instant getPublicDataResetAt() {
		return publicDataResetAt;
	}

	public long getVersion() {
		return version;
	}
}
