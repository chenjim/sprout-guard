package com.tjz.padguard.security

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class PinInputMode {
    /** 6 位纯数字 PIN（验证时弹出数字键盘，输满 6 位自动解锁） */
    PIN6,
    /** 自定义字符密码（6-20 位，支持字母/数字/符号，验证时弹出全键盘） */
    CUSTOM;

    companion object {
        fun fromName(raw: String?): PinInputMode =
            entries.firstOrNull { it.name == raw } ?: PIN6
    }
}

data class SecurityQuestionOption(
    val id: String,
    val question: String,
    val hint: String
)

data class StoredSecurityQuestion(
    val questionId: String,
    val questionText: String,
    val salt: String,
    val answerHash: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("questionId", questionId)
        put("questionText", questionText)
        put("salt", salt)
        put("answerHash", answerHash)
    }

    companion object {
        fun fromJson(obj: JSONObject): StoredSecurityQuestion? {
            val qid = obj.optString("questionId", "").trim()
            val qtext = obj.optString("questionText", "").trim()
            val salt = obj.optString("salt", "").trim()
            val hash = obj.optString("answerHash", "").trim()
            if (qid.isEmpty() || qtext.isEmpty() || salt.isEmpty() || hash.isEmpty()) return null
            return StoredSecurityQuestion(qid, qtext, salt, hash)
        }
    }
}

/**
 * 家长密码规则校验与「安全问题找回密码」核心逻辑（纯 JVM，可直接单测）：
 * - 内置 6 道面向家长、孩子极难猜测的成人私密问题；
 * - 答案经去空格与忽略大小写归一化后加随机盐 SHA-256 存储，绝不落盘明文。
 */
object SecurityQuestionManager {

    const val REQUIRED_QUESTION_COUNT = 2
    const val MIN_ANSWER_LENGTH = 2
    const val PIN6_LENGTH = 6
    const val CUSTOM_MIN_LENGTH = 6
    const val CUSTOM_MAX_LENGTH = 20

    val PRESET_QUESTIONS: List<SecurityQuestionOption> = listOf(
        SecurityQuestionOption(
            id = "elem_teacher",
            question = "你小学阶段印象最深的老师（或班主任）叫什么名字？",
            hint = "例如：王建国 / 李老师"
        ),
        SecurityQuestionOption(
            id = "first_job",
            question = "你人生第一份正式工作所在的公司简称或城市是？",
            hint = "例如：华为 / 杭州"
        ),
        SecurityQuestionOption(
            id = "first_phone",
            question = "你自己买的第一部手机是什么品牌或型号？",
            hint = "例如：诺基亚 / 摩托罗拉"
        ),
        SecurityQuestionOption(
            id = "grad_school",
            question = "你高中或大学毕业院校的简称是？",
            hint = "例如：省实验 / 浙大"
        ),
        SecurityQuestionOption(
            id = "childhood_friend",
            question = "你小时候最要好（但孩子不认识）的一位同学叫什么？",
            hint = "输入姓名或常用称呼"
        ),
        SecurityQuestionOption(
            id = "first_bank",
            question = "你人生第一张银行卡（或工资卡）的开户银行名称是？",
            hint = "例如：工行 / 招商银行"
        )
    )

    fun normalizeAnswer(raw: String): String =
        raw.trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[\\s\\u3000]+"), "")

    fun createEntry(questionId: String, questionText: String, rawAnswer: String): StoredSecurityQuestion {
        val normalized = normalizeAnswer(rawAnswer)
        val salt = TotpExtensionVerifier.generateSaltHex()
        val hash = TotpExtensionVerifier.hashPin(normalized, salt)
        return StoredSecurityQuestion(
            questionId = questionId,
            questionText = questionText,
            salt = salt,
            answerHash = hash
        )
    }

    fun verifyAnswers(
        entries: List<StoredSecurityQuestion>,
        rawAnswers: List<String>
    ): Boolean {
        if (entries.size < REQUIRED_QUESTION_COUNT || rawAnswers.size != entries.size) return false
        return entries.indices.all { idx ->
            val entry = entries[idx]
            val normalized = normalizeAnswer(rawAnswers[idx])
            if (normalized.isEmpty()) return false
            val computed = TotpExtensionVerifier.hashPin(normalized, entry.salt)
            TotpExtensionVerifier.constantTimeEquals(computed, entry.answerHash)
        }
    }

    /** 校验设置/修改家长密码的两次输入；返回 null 表示通过，否则返回错误提示文案 */
    fun validatePinCandidate(mode: PinInputMode, first: String, confirm: String): String? {
        val p1 = first.trim()
        val p2 = confirm.trim()
        if (p1.isEmpty()) return "请输入家长密码"
        if (p2.isEmpty()) return "请再次输入密码以确认"
        when (mode) {
            PinInputMode.PIN6 -> {
                if (p1.length != PIN6_LENGTH || p1.any { !it.isDigit() }) {
                    return "6 位 PIN 密码必须为恰好 6 位纯数字"
                }
            }
            PinInputMode.CUSTOM -> {
                if (p1.length !in CUSTOM_MIN_LENGTH..CUSTOM_MAX_LENGTH) {
                    return "自定义密码长度需为 $CUSTOM_MIN_LENGTH 到 $CUSTOM_MAX_LENGTH 位"
                }
                if (p1.any { it.isWhitespace() }) {
                    return "自定义密码不能包含空格"
                }
            }
        }
        if (p1 != p2) {
            return "两次输入的密码不一致，请重新核对"
        }
        return null
    }

    fun toJsonArrayString(entries: List<StoredSecurityQuestion>): String {
        val arr = JSONArray()
        entries.forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    fun parseJsonArrayString(raw: String?): List<StoredSecurityQuestion> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { StoredSecurityQuestion.fromJson(it)?.let(::add) }
                }
            }
        }.getOrDefault(emptyList())
    }
}
