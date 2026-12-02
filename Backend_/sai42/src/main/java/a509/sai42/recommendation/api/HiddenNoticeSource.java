package a509.sai42.recommendation.api;
import java.util.*;
/** BE2-owned user preferences. Missing adapter is not equivalent to no hidden notices. */
public interface HiddenNoticeSource { Set<UUID> hiddenNoticeIds(UUID userId,UUID companyId); }
