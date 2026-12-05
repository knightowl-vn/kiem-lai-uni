package com.universe.media.infrastructure.hls;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(HybridHlsPlaybackProperties.class)
public class HybridHlsConfiguration {
}
