package app.touchai.android

import java.io.Serializable
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

data class ExportDateRange(val startMillis: Long, val endExclusiveMillis: Long) : Serializable {
    operator fun contains(millis: Long): Boolean = millis >= startMillis && millis < endExclusiveMillis

    companion object {
        fun fromPicker(startUtcMillis: Long, endUtcMillis: Long, zone: ZoneId = ZoneId.systemDefault()): ExportDateRange {
            // Material encodes calendar dates at UTC midnight. The records use local calendar days.
            fun pickerDate(millis: Long) = Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC).toLocalDate()
            return ExportDateRange(
                pickerDate(startUtcMillis).atStartOfDay(zone).toInstant().toEpochMilli(),
                pickerDate(endUtcMillis).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
            )
        }
    }
}
