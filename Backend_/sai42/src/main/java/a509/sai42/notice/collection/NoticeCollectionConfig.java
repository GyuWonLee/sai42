package a509.sai42.notice.collection;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(NoticeCollectionProperties.class)
class NoticeCollectionConfig {
}
