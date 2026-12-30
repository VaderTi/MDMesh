package com.mdmesh.agent.ui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import java.io.File

/** Every `iconLetter` vector against [iconLetter] with the platform's own grapheme data. */
fun checkIconLetterVectors() {
    val cases = vectors()["iconLetter"]!!.jsonArray
    check(cases.size >= 12)
    for (e in cases) {
        val v = e.jsonObject
        val want = v["expected"]?.takeUnless { it is kotlinx.serialization.json.JsonNull }?.jsonPrimitive?.content
        assertEquals(v["name"].toString(), want, iconLetter(v["label"]!!.jsonPrimitive.content, IcuGraphemes))
    }
}

private fun vectors(): JsonObject {
    val root = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "proto/vectors/kiosk-scrim.json").isFile }
    return Json.parseToJsonElement(File(root, "proto/vectors/kiosk-scrim.json").readText()).jsonObject
}

/** Every `direction` vector against [LabelDirection] with the platform's own Unicode data. */
fun checkDirectionVectors() {
    val cases = vectors()["direction"]!!.jsonArray
    check(cases.size >= 15)
    for (e in cases) {
        val v = e.jsonObject
        val text = v["text"]!!.jsonPrimitive.content
        val want = v["expected"]!!.jsonPrimitive.content == "rtl"
        assertEquals(v["name"].toString(), want, LabelDirection.isRtl(text))
    }
}

/** Every `labelLines` vector against [LabelLines] with the platform's ICU ([IcuGraphemes]). */
fun checkLabelLineVectors() {
    val vectors = vectors()
    run {
        val cases = vectors["labelLines"]!!.jsonArray
        check(cases.size >= 29)
        for (e in cases) {
            val v = e.jsonObject
            val text = v["text"]!!.jsonPrimitive.content
            val widths = v["widths"]!!.jsonArray.map { it.jsonPrimitive.double }
            check(widths.size == text.length) { "${v["name"]}: one width per UTF-16 unit" }
            val widthOf = text.indices.associate { text[it] to widths[it] } +
                (LabelLines.ELLIPSIS[0] to v["ellipsisWidth"]!!.jsonPrimitive.double)
            val box = v["box"]!!.jsonPrimitive.double
            val max = v["maxLines"]!!.jsonPrimitive.int
            val got = LabelLines.lines(text, box, max, IcuGraphemes) { s -> s.sumOf { widthOf.getValue(it) } }
            assertEquals(v["name"].toString(), v["expected"]!!.jsonArray.map { it.jsonPrimitive.content }, got)
        }
    }
}
