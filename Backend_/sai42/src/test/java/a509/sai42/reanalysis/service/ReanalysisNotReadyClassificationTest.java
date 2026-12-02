package a509.sai42.reanalysis.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.reanalysis.api.ReanalysisNotReadyException;
import a509.sai42.reanalysis.api.ReanalysisNotReadyException.Reason;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.SourceVersions;
import a509.sai42.reanalysis.model.ReanalysisAcceptanceInput;
import a509.sai42.reanalysis.model.ReanalysisAcceptanceInput.Target;
import a509.sai42.reanalysis.repository.ReanalysisAcceptanceRepository;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.PublicationRegressionFixture;

/**
 * 접수 미준비 구분(BE1 2차 의견·BE2, 11-09): 대상 스냅숏 지연은 오류 문장이 아니라
 * {@code V202611091000_03}의 전용 HINT로만 미준비가 된다. 오류 코드는 그대로 {@code STATE_CONFLICT}(details.notReadyReason).
 */
@IntegrationTest
class ReanalysisNotReadyClassificationTest {

	@Autowired ReanalysisAcceptanceService acceptance;
	@Autowired JdbcTemplate jdbc;
	@Autowired TransactionTemplate tx;

	ReanalysisAcceptanceInput input(UUID company, UUID opportunity, SourceVersions versions, long targetNotice, long targetProfile) {
		UUID dispatch = UUID.randomUUID();
		return new ReanalysisAcceptanceInput(dispatch, "BE1", company, DataBasis.COMPANY_SHARED, "COMPANY_PROFILE_CHANGED", "ADDED", null,
			versions, Instant.parse("2026-11-09T01:00:00Z"), "{\"dispatch\":\"" + dispatch + "\"}",
			List.of(new Target(UUID.randomUUID(), company, opportunity, targetNotice, targetProfile)));
	}

	@Test
	void 실제_접수_함수의_스냅숏_지연은_HINT로_프로필과_공고_미확정을_나눈다() {
		var fixture = new PublicationRegressionFixture(jdbc, tx);
		UUID company = fixture.company();
		fixture.profile(company, "COMPANY_SHARED");
		UUID revision = fixture.revision(null);
		UUID opportunity = jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id=?", UUID.class, revision);

		// 설치된 함수에 전용 HINT가 있다
		String definition = jdbc.queryForObject(
			"SELECT pg_get_functiondef(p.oid) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace "
				+ "WHERE p.proname='sp_accept_reanalysis_request' AND n.nspname=current_schema()", String.class);
		assertThat(definition).contains(ReanalysisAcceptanceService.PROFILE_BEHIND_HINT, ReanalysisAcceptanceService.NOTICE_BEHIND_HINT);

		var profileBehind = input(company, opportunity, new SourceVersions(5L, null, null), 1L, 1L);
		assertThatThrownBy(() -> acceptance.accept(profileBehind)).isInstanceOfSatisfying(ReanalysisNotReadyException.class, ex -> {
			assertThat(ex.reason()).isEqualTo(Reason.PROFILE_NOT_FINALIZED);
			assertThat(ex.getErrorCode()).isEqualTo(CommonErrorCode.STATE_CONFLICT);
			assertThat(ex.getDetails()).containsEntry("notReadyReason", "PROFILE_NOT_FINALIZED");
		});
		var noticeBehind = input(company, opportunity, new SourceVersions(null, revision, 9L), 1L, 1L);
		assertThatThrownBy(() -> acceptance.accept(noticeBehind)).isInstanceOfSatisfying(ReanalysisNotReadyException.class,
			ex -> assertThat(ex.reason()).isEqualTo(Reason.NOTICE_NOT_FINALIZED));
		// 둘 다 낡았으면 프로필을 먼저 본다
		var both = input(company, opportunity, new SourceVersions(5L, revision, 9L), 1L, 1L);
		assertThatThrownBy(() -> acceptance.accept(both)).isInstanceOfSatisfying(ReanalysisNotReadyException.class,
			ex -> assertThat(ex.reason()).isEqualTo(Reason.PROFILE_NOT_FINALIZED));
	}

	@Test
	void 오류_문장이_달라도_HINT가_같으면_미준비이고_HINT_없는_23514는_정합성_불일치다() {
		ReanalysisAcceptanceRepository repository = mock(ReanalysisAcceptanceRepository.class);
		ApplicationContextGateway contexts = mock(ApplicationContextGateway.class);
		when(contexts.prepare()).thenReturn(new ApplicationContextGateway.Context("{}", "task-fit-v1"));
		var service = new ReanalysisAcceptanceService(contexts, repository,
			mock(a509.sai42.company.api.MembershipQueryService.class));
		var any = new ReanalysisAcceptanceInput(null, null, UUID.randomUUID(), DataBasis.COMPANY_SHARED, "ON_DEMAND_REQUESTED", "ADDED",
			null, new SourceVersions(null, null, null), Instant.EPOCH, null, List.of());

		raise(repository, "완전히 다른 문장", "BE3_TARGET_NOTICE_BEHIND");
		assertThatThrownBy(() -> service.accept(any)).isInstanceOfSatisfying(ReanalysisNotReadyException.class,
			ex -> assertThat(ex.reason()).isEqualTo(Reason.NOTICE_NOT_FINALIZED));
		raise(repository, "Expanded target snapshot is older than the triggering source version", null);
		assertThatThrownBy(() -> service.accept(any)).isNotInstanceOf(ReanalysisNotReadyException.class)
			.isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getErrorCode()).isEqualTo(CommonErrorCode.STATE_CONFLICT));
		raise(repository, "다른 검사", "SOMETHING_ELSE");
		assertThatThrownBy(() -> service.accept(any)).isNotInstanceOf(ReanalysisNotReadyException.class)
			.isInstanceOf(BusinessException.class);
	}

	/** 실제 PostgreSQL 드라이버 예외(PSQLException → Spring DataAccessException)를 만든다. */
	private void raise(ReanalysisAcceptanceRepository repository, String message, String hint) {
		String using = "ERRCODE='23514'" + (hint == null ? "" : ", HINT='" + hint + "'");
		// when(...)으로 다시 스텁하면 앞 응답(예외)이 실행되므로 doAnswer를 쓴다
		org.mockito.Mockito.doAnswer(call -> {
			jdbc.execute("DO $$ BEGIN RAISE EXCEPTION '" + message + "' USING " + using + "; END $$");
			return null;
		}).when(repository).accept(any(), any(), any());
	}
}
