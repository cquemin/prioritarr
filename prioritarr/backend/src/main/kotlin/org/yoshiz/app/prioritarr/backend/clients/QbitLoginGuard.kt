package org.yoshiz.app.prioritarr.backend.clients

/**
 * Stops prioritarr from logging in to qBittorrent after [maxFailures]
 * consecutive rejected logins.
 *
 * qBittorrent bans the caller's IP for an hour after 5 failed logins
 * (`WebUI\MaxAuthenticationFailCount` / `BanDuration`). Every login path
 * in prioritarr — the Connections-tab test (including the auto-test that
 * fires whenever the page opens), [QBitClient]'s re-login on 401/403 and,
 * through it, the qbit watchdog — counts against that same per-IP budget.
 * A stale password would otherwise burn through it in minutes and cut
 * prioritarr off from qBittorrent for an hour.
 *
 * Only rejected credentials count ("Fails." body, or HTTP 403). An
 * unreachable host costs nothing on qBittorrent's side and is not counted.
 *
 * Once paused, automatic attempts are refused without touching qBittorrent
 * and report [pausedReason]. An explicit "Test connection" click still gets
 * exactly one attempt each (see `testQbit(manual = true)`), so the user can
 * verify corrected credentials; any successful login clears the pause.
 *
 * Process-wide by design: the counter mirrors qBittorrent's per-IP counter,
 * which every caller shares.
 */
class QbitLoginGuard(val maxFailures: Int = 3) {

    private var failures = 0
    private var lastFailure: String? = null

    @Synchronized fun isPaused(): Boolean = failures >= maxFailures

    @Synchronized fun failureCount(): Int = failures

    @Synchronized fun recordSuccess() {
        failures = 0
        lastFailure = null
    }

    @Synchronized fun recordFailure(reason: String) {
        failures++
        lastFailure = reason
    }

    /** User-facing explanation while paused, null otherwise. */
    @Synchronized fun pausedReason(): String? {
        if (failures < maxFailures) return null
        return "Stopped logging in to qBittorrent after $failures failed attempts " +
            "(last: ${lastFailure ?: "rejected"}). qBittorrent bans an IP for an hour " +
            "after 5 failed logins, which would cut prioritarr off completely. " +
            "Fix the username/password, then press Test connection to try once more."
    }

    companion object {
        val shared = QbitLoginGuard()
    }
}

/** qBittorrent rejected our credentials, or [QbitLoginGuard] refused to try. */
class QbitAuthException(message: String) : IllegalStateException(message)
