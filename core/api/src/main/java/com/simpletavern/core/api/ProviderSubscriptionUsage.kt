package com.simpletavern.core.api

import java.time.Instant

/**
 * Mirrors the desktop OAuth usage response. The current sign-in flows provide no verified
 * quota windows or plan name. Checking this state must never exchange tokens or call a
 * private usage endpoint. Link destinations are fixed here, never read from a preset.
 */
internal fun ProviderOAuthStatus.subscriptionUsage() = ProviderSubscriptionUsage(
    provider = providerId,
    state = if (loggedIn) "unsupported" else "not_logged_in",
    checkedAt = Instant.now().toString(),
    manageUrl = when (providerId) {
        SubscriptionAuthService.CHATGPT -> "https://chatgpt.com/settings/usage"
        SubscriptionAuthService.XAI -> "https://grok.com"
        else -> null
    },
    errorCode = if (loggedIn) "quota_api_not_documented" else "oauth_login_required",
)
