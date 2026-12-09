package io.github.vsh147.ifsee

import java.util.regex.Pattern

object EventLogParser {

    // Record header: "2026-12-06 01:43:25.873 rule_name"
    private val RECORD_START: Pattern =
        Pattern.compile("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3} .*")

    fun parse(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val records = mutableListOf<String>()
        var current = StringBuilder()
        for (line in text.lineSequence()) {
            if (RECORD_START.matcher(line).matches()) {
                if (current.isNotEmpty()) {
                    records.add(current.toString().trimEnd('\n', '\r'))
                }
                current = StringBuilder(line)
            } else if (current.isNotEmpty()) {
                current.append('\n').append(line)
            }
            // lines before the first header are ignored as malformed prefix
        }
        if (current.isNotEmpty()) {
            records.add(current.toString().trimEnd('\n', '\r'))
        }
        return records
    }
}
