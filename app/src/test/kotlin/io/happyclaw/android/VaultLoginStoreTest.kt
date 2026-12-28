package io.happyclaw.android

import io.happyclaw.kit.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VaultLoginStoreTest {
    private val app = CredentialApp("a", "Tools", "tools", login_helper = CredentialLoginHelper())
    private class Service(val initial: CredentialApp, val onCancel: suspend () -> Unit = {}) : VaultService {
        val pages = Channel<CredentialLoginPage>(Channel.UNLIMITED)
        val cursors = mutableListOf<Long>()
        val cancellations = mutableListOf<Pair<String, String>>()
        val cancelled get() = cancellations.isNotEmpty()
        var sessionId = "session"
        var method: String? = null
        var starts = 0; var answered: Pair<String, String>? = null
        override suspend fun credentialApp(id: String) = initial.copy(expires_at = "2030-01-01T00:00:00Z", entries = listOf(
            CredentialEntry("cookie", "cookie", expires_at = "2031-01-01T00:00:00Z"),
            CredentialEntry("other", "OTHER", expires_at = "2030-01-01T00:00:00Z")))
        override suspend fun startLogin(app: String, method: String?): String { starts++; this.method = method; return sessionId }
        override suspend fun pollLogin(app: String, session: String, after: Long): CredentialLoginPage { cursors += after; return pages.receive() }
        override suspend fun answerLogin(app: String, session: String, id: String, value: String) { answered = id to value }
        override suspend fun cancelLogin(app: String, session: String) {
            cancellations += app to session
            onCancel()
        }
    }
    private val methods = listOf(CredentialLoginMethod("sms", "短信验证码"), CredentialLoginMethod("qrcode", "扫码"), CredentialLoginMethod("cookie", "粘贴 Cookie"))
    @Test fun pickerRequiresConfirmationAndSendsOnlyConfiguredIdThenRetryReturnsToPicker() = runTest {
        val initial = app.copy(login_helper = CredentialLoginHelper(methods = methods))
        val api = Service(initial)
        val preferences = MemoryLoginMethodRepository()
        val store = VaultStore(api, backgroundScope, loginMethods = preferences)
        store.select(initial); runCurrent(); store.startLogin(); runCurrent()
        assertTrue(store.state.value.login!!.choosingMethod)
        assertEquals(methods, store.state.value.login!!.methods)
        assertEquals("sms", store.state.value.login!!.selectedMethod)
        assertEquals(0, api.starts)
        store.selectLoginMethod("unknown"); assertEquals("sms", store.state.value.login!!.selectedMethod)
        store.selectLoginMethod("cookie"); store.confirmLoginMethod(); runCurrent()
        assertEquals("cookie", api.method); assertEquals(1, api.starts)
        assertFalse(store.state.value.login!!.choosingMethod)
        assertEquals("cookie", preferences.lastMethod("", "a"))
        store.confirmLoginMethod(); runCurrent(); assertEquals(1, api.starts)
        api.pages.send(CredentialLoginPage(listOf(CredentialLoginEvent("error", 1, message = "失败", code = "RISK_CONTROL", hint = "请选择其他方式")), 1, true)); runCurrent()
        store.retryLogin(); runCurrent()
        assertTrue(store.state.value.login!!.choosingMethod); assertEquals(1, api.starts)
        assertEquals("cookie", store.state.value.login!!.selectedMethod)
        assertNull(store.state.value.login!!.errorCode); assertNull(store.state.value.login!!.errorHint)
        store.selectLoginMethod("sms"); store.confirmLoginMethod(); runCurrent()
        assertEquals("sms", api.method); assertEquals(2, api.starts)
        store.close()
    }
    @Test fun savedMethodsSurviveStoreRecreationAndRemovedChoicesFallBackPerApp() = runTest {
        val preferences = MemoryLoginMethodRepository()
        preferences.saveMethod("owner", "a", "qrcode")
        preferences.saveMethod("owner", "other", "cookie")
        for ((owner, available, expected) in listOf(
            Triple("owner", methods, "qrcode"), Triple("owner", methods.filterNot { it.id == "qrcode" }, "sms"),
            Triple("other-owner", methods, "sms"))) {
            val initial = app.copy(login_helper = CredentialLoginHelper(methods = available))
            val api = Service(initial); val store = VaultStore(api, backgroundScope, loginMethods = preferences, loginMethodOwner = owner)
            store.select(initial); runCurrent(); store.startLogin(); runCurrent()
            assertEquals(expected, store.state.value.login!!.selectedMethod); assertEquals(0, api.starts)
            store.dismissLogin(); assertNull(store.state.value.login); assertFalse(api.cancelled)
            store.close()
        }
    }
    @Test fun failedStartDoesNotRememberAnUnusedMethodAndRetryOffersPicker() = runTest {
        val initial = app.copy(login_helper = CredentialLoginHelper(methods = methods))
        val preferences = MemoryLoginMethodRepository()
        val api = object : VaultService {
            override suspend fun credentialApp(id: String) = initial
            override suspend fun startLogin(app: String, method: String?): String = throw java.io.IOException()
        }
        val store = VaultStore(api, backgroundScope, loginMethods = preferences)
        store.select(initial); runCurrent(); store.startLogin(); runCurrent()
        store.selectLoginMethod("cookie"); store.confirmLoginMethod(); runCurrent()
        assertTrue(store.state.value.loginNetworkError); assertNull(preferences.lastMethod("", "a"))
        store.retryLogin(); runCurrent(); assertTrue(store.state.value.login!!.choosingMethod)
        assertFalse(store.state.value.loginNetworkError); store.close()
    }
    @Test fun promptKindsSubmitWithoutRetainingAnswersAndMaskEchoedStatusAndErrors() = runTest {
        val api = Service(app); val store = VaultStore(api, backgroundScope)
        store.select(app); runCurrent(); store.startLogin(); runCurrent()
        var seq = 0L
        fun push(event: CredentialLoginEvent) = store.handle(HappyClawSocketEvent.CredentialLogin("a", "session", event))
        val cases = listOf(Triple("phone", "text", "13800008000"), Triple("sms_code", "code", "123456"),
            Triple("verify_code", "code", "654321"), Triple("cookie", "password", "synthetic-cookie-value"))
        for ((id, kind, value) in cases) {
            push(CredentialLoginEvent("prompt", ++seq, id = id, kind = kind, label = id))
            assertFalse(store.state.value.login!!.submitted)
            store.answerLogin(id, value); runCurrent()
            assertEquals(id to value, api.answered)
            assertTrue(store.state.value.login!!.prompts.isEmpty()); assertTrue(store.state.value.login!!.submitted)
            push(CredentialLoginEvent("status", ++seq, message = "已收到 $value"))
            assertFalse(store.state.value.toString().contains(value))
        }
        assertTrue(store.state.value.login!!.statuses.first().contains("138****8000"))
        push(CredentialLoginEvent("error", ++seq, message = "失败 synthetic-cookie-value", code = "FAILED", hint = "13800008000 654321"))
        assertFalse(store.state.value.login!!.submitted)
        for ((_, _, value) in cases) assertFalse(store.state.value.toString().contains(value))
        store.close()
    }
    @Test fun retryActiveSessionCancelsBeforeSelectingAnotherMethod() = runTest {
        val initial = app.copy(login_helper = CredentialLoginHelper(methods = methods))
        val api = Service(initial); val store = VaultStore(api, backgroundScope)
        store.select(initial); runCurrent(); store.startLogin(); runCurrent(); store.confirmLoginMethod(); runCurrent()
        store.retryLogin(); runCurrent()
        assertTrue(api.cancelled); assertTrue(store.state.value.login!!.choosingMethod); assertEquals(1, api.starts)
        store.close()
    }
    @Test fun offlineCancelClearsNetworkErrorAndStopsPollBackoff() = runTest {
        val api = Service(app) { throw java.io.IOException("offline") }
        var polls = 0
        val offline = object : VaultService by api {
            override suspend fun pollLogin(app: String, session: String, after: Long): CredentialLoginPage {
                polls++
                throw java.io.IOException("offline")
            }
        }
        val store = VaultStore(offline, backgroundScope)
        store.select(app); runCurrent(); store.startLogin(); runCurrent()
        assertTrue(store.state.value.loginNetworkError)
        store.cancelLogin(); runCurrent()
        assertNull(store.state.value.login)
        assertFalse(store.state.value.loginWorking); assertFalse(store.state.value.loginNetworkError)
        assertNull(store.state.value.error); assertEquals(app.id, store.state.value.selected?.id)
        advanceTimeBy(6_000); runCurrent()
        assertEquals(1, polls); assertEquals(listOf("a" to "session"), api.cancellations)
        store.close()
    }
    @Test fun delayed404CancelExitsImmediatelyAndCannotAffectNewLogin() = runTest {
        val release = CompletableDeferred<Unit>()
        val api = Service(app) {
            release.await()
            throw HappyClawApiError.ServerError(404, "Session not found")
        }
        val store = VaultStore(api, backgroundScope)
        store.select(app); runCurrent(); store.startLogin(); runCurrent()
        val cleanup = store.cancelLogin()
        assertNull(store.state.value.login)
        store.cancelLogin(); runCurrent()
        assertTrue(cleanup.isActive); assertFalse(store.state.value.loginWorking)
        assertEquals(listOf("a" to "session"), api.cancellations)
        api.sessionId = "new"
        store.startLogin(); runCurrent()
        api.pages.send(CredentialLoginPage(listOf(CredentialLoginEvent("status", 1, message = "Ready")), 1))
        runCurrent()
        assertEquals(listOf("Ready"), store.state.value.login!!.statuses)
        release.complete(Unit); runCurrent()
        assertTrue(cleanup.isCompleted); assertFalse(cleanup.isCancelled)
        assertEquals("new", store.state.value.login?.sessionId)
        assertFalse(store.state.value.loginNetworkError); assertFalse(store.state.value.loginUnsupported)
        store.close()
    }
    @Test fun backDuringAnswerCancelsWorkAndLateCompletionCannotRemoveNewPrompt() = runTest {
        val api = Service(app) { throw HappyClawApiError.ServerError(404, "Session not found") }
        val service = object : VaultService by api {
            override suspend fun answerLogin(app: String, session: String, id: String, value: String) {
                withContext(NonCancellable) { delay(1_000) }
            }
        }
        val store = VaultStore(service, backgroundScope)
        store.select(app); runCurrent(); store.startLogin(); runCurrent()
        val prompt = CredentialLoginEvent("prompt", 1, id = "sms", kind = "code")
        store.handle(HappyClawSocketEvent.CredentialLogin("a", "session", prompt))
        val answer = store.answerLogin("sms", "test-code"); runCurrent()
        assertTrue(store.state.value.loginWorking)
        store.cancelLogin(); runCurrent()
        assertTrue(answer.isCancelled); assertNull(store.state.value.login)
        assertFalse(store.state.value.loginWorking); assertFalse(store.state.value.loginNetworkError)
        assertEquals(listOf("a" to "session"), api.cancellations)
        api.sessionId = "new"
        store.startLogin(); runCurrent()
        store.handle(HappyClawSocketEvent.CredentialLogin("a", "new", prompt))
        advanceTimeBy(1_000); runCurrent()
        assertTrue(answer.isCompleted); assertEquals(listOf(prompt), store.state.value.login!!.prompts)
        assertFalse(store.state.value.login!!.submitted)
        store.close()
    }
    @Test fun cancelSkipsRemoteForDemoAndFinishedSessions() = runTest {
        val api = Service(app)
        for (demo in listOf(true, false)) {
            val store = VaultStore(api, backgroundScope, demo = demo)
            store.select(app); runCurrent(); store.startLogin(); runCurrent()
            assertNotNull(store.state.value.login?.sessionId)
            if (!demo) {
                store.handle(HappyClawSocketEvent.CredentialLogin("a", "session", CredentialLoginEvent("error", 1, code = "EXPIRED")))
                assertTrue(store.state.value.login!!.done)
            }
            store.cancelLogin(); runCurrent()
            assertNull(store.state.value.login); assertFalse(api.cancelled)
            store.close()
        }
    }
    @Test fun remoteCancellationExceptionPropagatesAfterLocalExit() = runTest {
        val api = Service(app) { throw CancellationException("cancelled") }
        val store = VaultStore(api, backgroundScope)
        store.select(app); runCurrent(); store.startLogin(); runCurrent()
        val cleanup = store.cancelLogin(); runCurrent()
        assertTrue(cleanup.isCancelled); assertNull(store.state.value.login)
        assertFalse(store.state.value.loginNetworkError)
        store.close()
    }
    @Test fun retryAfterCancel404StartsFreshSessionAndIgnoresOldEvents() = runTest {
        val api = Service(app) { throw HappyClawApiError.ServerError(404, "Session not found") }
        val store = VaultStore(api, backgroundScope)
        store.select(app); runCurrent(); store.startLogin(); runCurrent()
        val prompt = CredentialLoginEvent("prompt", 1, id = "sms", kind = "code")
        store.handle(HappyClawSocketEvent.CredentialLogin("a", "session", prompt))
        store.answerLogin("sms", "test-code"); runCurrent()
        api.sessionId = "new"
        store.retryLogin(); runCurrent()
        assertEquals(listOf("a" to "session"), api.cancellations); assertEquals(2, api.starts)
        assertEquals(VaultLoginState("a", "new"), store.state.value.login)
        assertFalse(store.state.value.loginNetworkError); assertFalse(store.state.value.loginWorking)
        assertEquals(listOf(0L, 0L), api.cursors)
        store.handle(HappyClawSocketEvent.CredentialLogin("a", "session", prompt))
        assertTrue(store.state.value.login!!.prompts.isEmpty())
        store.handle(HappyClawSocketEvent.CredentialLogin("a", "new", CredentialLoginEvent("status", 1, message = "test-code")))
        assertEquals(listOf("test-code"), store.state.value.login!!.statuses)
        store.close()
    }
    @Test fun retryAfterCancel404KeepsMethodAndWaitsForConfirmation() = runTest {
        val initial = app.copy(login_helper = CredentialLoginHelper(methods = methods))
        val api = Service(initial) { throw HappyClawApiError.ServerError(404, "Session not found") }
        val store = VaultStore(api, backgroundScope)
        store.select(initial); runCurrent(); store.startLogin(); runCurrent()
        store.selectLoginMethod("cookie"); store.confirmLoginMethod(); runCurrent()
        store.retryLogin(); runCurrent()
        assertTrue(store.state.value.login!!.choosingMethod); assertEquals("cookie", store.state.value.login!!.selectedMethod)
        assertFalse(store.state.value.loginNetworkError); assertEquals(1, api.starts)
        store.cancelLogin(); runCurrent()
        assertNull(store.state.value.login); assertEquals(listOf("a" to "session"), api.cancellations)
        store.close()
    }
    @Test fun retryOnOtherCancelFailureDoesNotStartACompetingSession() = runTest {
        val api = Service(app) { throw HappyClawApiError.ServerError(500, "Failed") }
        val store = VaultStore(api, backgroundScope)
        store.select(app); runCurrent(); store.startLogin(); runCurrent()
        store.retryLogin(); runCurrent()
        assertEquals(1, api.starts); assertTrue(store.state.value.loginNetworkError)
        assertEquals("session", store.state.value.login?.sessionId)
        store.cancelLogin(); runCurrent()
        assertNull(store.state.value.login); assertFalse(store.state.value.loginNetworkError)
        store.close()
    }
    @Test fun statusQrPromptAnswerResultAndDuplicatePush() = runTest {
        val api = Service(app); val store = VaultStore(api, backgroundScope)
        store.select(app); runCurrent(); store.startLogin(); runCurrent()
        api.pages.send(CredentialLoginPage(listOf(CredentialLoginEvent("status", 1, message = "Connecting"), CredentialLoginEvent("qr", 2, data = "DEMO")), 2))
        runCurrent()
        assertEquals("DEMO", store.state.value.login!!.qr!!.data)
        val prompt = CredentialLoginEvent("prompt", 3, id = "sms", kind = "code", label = "短信验证码")
        store.handle(HappyClawSocketEvent.CredentialLogin("other", "session", prompt))
        assertTrue(store.state.value.login!!.prompts.isEmpty())
        store.handle(HappyClawSocketEvent.CredentialLogin("a", "session", prompt))
        store.handle(HappyClawSocketEvent.CredentialLogin("a", "session", prompt))
        assertEquals(1, store.state.value.login!!.prompts.size)
        store.answerLogin("sms", "test-code"); runCurrent()
        assertEquals("sms" to "test-code", api.answered)
        assertTrue(store.state.value.login!!.prompts.isEmpty())
        assertFalse(store.state.value.toString().contains("test-code"))
        store.handle(HappyClawSocketEvent.CredentialLogin("a", "session", CredentialLoginEvent("result", 4, keys = listOf("cookie"))))
        runCurrent()
        assertEquals(listOf("cookie"), store.state.value.login!!.result)
        assertNull(store.state.value.login!!.qr)
        assertEquals("2030-01-01T00:00:00Z", store.state.value.selected!!.expires_at)
        assertEquals("2031-01-01T00:00:00Z", store.state.value.login!!.expiresAt)
        store.dismissLogin(); assertNull(store.state.value.login); store.close()
    }
    @Test fun pendingStartCannotLoseSessionOnBack() = runTest {
        val pending = CompletableDeferred<String>()
        val api = object : VaultService {
            override suspend fun credentialApp(id: String) = app
            override suspend fun startLogin(app: String, method: String?) = pending.await()
            override suspend fun pollLogin(app: String, session: String, after: Long): CredentialLoginPage = awaitCancellation()
        }
        val store = VaultStore(api, backgroundScope); store.select(app); runCurrent(); store.startLogin(); runCurrent()
        store.dismissLogin(); assertNotNull(store.state.value.login)
        pending.complete("session"); runCurrent()
        assertEquals("session", store.state.value.login!!.sessionId); store.close()
    }
    @Test fun helperErrorRetriesAndCancelUsesSameSession() = runTest {
        val api = Service(app); val store = VaultStore(api, backgroundScope)
        store.select(app); runCurrent(); store.startLogin(); runCurrent()
        api.pages.send(CredentialLoginPage(listOf(CredentialLoginEvent("error", 1, message = "扫码已超时", code = "LOGIN_TIMEOUT", hint = "请重新扫码")), 1, true)); runCurrent()
        assertEquals("扫码已超时", store.state.value.login!!.error)
        assertEquals("LOGIN_TIMEOUT", store.state.value.login!!.errorCode)
        assertEquals("请重新扫码", store.state.value.login!!.errorHint)
        store.retryLogin(); runCurrent(); assertEquals(2, api.starts)
        assertNull(store.state.value.login!!.errorHint); assertNull(store.state.value.login!!.errorCode)
        store.cancelLogin(); runCurrent(); assertTrue(api.cancelled); assertNull(store.state.value.login)
        store.close()
    }
    @Test fun temporaryWindowFocusLossLeavesLoginAndPollingIntact() = runTest {
        val api = Service(app)
        val store = VaultStore(api, backgroundScope)
        store.select(app); store.onWindowFocusChanged(true); runCurrent()
        store.startLogin(); runCurrent()
        store.onWindowFocusChanged(false)
        api.pages.send(CredentialLoginPage(listOf(CredentialLoginEvent("prompt", 1, id = "sms", kind = "code")), 1))
        runCurrent()
        assertEquals("sms", store.state.value.login!!.prompts.single().id)
        store.onWindowFocusChanged(true)
        assertEquals("session", store.state.value.login!!.sessionId)
        assertEquals(listOf(0L), api.cursors)
        assertEquals(1, api.starts)
        assertFalse(api.cancelled)
        store.answerLogin("sms", "123456"); runCurrent()
        assertEquals("sms" to "123456", api.answered)
        assertTrue(store.state.value.login!!.submitted)
        store.close()
    }

    @Test fun backgroundAndRecreationKeepSessionAndReplayFromCursorWithoutAnswers() = runTest {
        val api = Service(app); val store = VaultStore(api, backgroundScope)
        store.select(app); runCurrent(); store.startLogin(); runCurrent()
        api.pages.send(CredentialLoginPage(listOf(CredentialLoginEvent("status", 1, message = "Waiting")), 1)); runCurrent()
        store.pauseLogin(); advanceTimeBy(30_000); runCurrent()
        assertEquals("session", store.state.value.login!!.sessionId)
        assertEquals(1, api.cursors.size)
        store.resumeLogin(); runCurrent()
        assertEquals(listOf(0L, 1L), api.cursors); assertEquals(1, api.starts)
        api.pages.send(CredentialLoginPage(listOf(CredentialLoginEvent("qr", 2, data = "RESUMED")), 2)); runCurrent()
        assertEquals("RESUMED", store.state.value.login!!.qr!!.data); store.close()
    }
    @Test fun outOfOrderPushRecoversWithRestAndDoesNotSkipPrompt() = runTest {
        val api = Service(app); val store = VaultStore(api, backgroundScope)
        store.select(app); runCurrent(); store.startLogin(); runCurrent()
        store.handle(HappyClawSocketEvent.Connected)
        store.handle(HappyClawSocketEvent.CredentialLogin("a", "session", CredentialLoginEvent("status", 2, message = "Later")))
        assertEquals(0L, store.state.value.login!!.seq)
        api.pages.send(CredentialLoginPage(listOf(CredentialLoginEvent("prompt", 1, id = "input", kind = "text"), CredentialLoginEvent("status", 2, message = "Later")), 2)); runCurrent()
        assertEquals("input", store.state.value.login!!.prompts.single().id)
        assertEquals(2L, store.state.value.login!!.seq); store.close()
    }
    @Test fun networkRecoveryAndExpiredSessionAllowRetry() = runTest {
        var attempts = 0
        val api = object : VaultService {
            override suspend fun credentialApp(id: String) = app
            override suspend fun startLogin(app: String, method: String?) = "session"
            override suspend fun pollLogin(app: String, session: String, after: Long): CredentialLoginPage {
                attempts++
                if (attempts == 1) throw java.io.IOException()
                throw HappyClawApiError.ServerError(404, "Credential not found")
            }
        }
        val store = VaultStore(api, backgroundScope); store.select(app); runCurrent(); store.startLogin(); runCurrent()
        assertTrue(store.state.value.loginNetworkError)
        advanceTimeBy(3_000); runCurrent()
        assertTrue(store.state.value.login!!.done); assertEquals("LOGIN_SESSION_ENDED", store.state.value.login!!.error)
        store.close()
    }
    @Test fun unsupportedSubfeaturesPreserveVaultAndConflictRefreshesEntries() = runTest {
        var edited = false
        val api = object : VaultService {
            override suspend fun credentialApp(id: String) = app.copy(entries = if (edited) listOf(CredentialEntry("new", "NEW")) else emptyList())
            override suspend fun credentialSources(app: String): List<CredentialSource> = throw HappyClawApiError.UnsupportedEndpoint(ServerCapability.credentialSources)
            override suspend fun startLogin(app: String, method: String?): String = throw HappyClawApiError.UnsupportedEndpoint(ServerCapability.credentialLogin)
            override suspend fun editCredential(app: String, id: String, value: String?, expose: Boolean, env: String?, expiryAlert: String?) { edited = true; throw HappyClawApiError.ServerError(409, "SOURCE_CHANGED", "SOURCE_CHANGED") }
        }
        val store = VaultStore(api, backgroundScope); store.select(app); runCurrent()
        assertTrue(store.state.value.sourcesUnsupported); assertFalse(store.state.value.unsupported)
        store.startLogin(); runCurrent(); assertTrue(store.state.value.loginUnsupported); assertFalse(store.state.value.unsupported)
        store.dismissLogin(); store.save(CredentialEntry("old", "OLD"), "OLD", "replacement", false, null); runCurrent()
        assertEquals("NEW", store.state.value.selected!!.entries.single().key)
        assertEquals(R.string.vault_source_changed, store.state.value.notice); store.close()
    }
    @Test fun failedManualSyncReloadsPersistedSourceError() = runTest {
        var failed = false
        val source = CredentialSource("s", "a", "credentials/demo.json", "json")
        val api = object : VaultService {
            override suspend fun credentialApp(id: String) = app
            override suspend fun credentialSources(app: String) = listOf(source.copy(last_error = if (failed) "SOURCE_PARSE_ERROR" else null))
            override suspend fun syncSource(app: String, source: String): CredentialSource { failed = true; throw HappyClawApiError.ServerError(400, "SOURCE_PARSE_ERROR") }
        }
        val store = VaultStore(api, backgroundScope); store.select(app); runCurrent(); store.sync(source); runCurrent()
        assertEquals("SOURCE_PARSE_ERROR", store.state.value.selected!!.sources.single().last_error)
        assertEquals(R.string.request_failed, store.state.value.error); store.close()
    }
    @Test fun demoLoginQrAndSmsAreOffline() = runTest {
        val store = VaultStore(object : VaultService {}, backgroundScope, demo = true)
        store.load(); runCurrent(); store.select(store.state.value.apps.first())
        store.sync(store.state.value.selected!!.sources.first()); runCurrent()
        assertNull(store.state.value.selected!!.sources.first().last_error)
        store.startLogin(); runCurrent()
        assertNotNull(store.state.value.login!!.qr)
        store.demoSms(); store.answerLogin("sms", "demo-code"); runCurrent()
        assertTrue(store.state.value.login!!.done); assertFalse(store.state.value.toString().contains("demo-code")); store.close()
    }
    @Test fun reducerIgnoresDuplicatesAndTerminalEventsClearChallenges() {
        val prompt = CredentialLoginEvent("prompt", 1, id = "choice", kind = "choice", options = listOf("A", "B"), image = "data:image/png;base64,DEMO")
        val initial = VaultLoginState("a", "s").reduce(prompt)
        assertEquals(initial, initial.reduce(prompt))
        val failed = initial.reduce(CredentialLoginEvent("error", 2, message = "FAILED"))
        assertTrue(failed.prompts.isEmpty()); assertNull(failed.qr)
        assertEquals(failed, failed.reduce(CredentialLoginEvent("result", 3, keys = listOf("cookie"))))
        val codeOnly = VaultLoginState("a", "s").reduce(CredentialLoginEvent("error", 1, code = "LOGIN_TIMEOUT", hint = " "))
        assertEquals("LOGIN_TIMEOUT", codeOnly.error); assertNull(codeOnly.errorHint)
    }
}
