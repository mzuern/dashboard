package com.productionboard.scanner.live

/** Three consecutive valid observations for the same customer and number. */
class ScanConsensus(private val threshold: Float = 65f, private val required: Int = 3) {
    private var last: String? = null
    private var count = 0

    fun reset() { last = null; count = 0 }

    fun observe(raw: String, confidence: Float, customer: String): String? {
        val number = raw.trim().replace(Regex("[ \\t]+"), "")
        if (!number.matches(Regex("[0-9]{5}")) || !confidence.isFinite() ||
            confidence < threshold || customer.isBlank()) {
            reset()
            return null
        }
        val key = "$customer:$number"
        if (key == last) count++ else { last = key; count = 1 }
        return if (count >= required) number else null
    }
}

fun validJobNumber(value: String) = value.matches(Regex("[0-9]{5}"))
