package com.planlock.common.json;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 局部 {@link LocalDateTime} 序列化器：按当前 JVM 系统默认时区输出带显式偏移的 ISO-8601 字符串，
 * 避免更改全局 Jackson 配置破坏行为墙上时间契约（ADR-024 D2）。
 */
public class SystemZoneLocalDateTimeSerializer extends JsonSerializer<LocalDateTime> {

    @Override
    public void serialize(LocalDateTime value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
        if (value == null) {
            gen.writeNull();
            return;
        }
        String formatted = value.atZone(ZoneId.systemDefault())
                .toOffsetDateTime()
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        gen.writeString(formatted);
    }
}
