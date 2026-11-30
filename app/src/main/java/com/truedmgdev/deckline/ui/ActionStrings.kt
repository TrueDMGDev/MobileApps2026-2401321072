package com.truedmgdev.deckline.ui

import com.truedmgdev.deckline.R

fun actionLabel(state: String): Int = when (state) {
    "loading" -> R.string.actions_loading
    "available" -> R.string.action_available
    "accepted" -> R.string.action_accepted
    "pending" -> R.string.action_pending
    "running" -> R.string.action_running
    "completed" -> R.string.action_completed
    "launched" -> R.string.action_launched
    "confirmation_required" -> R.string.action_confirmation
    "offline" -> R.string.action_offline
    "action_unauthorized", "unauthorized" -> R.string.action_unauthorized
    "unsupported" -> R.string.actions_unsupported
    "action_busy", "action_limited" -> R.string.action_busy
    "timed_out" -> R.string.action_timeout
    "failed", "canceled" -> R.string.action_failed
    "unknown", "result_unknown", "execution_unknown" -> R.string.action_unknown
    else -> R.string.action_unavailable
}
