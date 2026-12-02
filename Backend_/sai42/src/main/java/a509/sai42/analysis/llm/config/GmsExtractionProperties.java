package a509.sai42.analysis.llm.config;

import java.time.Duration;
import java.util.*;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix="sai42.analysis.llm.extraction")
public record GmsExtractionProperties(boolean enabled, String path, int maxFiles, long maxTotalBytes,
                                      Duration minimumUrlValidity, Set<String> allowedFileHosts) {
    public GmsExtractionProperties {
        // base-url(sai42.analysis.llm.base-url)이 /v1까지 포함하므로 경로에는 /v1을 붙이지 않는다(BE1 GMS 설정과 통일, 2026-11-06).
        path=path==null || path.isBlank()?"/responses":path;
        // 한 요청에 보낼 공고 문서 수 상한(11-13 사용자 결정: 5 → 20)
        if(maxFiles<=0) maxFiles=20;
        if(maxTotalBytes<=0) maxTotalBytes=20*1024*1024;
        minimumUrlValidity=minimumUrlValidity==null?Duration.ofMinutes(2):minimumUrlValidity;
        allowedFileHosts=allowedFileHosts==null?Set.of():Set.copyOf(allowedFileHosts);
        if(!path.startsWith("/") || path.startsWith("//") || minimumUrlValidity.isNegative() || minimumUrlValidity.isZero()
            || enabled && allowedFileHosts.isEmpty()) throw new IllegalArgumentException("Extraction requires an explicit allowed file host policy");
    }
}
