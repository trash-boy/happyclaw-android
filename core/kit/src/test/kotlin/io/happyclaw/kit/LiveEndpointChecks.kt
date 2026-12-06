package io.happyclaw.kit

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertTrue

/** Keep diagnostics sanitized, but collect both HTTP failures and assertion failures until the end. */
internal class LiveEndpointChecks(private val log: (String) -> Unit = ::println) {
    private val failures = mutableListOf<String>()

    suspend fun <T> endpoint(name: String, optional: Boolean = false, action: suspend () -> T): T? {
        log("[E2E] $name")
        return try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (optional && (e is HappyClawApiError.UnsupportedEndpoint || e is HappyClawApiError.ServerError && e.status == 404)) {
                log("[E2E] $name unsupported (404)")
            } else {
                val status = when (e) {
                    is HappyClawApiError.UnsupportedEndpoint -> " HTTP 404"
                    is HappyClawApiError.ServerError -> " HTTP ${e.status}"
                    is HappyClawApiError.Unauthorized -> " HTTP 401"
                    else -> ""
                }
                failures += "$name$status"
                log("[E2E] $name failed$status")
            }
            null
        } catch (_: AssertionError) {
            failures += name
            log("[E2E] $name failed (assertion)")
            null
        }
    }

    fun assertNoFailures() = assertTrue("E2E failures: ${failures.joinToString(", ")}", failures.isEmpty())
}

internal suspend fun <T> firstPopulatedSession(
    candidates: List<T>,
    checks: LiveEndpointChecks,
    fetch: suspend (T) -> HappyClawApiClient.MessagesPage,
): Pair<T, HappyClawApiClient.MessagesPage>? {
    for (candidate in candidates.take(5)) {
        val page = checks.endpoint("fetchMessagesPage") { fetch(candidate) }
        if (page != null && page.messages.isNotEmpty()) return candidate to page
    }
    return null
}
