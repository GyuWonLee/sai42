package a509.sai42.notice.classification;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.basic.NoticeBasicDataWriter.AmountType;

/**
 * 공고 카드 금액(BE3 11-11, FE 8.1 홈 카드 — 포트 {@code NoticeCardSource.Card.amount}에 넣을 값). 7.1 목록과 같은 규칙.
 *
 * <ul>
 *   <li>기준 버전: 카드의 다른 값과 같은 basis 버전(신청 단위면 부모 공고 버전) — 호출자가 넘긴다.</li>
 *   <li>값: 025 {@code notice_amount}에서 주어진 금액 종류의 첫 행({@code canonical_item_id} 순). 7.1은 추정가격(ESTIMATED_PRICE)이다.
 *       FE가 말한 "사업예산"이 배정예산(ALLOCATED_BUDGET)인지 확인 중이라 종류를 인자로 받는다.</li>
 *   <li>변환: {@code NoticeQueryService.amount}와 같다 — 정수가 아니거나 long 범위 밖이면 반올림하지 않고 null, 행이 없거나 금액이
 *       없으면 null(0 아님), 통화는 저장값 그대로(원천이 주지 않아 NULL이면 null).</li>
 * </ul>
 * BE3 7인자 {@code Card} 생성자가 backend에 들어오면 {@code NoticeCardAdapter}에서 이 값을 넘긴다.
 */
@Component
public class NoticeCardAmountReader {

	/** @param currency 025 저장값, 비어 있으면 나라장터(G2B) 출처만 KRW(7.1 amount와 같은 규칙). 그 밖은 null 가능 */
	public record Amount(long value, String currency) {
	}

	private final NamedParameterJdbcTemplate jdbc;

	public NoticeCardAmountReader(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	@Transactional(readOnly = true)
	public Optional<Amount> read(UUID basisRevisionId, AmountType type) {
		return jdbc.query("""
			SELECT na.amount,
			       -- 7.1 amount와 같은 규칙: 저장값 그대로, 비어 있으면 나라장터(G2B) 출처만 KRW(BE3 11-12 합의)
			       CASE WHEN na.currency IS NULL AND o.source_system = 'G2B' THEN 'KRW' ELSE na.currency END AS currency
			FROM notice_amount na
			JOIN opportunity_revision r ON r.id = na.opportunity_revision_id
			JOIN opportunity o ON o.id = r.opportunity_id
			WHERE na.opportunity_revision_id = :rev AND na.amount_type = :type
			ORDER BY na.canonical_item_id LIMIT 1
			""", new MapSqlParameterSource("rev", basisRevisionId).addValue("type", type.name()),
			(rs, n) -> Optional.ofNullable(toAmount(rs.getBigDecimal("amount"), rs.getString("currency")))).stream()
			.findFirst().flatMap(a -> a);
	}

	static Amount toAmount(BigDecimal amount, String currency) {
		if (amount == null) {
			return null;
		}
		try {
			return new Amount(amount.longValueExact(), currency);
		} catch (ArithmeticException e) {
			return null;
		}
	}
}
