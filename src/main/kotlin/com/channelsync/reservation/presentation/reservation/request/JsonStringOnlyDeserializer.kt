package com.channelsync.reservation.presentation.reservation.request

import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer

/**
 * Reads a code only from a JSON string. The default String deserializer also takes a boolean or a
 * number as its text, which would turn `"channelReservationId": false` into the key `"false"`. Any
 * other token is an input mismatch, which the API answers with 400 `VALIDATION_FAILED`.
 */
class JsonStringOnlyDeserializer : ValueDeserializer<String>() {
    override fun deserialize(
        p: JsonParser,
        ctxt: DeserializationContext,
    ): String =
        if (p.currentToken() == JsonToken.VALUE_STRING) {
            p.string
        } else {
            ctxt.reportInputMismatch(this, "Expected a JSON string but got %s", p.currentToken())
        }
}
