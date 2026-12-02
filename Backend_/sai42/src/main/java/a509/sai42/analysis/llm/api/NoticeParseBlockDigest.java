package a509.sai42.analysis.llm.api;
import java.util.*;
import java.util.regex.Pattern;
import a509.sai42.common.idempotency.RequestHasher;

/**
 * BE2 DB-03 1부 4판 2.9 "저장 블록 해시" 규격과 009 근거 식별의 BE3 측 재현(2026-11-05 수용).
 *
 * <p>BE2가 P(문서 파싱 결과)마다 저장하는 {@code stored_blocks_sha256}은 DB가 커밋 시점에 재계산한다. 이 클래스는 같은 규격을
 * Java에서 재현해 공동 테스트 벡터로 대조하고, BE3가 공고 근거를 {@link EvidenceRef}(NOTICE, 009 id, fragmentId, textSha256)로
 * 고정할 때 009 {@code span_key}·{@code content_hash}와 같은 값을 쓰게 한다. BE2 테이블을 읽거나 쓰지 않는다.</p>
 *
 * <pre>
 * 블록 줄 = block_id + U+001F + block_index(10진, 앞자리 0 없음) + U+001F + block_kind + U+001F + quote_sha256
 * quote_sha256 = SHA-256(quote_text UTF-8 바이트) 소문자 16진 (= 009 content_hash)
 * 전체 = 저장 블록 줄들을 block_index 오름차순으로 U+001E로 이음(저장 블록이 없으면 빈 문자열)
 * stored_blocks_sha256 = SHA-256(전체 UTF-8 바이트) 소문자 16진
 * </pre>
 *
 * <p>위치(location)는 해시에 넣지 않는다. 빈 텍스트(공백만) 블록은 저장 블록이 아니므로 제외하되 {@code block_index}는 다시
 * 매기지 않는다. 정규화(유니코드 정규형 등)는 하지 않고 받은 문자열 그대로 쓴다.</p>
 */
public final class NoticeParseBlockDigest {
    /** 구분자. block_id·block_kind에 이 두 문자가 들어오면 규격이 깨지므로 거절한다(BE2 CHECK와 동일). */
    public static final char FIELD_SEPARATOR='\u001f';
    public static final char LINE_SEPARATOR='\u001e';
    private static final Pattern SEPARATORS=Pattern.compile("[\\u001e\\u001f]");
    private static final Pattern PARSE_RESULT_ID=Pattern.compile("^prs-[0-9a-f]{32}$");
    /** 009 파싱 블록 행의 span_key 형식. BE2는 이 형식의 행에만 content_hash 재계산 검사를 건다(2026-11-05 조건). */
    private static final Pattern PARSE_BLOCK_SPAN_KEY=Pattern.compile("^prs-[0-9a-f]{32}:[^\\u001e\\u001f]+$");
    /** 009 행이 파싱 블록(P 연결표)인지. 다른 근거 행(수동 등록 등)은 이 형식을 쓰지 않는다. */
    public static boolean isParseBlockSpanKey(String spanKey) { return spanKey!=null && PARSE_BLOCK_SPAN_KEY.matcher(spanKey).matches(); }
    /** 009 content_hash 규격: UTF-8 바이트의 SHA-256 소문자 16진. {@link AllowedEvidence#ref}와 같은 함수다. */
    public static String quoteSha256(String quoteText) { return RequestHasher.sha256(Objects.requireNonNull(quoteText,"quoteText")); }
    /** RI(추출 입력) 고정 참조 키 규격(4판 1.1): {@code PARSE:<parseResultId>}. 짝이 되는 지문은 P의 {@code result_content_sha256}이다. */
    public static String parseInputKey(String parseResultId) {
        if(parseResultId==null || !PARSE_RESULT_ID.matcher(parseResultId).matches()) throw new IllegalArgumentException("parseResultId must match prs-<32 hex>");
        return "PARSE:"+parseResultId;
    }
    /** 009 span_key 규격: {@code <parseResultId>:<blockId>}. parseResultId는 전역 외부 식별 {@code prs-<uuid 32자리>}다. */
    public static String spanKey(String parseResultId,String blockId) {
        if(parseResultId==null || !PARSE_RESULT_ID.matcher(parseResultId).matches()) throw new IllegalArgumentException("parseResultId must match prs-<32 hex>");
        return parseResultId+":"+requireToken(blockId,"blockId");
    }
    /** 공고 근거 참조. 009 id가 근거 ID, span_key가 fragmentId, content_hash가 textSha256이 된다. */
    public static EvidenceRef evidenceRef(UUID evidenceSpanId,String parseResultId,String blockId,String quoteText) {
        return new EvidenceRef(EvidenceDomain.NOTICE,evidenceSpanId,spanKey(parseResultId,blockId),quoteSha256(quoteText));
    }
    /** 저장 대상이 아닌 빈 텍스트 블록인지(공백만). BE2 2.2: 009·연결표를 만들지 않고 empty_block_count에만 센다. */
    public static boolean isEmptyBlock(String quoteText) { return quoteText==null || quoteText.isBlank(); }
    /**
     * stored_blocks_sha256. 입력은 받은 blocks[] 전체이며 빈 블록은 여기서 제외한다. block_index 중복은 거절한다.
     * @return 소문자 16진 64자. 저장 블록이 없으면 빈 문자열의 SHA-256
     */
    public static String storedBlocksSha256(Collection<Block> blocks) {
        TreeMap<Integer,Block> byIndex=new TreeMap<>();
        for(Block block:Objects.requireNonNull(blocks,"blocks")) {
            if(isEmptyBlock(block.quoteText())) continue;
            if(byIndex.put(block.blockIndex(),block)!=null) throw new IllegalArgumentException("Duplicate block_index "+block.blockIndex());
        }
        StringJoiner joiner=new StringJoiner(String.valueOf(LINE_SEPARATOR));
        for(Block block:byIndex.values()) joiner.add(block.line());
        return RequestHasher.sha256(joiner.toString());
    }
    /** 저장 블록 수(빈 블록 제외). BE2 ck_ndpr_block_counts: empty_block_count = block_count - stored_block_count. */
    public static int storedBlockCount(Collection<Block> blocks) {
        return (int)Objects.requireNonNull(blocks,"blocks").stream().filter(b->!isEmptyBlock(b.quoteText())).count();
    }
    static String requireToken(String value,String name) {
        if(value==null || value.isBlank()) throw new IllegalArgumentException(name+" required");
        if(SEPARATORS.matcher(value).find()) throw new IllegalArgumentException(name+" must not contain U+001E/U+001F");
        return value;
    }
    /**
     * 받은 blocks[] 원소 하나. blockIndex는 배열 위치(0부터)이며 AI의 order 값이 아니다.
     * @param blockKind TEXT·HEADING·TABLE_CELL·OTHER(BE2 연결표 CHECK). 값 집합 검증은 BE2 저장 쪽 책임이라 여기서는 구분자만 거절한다
     */
    public record Block(String blockId,int blockIndex,String blockKind,String quoteText) {
        public Block {
            requireToken(blockId,"blockId"); requireToken(blockKind,"blockKind");
            if(blockIndex<0) throw new IllegalArgumentException("blockIndex must be >= 0");
        }
        String line() {
            return blockId+FIELD_SEPARATOR+blockIndex+FIELD_SEPARATOR+blockKind+FIELD_SEPARATOR+quoteSha256(quoteText);
        }
    }
    private NoticeParseBlockDigest() {}
}
