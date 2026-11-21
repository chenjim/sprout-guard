package com.tjz.padguard.phone

import org.json.JSONArray
import org.json.JSONObject

data class FamilyContact(
    val id: String,
    val name: String,
    val phoneNumber: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("phoneNumber", phoneNumber)
    }

    companion object {
        fun fromJson(obj: JSONObject) = FamilyContact(
            id = obj.optString("id", "fc_${System.currentTimeMillis()}"),
            name = obj.optString("name", "家人"),
            phoneNumber = obj.optString("phoneNumber", "")
        )
    }
}

data class FamilyCallConfig(
    val whitelistEnabled: Boolean = false,
    val blockUnknownIncoming: Boolean = false,
    val contacts: List<FamilyContact> = emptyList()
) {
    fun isNumberAllowed(rawNumber: String?): Boolean {
        val norm = normalizePhoneNumber(rawNumber)
        if (norm.isEmpty()) return false
        if (isEmergencyNumber(norm)) return true
        if (!whitelistEnabled && !blockUnknownIncoming) return true
        return contacts.any { normalizePhoneNumber(it.phoneNumber) == norm }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("whitelistEnabled", whitelistEnabled)
        put("blockUnknownIncoming", blockUnknownIncoming)
        put("contacts", JSONArray().apply { contacts.forEach { put(it.toJson()) } })
    }

    companion object {
        private val EMERGENCY_NUMBERS = setOf("110", "119", "120", "122", "112", "911", "999")

        fun normalizePhoneNumber(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            val digits = raw.filter { it.isDigit() }
            return when {
                digits.length == 13 && digits.startsWith("86") -> digits.substring(2)
                digits.length == 15 && digits.startsWith("0086") -> digits.substring(4)
                else -> digits
            }
        }

        fun isEmergencyNumber(raw: String?): Boolean {
            return normalizePhoneNumber(raw) in EMERGENCY_NUMBERS
        }

        fun fromJson(obj: JSONObject): FamilyCallConfig {
            val list = mutableListOf<FamilyContact>()
            obj.optJSONArray("contacts")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { list.add(FamilyContact.fromJson(it)) }
                }
            }
            return FamilyCallConfig(
                whitelistEnabled = obj.optBoolean("whitelistEnabled", false),
                blockUnknownIncoming = obj.optBoolean("blockUnknownIncoming", false),
                contacts = list
            )
        }
    }
}
