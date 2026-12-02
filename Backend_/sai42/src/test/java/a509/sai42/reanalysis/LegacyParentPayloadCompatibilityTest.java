package a509.sai42.reanalysis;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.io.InputStream;
import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.outbox.ReanalysisRequest;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.reanalysis.adapter.ReanalysisRequestGatewayAdapter;
import a509.sai42.reanalysis.api.*;
import a509.sai42.reanalysis.api.ReanalysisNoticeSource.*;
import a509.sai42.reanalysis.service.ReanalysisTargetResolver;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE2 11-09 제공 부모 기준 139 payload(실제 NoticeOutboxWriter 출력, 운영 46행과 같은 모양) 계약 테스트.
 * 발송기와 같은 방식으로 읽어 접수 어댑터가 원문 그대로 명령을 만들고, 대상 계산에서만 부모 002를 백필된 신청 단위들로 펼치는지 본다.
 */
class LegacyParentPayloadCompatibilityTest {

	final JsonMapper json = new JsonMapper();

	@Test
	void 부모_기준_payload는_원문_그대로_전달되고_대상_계산에서만_원인_신청_단위로_펼쳐진다() throws Exception {
		JsonNode sample;
		try (InputStream in = getClass().getResourceAsStream("/contracts/be2-legacy-139/legacy_version_created_payload.json")) {
			sample = json.readTree(in);
		}
		UUID parentRevision = UUID.fromString(sample.get("parentAnnouncementRevisionId(003)").asString());
		UUID parent = UUID.fromString(sample.get("parentAnnouncementId(002)").asString());
		UUID unitA = UUID.randomUUID(), unitB = UUID.randomUUID(), company = UUID.randomUUID();

		for (JsonNode row : sample.get("rows")) {
			String raw = json.writeValueAsString(row.get("payload_json"));
			ReanalysisRequest request = json.readValue(raw, ReanalysisRequest.class);
			assertEquals(List.of(parent), request.affectedNoticeIds());
			assertEquals(parentRevision.toString(), request.changedResource().id());

			// 접수 어댑터: 명령은 payload 원문 그대로(부모 002 유지), 원문 문자열도 그대로 넘긴다
			ReanalysisRequestService service = mock(ReanalysisRequestService.class);
			when(service.request(any())).thenReturn(new ReanalysisAcceptanceResult(request.dispatchRequestId(), UUID.randomUUID(), "QUEUED", "CREATED"));
			new ReanalysisRequestGatewayAdapter(service, id -> ReanalysisRequestCommand.Producer.BE2).submit(request, raw);
			var captured = ArgumentCaptor.forClass(ReanalysisRequestCommand.class);
			verify(service).request(captured.capture());
			ReanalysisRequestCommand command = captured.getValue();
			assertEquals(List.of(parent), command.affectedNoticeIds());
			assertEquals(raw, command.requestPayloadJson());

			// 대상 계산: 백필 뒤 원인은 그 공고 버전에 달린 신청 단위들로 풀리고, 부모 002는 그 단위들로 펼쳐진다
			ReanalysisNoticeSource notices = mock(ReanalysisNoticeSource.class);
			when(notices.changedNotices(any(), any())).thenReturn(List.of(unitA, unitB));
			when(notices.changedNotice(any(), any())).thenReturn(parent);
			when(notices.targets(eq(company), any(), any())).thenAnswer(call -> {
				TargetQuery query = call.getArgument(2);
				assertEquals(QueryScope.EXPLICIT_NOTICES, query.scope());
				assertEquals(List.of(unitA, unitB), query.noticeIds());
				return new Selection(query.noticeIds().stream().map(id -> new TargetNotice(id, UUID.randomUUID(), 1, "ACTIVE")).toList(), List.of());
			});
			MembershipQueryService memberships = mock(MembershipQueryService.class);
			DataBasis basis = DataBasis.valueOf(row.get("data_basis").asString());
			when(memberships.findAnalysisTargetCompanyIds(basis)).thenReturn(List.of(company));
			when(memberships.hasActiveAdminCandidate(company)).thenReturn(true);
			CompanyProfileQueryService profiles = mock(CompanyProfileQueryService.class);
			when(profiles.findLatestProfileVersion(company, basis)).thenReturn(OptionalLong.of(1));
			@SuppressWarnings("unchecked") ObjectProvider<ReanalysisNoticeSource> ns = mock(ObjectProvider.class);
			@SuppressWarnings("unchecked") ObjectProvider<ReanalysisInterestSource> is = mock(ObjectProvider.class);
			when(ns.getIfAvailable()).thenReturn(notices);
			var targets = new ReanalysisTargetResolver(memberships, profiles, ns, is).resolve(command);
			assertEquals(List.of(unitA, unitB), targets.stream().map(t -> t.opportunityId()).toList());
			assertTrue(targets.stream().noneMatch(t -> t.opportunityId().equals(parent)), "부모 공고는 분석 대상이 아니다");
		}
	}
}
