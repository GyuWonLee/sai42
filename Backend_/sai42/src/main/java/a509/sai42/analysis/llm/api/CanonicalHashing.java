package a509.sai42.analysis.llm.api;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.common.idempotency.RequestHasher;
/** Key-order independent SHA-256 of a structure. Hashed records must use sorted lists, never unordered sets. */
public final class CanonicalHashing {
    private static final JsonMapper CANONICAL=JsonMapper.builder()
        .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .build();
    private CanonicalHashing() {}
    public static String canonicalJson(Object value) { return CANONICAL.writeValueAsString(value); }
    public static String sha256(Object value) { return RequestHasher.sha256(CANONICAL.writeValueAsBytes(value)); }
    public static boolean isSha256Hex(String value) { return value!=null && value.matches("[0-9a-f]{64}"); }
}
