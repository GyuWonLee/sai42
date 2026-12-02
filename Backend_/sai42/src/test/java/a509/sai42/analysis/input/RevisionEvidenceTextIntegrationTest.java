package a509.sai42.analysis.input;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.PublicationRegressionFixture;

/**
 * 실제 BE1 {@code findRevisionEvidence}(backend `05b23c27`, V202611081900_01)로 BE3 고정 본문 검증을 확인한다.
 * 해시 입력이 있는 회원 입력 근거는 통과, 해시 입력이 없는 옛 근거는 검증 불가로 빠지고, PUBLIC_ONLY에서는 회원 근거가 범위 밖이다.
 */
@IntegrationTest
class RevisionEvidenceTextIntegrationTest {

	@Autowired CompanyAnalysisInputAssembler assembler;
	@Autowired JdbcTemplate jdbc;
	@Autowired TransactionTemplate tx;

	static String sha256(String text) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
	}

	UUID memberEvidence(UUID company, UUID profile, UUID user, String canonicalText, String hash) {
		UUID supplement = UUID.randomUUID(), evidence = UUID.randomUUID(), link = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO user_supplements(id,company_id,author_user_id,field_code,value_json,scope_json,supplement_type,verification_status,
			    submitted_at,item_id,item_version,item_status)
			VALUES(?,?,?,'annualRevenue','{"amount":100000000,"currency":"KRW"}','{"fiscalYear":2025}','DIRECT_INPUT','UNVERIFIED',now(),?,1,'ACTIVE')""",
			supplement, company, user, UUID.randomUUID());
		jdbc.update("""
			INSERT INTO company_evidence(id,company_id,user_supplement_id,evidence_type,title,structured_value_json,verification_status,
			    content_hash,availability_status)
			VALUES(?,?,?,'OTHER','USER_SUPPLEMENT annualRevenue',
			    '{"field":"annualRevenue","scope":{"fiscalYear":2025},"value":{"amount":100000000,"currency":"KRW"}}','UNVERIFIED',?,'AVAILABLE')""",
			evidence, company, supplement, hash);
		jdbc.update("""
			INSERT INTO company_profile_revision_evidence(id,company_profile_revision_id,company_evidence_id,evidence_role,included_reason,
			    evidence_hash,canonical_text) VALUES(?,?,?,'GENERAL','TEST',?,?)""", link, profile, evidence, hash, canonicalText);
		return link;
	}

	@Test
	void 실제_BE1_근거_본문을_받아_해시를_확인하고_검증_불가와_범위_밖을_뺀다() throws Exception {
		var fixture = new PublicationRegressionFixture(jdbc, tx);
		UUID company = fixture.company();
		UUID profile = fixture.profile(company, "COMPANY_SHARED");
		UUID user = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
			VALUES(?,?,'example.test','Fixture','not-a-password','USER','ACTIVE',now())""", user, user + "@example.test");
		String text = "annualRevenue\n{\"fiscalYear\": 2025}\n{\"amount\": 100000000, \"currency\": \"KRW\"}";
		UUID verified = memberEvidence(company, profile, user, text, sha256(text));
		// 11-08 이전 옛 근거: 해시 입력을 되찾지 못해 canonical_text가 없다
		UUID legacy = memberEvidence(company, profile, user, null, "f".repeat(64));

		var texts = assembler.evidenceTexts(company, DataBasis.COMPANY_SHARED, profile, Set.of(verified, legacy));
		assertThat(texts).containsOnlyKeys(verified);
		var content = texts.get(verified).content();
		assertThat(content.field()).isEqualTo("annualRevenue");
		assertThat(content.canonicalText()).isEqualTo(text);
		assertThat(content.source().kind()).isEqualTo(FixedRevisionEvidence.Kind.MEMBER_INPUT);
		assertThat(content.source().itemId()).isNotNull();

		// PUBLIC_ONLY에서는 회원 근거가 범위 밖(NOT_FOUND)이라 고정 본문이 없다
		assertThat(assembler.evidenceTexts(company, DataBasis.PUBLIC_ONLY, profile, Set.of(verified))).isEmpty();
	}
}
