package a509.sai42.notice.parse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.MembershipQueryService;

/**
 * 운영자 OCR 미검증 쪽 확인(V202611141600_02). 운영자가 원본 쪽과 OCR 글자를 대조한 뒤 쪽마다 확인을 남긴다.
 * 확인 기록은 그 파싱 결과에만 묶이고, 남은 누락이 모두 OCR_TEXT_UNVERIFIED이며 모두 확인됐을 때만 문서를 완전히 읽은 것으로 인정한다.
 * AI·자동 규칙은 이 경로를 부르지 않는다. {@code sai42.notice.parse.ocr-confirmation.enabled=false}(기본)면 503.
 */
@Service
public class OcrUnitConfirmationService {

	static final String REASON = "OCR_TEXT_UNVERIFIED";
	static final Pattern UNIT = Pattern.compile("^page:([1-9][0-9]{0,4})$");
	static final int MAX_PAGE_TEXT = 20_000;

	public record Unit(String unit, int page, boolean confirmed, String ocrText) {}

	public record Overview(UUID documentId, UUID parseResultId, String coverageState, List<String> reasonCodes,
						   boolean eligible, boolean documentConfirmed, List<Unit> units) {}

	public record Request(UUID parseResultId, String unit, String note) {
		void validate() {
			if (parseResultId == null || unit == null || !UNIT.matcher(unit).matches()) {
				throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, "확인할 파싱 결과와 쪽(page:N)이 필요합니다.");
			}
			if (note == null || note.isBlank() || note.strip().length() > 1000) {
				throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, "확인 메모는 1~1000자로 적어 주세요.");
			}
		}
	}

	public record Result(String outcome, boolean documentConfirmed) {}

	private final boolean enabled;
	private final MembershipQueryService memberships;
	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper json = new JsonMapper();

	public OcrUnitConfirmationService(@Value("${sai42.notice.parse.ocr-confirmation.enabled:false}") boolean enabled,
		MembershipQueryService memberships, NamedParameterJdbcTemplate jdbc) {
		this.enabled = enabled;
		this.memberships = memberships;
		this.jdbc = jdbc;
	}

	@Transactional(readOnly = true)
	public Overview overview(UUID operatorId, UUID documentId) {
		requireEnabled();
		memberships.requireOperator(operatorId);
		Objects.requireNonNull(documentId, "documentId");
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT p.id, p.coverage_state, p.coverage_reason_codes, b.body_text, b.purged_at,
			       fn_be2_parse_ocr_confirmed(p.id) AS confirmed
			FROM notice_document_current_parse c
			JOIN notice_document_parse_result p ON p.id = c.parse_result_id AND p.document_id = c.document_id
			LEFT JOIN notice_document_parse_body b ON b.parse_result_id = p.id
			WHERE c.document_id = :doc
			""", new MapSqlParameterSource("doc", documentId));
		if (rows.isEmpty()) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND, "문서의 현재 파싱 결과가 없습니다.");
		}
		Map<String, Object> row = rows.getFirst();
		UUID parseId = (UUID) row.get("id");
		List<String> reasons = reasons(row.get("coverage_reason_codes"));
		boolean eligible = "PARTIAL".equals(row.get("coverage_state")) && reasons.equals(List.of(REASON));
		if (row.get("body_text") == null || row.get("purged_at") != null) {
			return new Overview(documentId, parseId, (String) row.get("coverage_state"), reasons, false, false, List.of());
		}
		JsonNode parsed = json.readTree((String) row.get("body_text")).path("parsedDocument");
		List<String> confirmedUnits = jdbc.queryForList(
			"SELECT unit FROM notice_parse_unit_confirmation WHERE parse_result_id = :p",
			new MapSqlParameterSource("p", parseId), String.class);
		List<Unit> units = new ArrayList<>();
		for (JsonNode reason : parsed.path("coverage").path("reasons")) {
			if (!REASON.equals(reason.path("code").asString())) continue;
			for (JsonNode node : reason.path("units")) {
				String unit = node.asString();
				var m = UNIT.matcher(unit == null ? "" : unit);
				if (!m.matches()) continue;
				int page = Integer.parseInt(m.group(1));
				units.add(new Unit(unit, page, confirmedUnits.contains(unit), ocrText(parsed, page)));
			}
		}
		return new Overview(documentId, parseId, (String) row.get("coverage_state"), reasons, eligible,
			Boolean.TRUE.equals(row.get("confirmed")), List.copyOf(units));
	}

	@Transactional
	public Result confirm(UUID operatorId, UUID documentId, Request request) {
		requireEnabled();
		memberships.requireOperator(operatorId);
		Objects.requireNonNull(documentId, "documentId");
		request.validate();
		String outcome;
		try {
			outcome = jdbc.queryForObject("SELECT fn_be2_confirm_ocr_unit(:doc, :parse, :unit, :operator, :note)",
				new MapSqlParameterSource().addValue("doc", documentId).addValue("parse", request.parseResultId())
					.addValue("unit", request.unit()).addValue("operator", operatorId).addValue("note", request.note().strip()),
				String.class);
		} catch (DataIntegrityViolationException ex) {
			// 함수의 23514 거절만: 현재 파싱 결과가 아니거나, OCR 미검증 누락 쪽이 아니거나, 다른 누락 사유가 남은 결과.
			// 권한 누락·연결 오류 등은 그대로 던져 설정 문제를 감추지 않는다.
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "이 문서 쪽은 OCR 확인 대상이 아닙니다.");
		}
		return new Result(outcome, "DOCUMENT_CONFIRMED".equals(outcome));
	}

	private void requireEnabled() {
		if (!enabled) {
			throw new BusinessException(CommonErrorCode.TEMPORARILY_UNAVAILABLE, "OCR 쪽 확인 경로가 아직 활성화되지 않았습니다.");
		}
	}

	/** 그 쪽의 OCR 블록 글자(대조용). 텍스트층 블록은 이미 읽힌 글자라 넣지 않는다. */
	static String ocrText(JsonNode parsed, int page) {
		StringBuilder out = new StringBuilder();
		for (JsonNode block : parsed.path("blocks")) {
			String kind = block.path("locationKind").asString();
			if (kind == null || !kind.endsWith("OCR_LINE") || block.path("location").path("page").asInt(-1) != page) continue;
			String text = block.path("text").asString();
			if (text == null || text.isBlank()) continue;
			if (!out.isEmpty()) out.append('\n');
			out.append(text);
			if (out.length() >= MAX_PAGE_TEXT) return out.substring(0, MAX_PAGE_TEXT);
		}
		return out.toString();
	}

	private static List<String> reasons(Object value) {
		if (value instanceof java.sql.Array array) {
			try {
				Object[] items = (Object[]) array.getArray();
				List<String> out = new ArrayList<>();
				for (Object item : items) out.add(String.valueOf(item));
				return List.copyOf(out);
			} catch (java.sql.SQLException ex) {
				throw new IllegalStateException("coverage_reason_codes", ex);
			}
		}
		if (value instanceof String[] strings) return List.of(strings);
		return List.of();
	}

}
