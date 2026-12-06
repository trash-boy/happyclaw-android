package io.happyclaw.android

import io.happyclaw.kit.CredentialLoginEvent
import org.junit.Assert.*
import org.junit.Test

class LoginPromptTest {
    @Test fun inputKindsFollowProtocolAndOnlySmsCodesOfferOtpAutofill() {
        fun prompt(id: String, kind: String) = CredentialLoginEvent("prompt", 1, id = id, kind = kind)
        assertEquals(LoginInput.Phone, loginInput(prompt("phone", "text")))
        for (id in listOf("sms_code", "verify_code")) {
            assertEquals(LoginInput.Code, loginInput(prompt(id, "code")))
            assertTrue(offersSmsAutofill(prompt(id, "code")))
            assertFalse(offersSmsAutofill(prompt(id, "text")))
        }
        assertEquals(LoginInput.Cookie, loginInput(prompt("cookie", "password")))
        assertEquals(LoginInput.Password, loginInput(prompt("other", "password")))
        assertEquals(LoginInput.Text, loginInput(prompt("other", "text")))
        assertEquals(LoginInput.Code, loginInput(prompt("captcha", "code")))
        assertFalse(offersSmsAutofill(prompt("captcha", "code")))
    }
    @Test fun phoneEchoesAreMaskedBeforeAndAfterSubmitting() {
        val state = VaultLoginState("a", "s").reduce(CredentialLoginEvent("status", 1, message = "已发送到 13800008000"))
        assertEquals(listOf("已发送到 138****8000"), state.statuses)
        assertEquals("[已隐藏]", maskLoginPhone("123"))
        assertEquals("+86 138****8000", maskLoginPhones("+86 13800008000"))
    }
}
