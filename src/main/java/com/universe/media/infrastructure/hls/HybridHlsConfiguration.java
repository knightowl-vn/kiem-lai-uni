package com.universe.media.infrastructure.hls;

import com.universe.media.application.ports.storage.HlsRevocationKvTargetPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({
        HybridHlsPlaybackProperties.class,
        CloudflareHlsRevocationKvProperties.class
})
public class HybridHlsConfiguration {

    @Bean
    @ConditionalOnProperty(prefix = "media.hls.hybrid.revocation-sync", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(HlsRevocationKvTargetPort.class)
    public HlsRevocationKvTargetPort cloudflareApiHlsRevocationKvAdapter(
            CloudflareHlsRevocationKvProperties properties
    ) {
        return new CloudflareApiHlsRevocationKvAdapter(properties);
    }
}
