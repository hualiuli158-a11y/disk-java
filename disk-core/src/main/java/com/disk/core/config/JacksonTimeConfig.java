package com.disk.core.config;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * 统一时间序列化契约：
 * 数据库与 JVM 统一使用 UTC LocalDateTime（与线上历史数据一致），
 * JSON 输出统一附带 RFC 3339 'Z' 后缀（如 2026-12-09T16:40:00Z），确保浏览器按 UTC 精准转换为用户本地时区，消除 8 小时偏移。
 * 反序列化同时兼容带时区偏移与无偏移格式，保证 Redis 历史缓存平滑读取。
 */
@Configuration
public class JacksonTimeConfig {

    private static final DateTimeFormatter UTC_ISO_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'");

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer utcLocalDateTimeCustomizer() {
        return builder -> {
            builder.serializerByType(LocalDateTime.class, new JsonSerializer<LocalDateTime>() {
                @Override
                public void serialize(LocalDateTime value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
                    if (value == null) {
                        gen.writeNull();
                    } else {
                        gen.writeString(value.format(UTC_ISO_FORMATTER));
                    }
                }
            });
            builder.deserializerByType(LocalDateTime.class, new JsonDeserializer<LocalDateTime>() {
                @Override
                public LocalDateTime deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
                    String raw = p.getValueAsString();
                    if (raw == null || raw.isBlank()) {
                        return null;
                    }
                    String trimmed = raw.trim();
                    if (trimmed.endsWith("Z") || trimmed.matches(".*[+-]\\d{2}:?\\d{2}$")) {
                        return OffsetDateTime.parse(trimmed).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
                    }
                    return LocalDateTime.parse(trimmed.replace(' ', 'T'));
                }
            });
        };
    }
}
