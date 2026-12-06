package io.happyclaw.android

import io.happyclaw.kit.StepQuestion

/** Port of HCApprovalAnswers: option order follows the question, with custom text last. */
internal fun formatApprovalAnswers(questions: List<StepQuestion>, picks: Map<Int, Set<Int>>, custom: Map<Int, String>): String =
    questions.mapIndexedNotNull { index, question ->
        val parts = picks[index].orEmpty().sorted().mapNotNull { question.options.getOrNull(it) } + listOfNotNull(custom[index]?.trim()?.takeIf { it.isNotEmpty() })
        if (parts.isEmpty()) null else (if (questions.size == 1) "" else "${question.question}：") + parts.joinToString("、")
    }.joinToString("\n")
