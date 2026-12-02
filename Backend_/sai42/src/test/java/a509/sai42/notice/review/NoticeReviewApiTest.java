package a509.sai42.notice.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.quality.QualityTransitionService;
import a509.sai42.notice.quality.QualityTransitionService.Actor;
import a509.sai42.notice.quality.QualityTransitionService.Reason;
import a509.sai42.notice.review.NoticeAdoptionReader.CurrentAdoption;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import tools.jackson.databind.ObjectMapper;

/**
 * 운영자 수동 검수를 실제 DB(002·003·015)로 확인한다. B안 채택은 아직 테이블이 없어 조회 포트만 대역으로 바꾼다.
 */
@IntegrationTest
@AutoConfigureMockMvc
@TestPropertySource(properties = "sai42.notice.review.enabled=true")
class NoticeReviewApiTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final Instant T = Instant.parse("2026-11-05T01:00:00Z");
	private static final UUID BUNDLE = UUID.fromString("00000000-0000-0000-0000-0000000000b1");

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	QualityTransitionService transitions;

	@MockitoBean
	NoticeAdoptionReader adoptions;

	UUID operator;

	@BeforeEach
	void setUp() {
		operator = user();
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operator);
	}

	@Test
	void 앞_단계가_끝나고_검토한_채택_묶음이_현재와_같으면_승인하고_overall은_규칙으로_READY가_된다() throws Exception {
		UUID revision = revision("FINALIZED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED");
		when(adoptions.current(revision)).thenReturn(Optional.of(new CurrentAdoption(BUNDLE, 1)));

		review(operator, revision, approve(1)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.decision").value("APPROVED"))
			.andExpect(jsonPath("$.data.transitionSeq").value(2))
			.andExpect(jsonPath("$.data.quality.overallStatus").value("READY"))
			.andExpect(jsonPath("$.data.created").value(true));
		assertThat(jdbc.queryForMap("""
			SELECT actor_type, actor_ref, reason_code, reason_text, policy_version FROM processing_run
			WHERE opportunity_revision_id = ? AND transition_seq = 2
			""", revision)).containsEntry("actor_type", "USER").containsEntry("actor_ref", operator.toString())
			.containsEntry("reason_code", NoticeReviewService.REASON_APPROVED).containsEntry("reason_text", "시연 공고 검수")
			.containsEntry("policy_version", "notice-quality/v1");
		assertThat(jdbc.queryForMap("SELECT overall_status, current_transition_seq FROM opportunity_revision WHERE id = ?",
			revision)).containsEntry("overall_status", "READY").containsEntry("current_transition_seq", 2L);
		// 같은 요청 재전송은 기존 전이를 돌려준다
		review(operator, revision, approve(1)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.transitionSeq").value(2)).andExpect(jsonPath("$.data.created").value(false));
	}

	@Test
	void 채택_묶음이_없거나_다르거나_앞_단계가_안_끝났으면_승인하지_않는다() throws Exception {
		UUID noBundle = revision("FINALIZED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED");
		when(adoptions.current(noBundle)).thenReturn(Optional.empty());
		UUID changedBundle = revision("FINALIZED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED");
		when(adoptions.current(changedBundle)).thenReturn(Optional.of(new CurrentAdoption(BUNDLE, 2)));
		UUID notExtracted = revision("FINALIZED", "SUCCEEDED", "NOT_STARTED", "SUCCEEDED");
		when(adoptions.current(notExtracted)).thenReturn(Optional.of(new CurrentAdoption(BUNDLE, 1)));
		UUID partial = revision("FINALIZED", "PARTIAL", "SUCCEEDED", "SUCCEEDED");
		when(adoptions.current(partial)).thenReturn(Optional.of(new CurrentAdoption(BUNDLE, 1)));

		review(operator, noBundle, approve(1)).andExpect(status().isConflict());
		review(operator, changedBundle, approve(1)).andExpect(status().isPreconditionFailed())
			.andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));
		review(operator, notExtracted, approve(1)).andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("extraction=NOT_STARTED")));
		review(operator, partial, approve(1)).andExpect(status().isConflict());
		for (UUID r : new UUID[] {noBundle, changedBundle, notExtracted, partial}) {
			assertThat(seq(r)).isEqualTo(1L);
		}
	}

	@Test
	void 확정_전_버전_없는_버전_검토한_seq가_다른_요청은_거절한다() throws Exception {
		UUID draft = revision("DRAFT", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED");
		UUID finalized = revision("FINALIZED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED");
		when(adoptions.current(any())).thenReturn(Optional.of(new CurrentAdoption(BUNDLE, 1)));

		review(operator, draft, approve(1)).andExpect(status().isConflict());
		review(operator, IdGenerator.newId(), approve(1)).andExpect(status().isNotFound());
		review(operator, finalized, approve(5)).andExpect(status().isPreconditionFailed());
		review(operator, finalized, Map.of("decision", "APPROVED", "expectedTransitionSeq", 1, "note", "x"))
			.andExpect(status().isUnprocessableContent());
	}

	@Test
	void 차단_스위치가_꺼져_있으면_반려는_READY가_아닐_때만_되고_BLOCKED로_계산되며_운영자가_아니면_403이다() throws Exception {
		UUID notReady = revision("FINALIZED", "SUCCEEDED", "NOT_STARTED", "NOT_STARTED");
		UUID ready = revision("FINALIZED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED");
		when(adoptions.current(ready)).thenReturn(Optional.of(new CurrentAdoption(BUNDLE, 1)));
		review(operator, ready, approve(1)).andExpect(status().isOk());

		review(operator, notReady, reject(1)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.quality.overallStatus").value("BLOCKED"))
			.andExpect(jsonPath("$.data.quality.reviewStatus").value("REJECTED"));
		review(operator, ready, reject(2)).andExpect(status().isConflict());
		review(user(), notReady, reject(2)).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("ROLE_NOT_ALLOWED"));
	}

	@Autowired
	org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate namedJdbc;

	@Autowired
	tools.jackson.databind.json.JsonMapper jsonMapper;

	@Autowired
	a509.sai42.notice.quality.ChildQualityTransitionMirror childMirror;

	@Autowired
	a509.sai42.notice.outbox.NoticeReadyEventRecorder readyEvents;

	@Autowired
	a509.sai42.company.api.MembershipQueryService memberships;

	@Autowired
	a509.sai42.notice.quality.QualityDowngradeBlocker downgradeBlocker;

	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
	void 반려와_철회_API는_실제_게시를_차단하고_재승인으로_되살리지_않는다(boolean revoke) throws Exception {
		var fixture=new a509.sai42.support.PublicationRegressionFixture(jdbc,tx);
		UUID parent=fixture.revision(null),unit=fixture.revision(parent);
		UUID company=fixture.company(),profile=fixture.profile(company,"COMPANY_SHARED");
		UUID published=fixture.publish(profile,"COMPANY_SHARED",unit);
		UUID message=fixture.message(operator,published);
		UUID artifact=fixture.artifact(fixture.running(profile,"COMPANY_SHARED",unit),profile);
		when(adoptions.current(parent)).thenReturn(Optional.of(new CurrentAdoption(BUNDLE,1)));
		var body=revoke?revoke(1):reject(1);
		String expectedCode = revoke ? "NOTICE_REVIEW_REVOKED" : "NOTICE_REVIEW_REJECTED";
		review(operator,parent,body).andExpect(status().isConflict());
		org.springframework.test.util.ReflectionTestUtils.setField(downgradeBlocker,"enabled",true);
		try {
			tx.executeWithoutResult(status -> {
				try { review(operator,parent,body).andExpect(status().isOk()); }
				catch(Exception e) { throw new AssertionError(e); }
				assertThat(fixture.status(published)).isEqualTo("BLOCKED");
				assertThat(seq(unit)).isEqualTo(2);
				status.setRollbackOnly();
			});
			assertThat(fixture.status(published)).isEqualTo("VISIBLE");
			assertThat(publishedBlockReason(published)).isNull();
			assertThat(seq(parent)).isEqualTo(1);
			assertThat(seq(unit)).isEqualTo(1);
			review(operator,parent,body).andExpect(status().isOk());
			assertThat(fixture.status(published)).isEqualTo("BLOCKED");
			assertThat(publishedBlockReason(published)).isEqualTo(expectedCode);
			assertThat(jdbc.queryForMap("""
				SELECT reason_code, reason_text FROM processing_run
				WHERE opportunity_revision_id = ? AND transition_seq = 2 AND event_type = 'QUALITY_TRANSITION'
				""", parent)).containsEntry("reason_code", expectedCode).containsEntry("reason_text", body.get("note"));
			review(operator,parent,body).andExpect(status().isOk());
			assertThat(seq(parent)).isEqualTo(2);
			review(operator,parent,approve(2)).andExpect(status().isOk());
			assertThat(fixture.status(published)).isEqualTo("BLOCKED");
			assertThat(fixture.referencedAnalysis(message)).isEqualTo(published);
			assertThat(fixture.purged(artifact)).isFalse();
		} finally {
			org.springframework.test.util.ReflectionTestUtils.setField(downgradeBlocker,"enabled",false);
		}
	}

	@Test
	void 차단_스위치가_켜져_있으면_READY도_반려하고_같은_TX에서_BE3_차단_함수를_거친다() throws Exception {
		UUID ready = revision("FINALIZED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED");
		when(adoptions.current(ready)).thenReturn(Optional.of(new CurrentAdoption(BUNDLE, 1)));
		review(operator, ready, approve(1)).andExpect(status().isOk());
		assertThat(transitions.blocksDowngrades()).isFalse();

		QualityTransitionService blocking = new QualityTransitionService(namedJdbc, jsonMapper, childMirror,
			readyEvents, new a509.sai42.notice.quality.QualityDowngradeBlocker(namedJdbc, jsonMapper, true));
		NoticeReviewService service = new NoticeReviewService(true, memberships, namedJdbc, blocking, adoptions,
			java.time.Clock.systemUTC());
		NoticeReviewService.Request request = new NoticeReviewService.Request(NoticeReviewService.Decision.REJECTED,
			2L, null, null, "원문과 추출 결과 불일치");

		tx.executeWithoutResult(status -> {
			assertThat(service.review(operator, ready, request).quality().overallStatus()).isEqualTo("BLOCKED");
			status.setRollbackOnly();
		});
		assertThat(seq(ready)).isEqualTo(2);

		NoticeReviewService.Result result = tx.execute(status -> service.review(operator, ready, request));

		assertThat(result.transitionSeq()).isEqualTo(3);
		assertThat(result.quality().overallStatus()).isEqualTo("BLOCKED");
		assertThat(seq(ready)).isEqualTo(3);
		NoticeReviewService.Result repeated = tx.execute(status -> service.review(operator, ready, request));
		assertThat(repeated.transitionSeq()).isEqualTo(3);
		assertThat(repeated.created()).isFalse();
		assertThat(seq(ready)).isEqualTo(3);
	}

	@Test
	void 승인_철회는_승인된_버전만_되고_READY면_차단이_켜져_있을_때만_BLOCKED로_내리며_다시_승인할_수_있다() throws Exception {
		UUID notApproved = revision("FINALIZED", "SUCCEEDED", "NOT_STARTED", "NOT_STARTED");
		review(operator, notApproved, revoke(1)).andExpect(status().isConflict());

		UUID ready = revision("FINALIZED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED");
		when(adoptions.current(ready)).thenReturn(Optional.of(new CurrentAdoption(BUNDLE, 1)));
		review(operator, ready, approve(1)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.quality.overallStatus").value("READY"));
		// 차단 스위치가 꺼져 있으면 READY 철회는 409
		review(operator, ready, revoke(2)).andExpect(status().isConflict());

		QualityTransitionService blocking = new QualityTransitionService(namedJdbc, jsonMapper, childMirror,
			readyEvents, new a509.sai42.notice.quality.QualityDowngradeBlocker(namedJdbc, jsonMapper, true));
		NoticeReviewService service = new NoticeReviewService(true, memberships, namedJdbc, blocking, adoptions,
			java.time.Clock.systemUTC());
		NoticeReviewService.Result revoked = tx.execute(status -> service.review(operator, ready,
			new NoticeReviewService.Request(NoticeReviewService.Decision.REVOKED, 2L, null, null, "채택 결과 재검토 필요")));

		assertThat(revoked.transitionSeq()).isEqualTo(3);
		assertThat(revoked.quality().overallStatus()).isEqualTo("BLOCKED");
		assertThat(revoked.quality().reviewStatus()).isEqualTo("REVOKED");
		assertThat(jdbc.queryForObject("""
			SELECT reason_code FROM processing_run WHERE opportunity_revision_id = ? AND transition_seq = 3
			  AND event_type = 'QUALITY_TRANSITION'
			""", String.class, ready)).isEqualTo(NoticeReviewService.REASON_REVOKED);
		// 철회한 버전도 다시 검수해 승인할 수 있다
		review(operator, ready, approve(3)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.quality.overallStatus").value("READY"))
			.andExpect(jsonPath("$.data.quality.reviewStatus").value("APPROVED"));
	}

	// ---- 도우미 ----

	private String publishedBlockReason(UUID analysisId) {
		return jdbc.queryForObject("SELECT block_reason FROM current_recommendations WHERE analysis_id = ?",
			String.class, analysisId);
	}

	private Map<String, Object> revoke(long seq) {
		return Map.of("decision", "REVOKED", "expectedTransitionSeq", seq, "note", "채택 결과 재검토 필요");
	}

	private Map<String, Object> approve(long seq) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("decision", "APPROVED");
		body.put("expectedTransitionSeq", seq);
		body.put("bundleId", BUNDLE.toString());
		body.put("pointerSeq", 1);
		body.put("note", "시연 공고 검수");
		return body;
	}

	private Map<String, Object> reject(long seq) {
		return Map.of("decision", "REJECTED", "expectedTransitionSeq", seq, "note", "원문과 추출 결과 불일치");
	}

	private ResultActions review(UUID userId, UUID revisionId, Map<String, Object> body) throws Exception {
		return mockMvc.perform(post(NoticeReviewController.PATH, revisionId)
			.header(DevAuthenticationFilter.HEADER, userId.toString())
			.contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body)));
	}

	private long seq(UUID revisionId) {
		return jdbc.queryForObject("SELECT current_transition_seq FROM opportunity_revision WHERE id = ?", Long.class,
			revisionId);
	}

	private UUID user() {
		return users.save(User.signUp("review-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
	}

	/** 003 한 행과 seq=1 초기 015 전이. 품질은 notice-quality/v1로 계산한 값으로 둔다. */
	private UUID revision(String revisionStatus, String collection, String extraction, String normalization) {
		UUID opportunity = IdGenerator.newId();
		String key = "R26RV" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunity, key, Timestamp.from(T), Timestamp.from(T), key);
		QualityState quality = a509.sai42.notice.quality.NoticeQualityPolicy.withStages(collection, extraction,
			normalization, "UNREVIEWED");
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '검수 테스트', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        CAST(? AS jsonb), ?, 1, 'UNKNOWN', ?, ?)
			""", id, opportunity, "in-" + id, "cn-" + id, JSON.writeValueAsString(quality.stateJson()),
			quality.overallStatus(), revisionStatus, "FINALIZED".equals(revisionStatus) ? Timestamp.from(T) : null);
		tx.executeWithoutResult(status -> transitions.recordInitial(id, quality, new Actor(Actor.Type.SYSTEM, "test"),
			new Reason("TEST", "초기"), "notice-quality/v1", T));
		return id;
	}
}
