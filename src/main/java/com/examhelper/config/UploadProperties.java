package com.examhelper.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * 分片上传配置。chunkSize 服务端允许 1～16 MiB，由 {@link AppConfig} 在启动时校验。
 */
@ConfigurationProperties(prefix = "examhelper.upload")
public record UploadProperties(
        @DefaultValue("8MB") DataSize chunkSize,
        @DefaultValue("24") int sessionTtlHours,
        @DefaultValue("60") int cleanupIntervalMinutes
) {
}