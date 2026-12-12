package com.channelsync.reservation.presentation.reservation.request

import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

private val YYYY_MM_DD = Regex("""\d{4}-\d{2}-\d{2}""")

/**
 * Reads a date only from a JSON string in `YYYY-MM-DD` (docs/api-contract.md). The default reader is
 * lenient: it takes a number as an epoch day, an array of fields, and a date-time whose time it drops.
 * The parse uses [DateTimeFormatter.ISO_LOCAL_DATE], whose strict resolution refuses dates such as
 * 2027-02-30. Anything else is an input mismatch, which the API answers with 400 `VALIDATION_FAILED`.
 */
class IsoDateOnlyDeserializer : ValueDeserializer<LocalDate>() {
    override fun deserialize(
        p: JsonParser,
        ctxt: DeserializationContext,
    ): LocalDate {
        val text = if (p.currentToken() == JsonToken.VALUE_STRING) p.string else null
        val date =
            text?.takeIf { YYYY_MM_DD.matches(it) }?.let {
                try {
                    LocalDate.parse(it, DateTimeFormatter.ISO_LOCAL_DATE)
                } catch (_: DateTimeParseException) {
                    null
                }
            }
        return date ?: ctxt.reportInputMismatch(this, "Expected a YYYY-MM-DD date string, got %s", p.currentToken())
    }
}
