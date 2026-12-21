package com.tom.rv2ide.artificial.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.tom.rv2ide.artificial.policy.ActionPolicyGate
import com.tom.rv2ide.artificial.policy.UserApprovalResult

/**
 * Handles background notification action taps: Allow Once, Deny, and Stop Agent.
 */
class AttentionActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            ACTION_APPROVE_ONCE -> {
                val requestId = intent.getIntExtra(EXTRA_REQUEST_ID, -1)
                if (requestId != -1) {
                    ActionPolicyGate.resolveNotificationApproval(
                        context = context,
                        requestId = requestId,
                        result = UserApprovalResult.ALLOW_ONCE
                    )
                }
            }
            ACTION_DENY -> {
                val requestId = intent.getIntExtra(EXTRA_REQUEST_ID, -1)
                if (requestId != -1) {
                    ActionPolicyGate.resolveNotificationApproval(
                        context = context,
                        requestId = requestId,
                        result = UserApprovalResult.REFUSE
                    )
                }
            }
            ACTION_STOP_AGENT -> {
                AgentExecutionService.triggerStopRequested(context)
            }
        }
    }

    companion object {
        const val ACTION_APPROVE_ONCE = "com.tom.rv2ide.artificial.services.ACTION_APPROVE_ONCE"
        const val ACTION_DENY = "com.tom.rv2ide.artificial.services.ACTION_DENY"
        const val ACTION_STOP_AGENT = "com.tom.rv2ide.artificial.services.ACTION_STOP_AGENT"
        const val EXTRA_REQUEST_ID = "extra_approval_request_id"
    }
}
