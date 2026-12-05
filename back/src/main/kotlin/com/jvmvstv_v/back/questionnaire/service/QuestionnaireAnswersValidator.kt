package com.jvmvstv_v.back.questionnaire.service

import com.jvmvstv_v.back.common.AuthException
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.ObjectMapper

private const val MAX_FREE_TEXT_LENGTH = 500

@Component
class QuestionnaireAnswersValidator(private val objectMapper: ObjectMapper) {

    private data class QuestionRule(val type: String, val optionKeys: Set<String>, val allowsFreeText: Boolean)

    fun validate(definition: String, answers: String) {
        val rules = questionRules(definition)
        val parsed = try {
            objectMapper.readValue(answers, Any::class.java)
        } catch (ex: JacksonException) {
            throw AuthException("Answers are not valid JSON")
        }
        if (parsed !is Map<*, *>) throw AuthException("Answers must be an object keyed by question")
        parsed.forEach { (key, value) ->
            val rule = rules[key] ?: throw AuthException("Unknown question: $key")
            if (!isValid(rule, value)) throw AuthException("Invalid answer for question $key")
        }
    }

    private fun isValid(rule: QuestionRule, value: Any?): Boolean = when (rule.type) {
        "multi" -> value is List<*> &&
            value.all { it is String && it in rule.optionKeys } &&
            value.toSet().size == value.size
        "single" -> value is String && value in rule.optionKeys
        "single_or_free" -> value is String &&
            (value in rule.optionKeys || (rule.allowsFreeText && value.length <= MAX_FREE_TEXT_LENGTH))
        else -> false
    }

    private fun questionRules(definition: String): Map<String, QuestionRule> {
        val root = objectMapper.readValue(definition, Map::class.java)
        val questions = root["questions"] as? List<*> ?: return emptyMap()
        return questions.filterIsInstance<Map<*, *>>().associate { question ->
            val options = (question["options"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
            question["key"].toString() to QuestionRule(
                type = question["type"].toString(),
                optionKeys = options.mapNotNull { it["key"] as? String }.toSet(),
                allowsFreeText = options.any { it["free_text"] == true },
            )
        }
    }
}
