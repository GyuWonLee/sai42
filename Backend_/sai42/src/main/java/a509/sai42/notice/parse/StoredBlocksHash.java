package a509.sai42.notice.parse;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 저장 블록 해시(DB-03 1부 2.9 규격, BE2·BE3 공동 테스트 벡터). DB 커밋 시점 재계산
 * ({@code fn_be2_check_parse_result_seal})과 같은 값을 만든다.
 *
 * <pre>
 * 블록 줄 = block_id + U+001F + block_index(10진) + U+001F + block_kind + U+001F + quote_sha256
 * 전체 = 저장 블록 줄들을 block_index 오름차순으로 U+001E로 이음(없으면 빈 문자열)
 * 결과 = SHA-256(전체의 UTF-8 바이트) 소문자 16진
 * </pre>
 */
public final class StoredBlocksHash {

	private StoredBlocksHash() {
	}

	/** quote_sha256 = SHA-256(quote_text의 UTF-8 바이트) 소문자 16진(= 009 content_hash). */
	public static String quoteSha256(String quoteText) {
		return sha256(quoteText.getBytes(StandardCharsets.UTF_8));
	}

	public static String compute(List<StoredBlock> blocks) {
		String joined = blocks.stream().sorted(Comparator.comparingInt(StoredBlock::blockIndex))
			.map(b -> b.blockId() + '\u001F' + b.blockIndex() + '\u001F' + b.blockKind() + '\u001F'
				+ quoteSha256(b.quoteText()))
			.collect(Collectors.joining("\u001E"));
		return sha256(joined.getBytes(StandardCharsets.UTF_8));
	}

	static String sha256(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/** 저장 블록 한 건(텍스트가 공백이 아닌 블록). */
	public record StoredBlock(String blockId, int blockIndex, String blockKind, String quoteText) {
	}
}
