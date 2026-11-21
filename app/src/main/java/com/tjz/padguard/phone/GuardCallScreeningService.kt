package com.tjz.padguard.phone

import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import androidx.annotation.RequiresApi
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.policy.PolicyStore

@RequiresApi(Build.VERSION_CODES.Q)
class GuardCallScreeningService : CallScreeningService() {

    override fun onScreenCall(callDetails: Call.Details) {
        val store = PolicyStore.get(applicationContext)
        val cfg = store.getFamilyCallConfig()
        val isIncoming = callDetails.callDirection == Call.Details.DIRECTION_INCOMING

        if (!isIncoming || !store.isGuardActive || !cfg.blockUnknownIncoming || cfg.contacts.isEmpty()) {
            respondToCall(callDetails, CallResponse.Builder().build())
            return
        }

        val rawNumber = callDetails.handle?.schemeSpecificPart
        if (cfg.isNumberAllowed(rawNumber)) {
            respondToCall(callDetails, CallResponse.Builder().build())
            return
        }

        AuditLogStore.get(applicationContext).logEvent(
            AuditEventType.BLOCK_TRIGGERED,
            "已拦截陌生来电",
            "来电号码：${rawNumber.orEmpty().ifBlank { "未知号码" }}（不在亲情白名单内）"
        )
        val blockResponse = CallResponse.Builder()
            .setDisallowCall(true)
            .setRejectCall(true)
            .setSkipCallLog(false)
            .setSkipNotification(true)
            .build()
        respondToCall(callDetails, blockResponse)
    }
}
