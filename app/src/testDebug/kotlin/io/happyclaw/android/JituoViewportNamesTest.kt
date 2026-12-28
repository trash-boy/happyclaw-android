package io.happyclaw.android

import java.text.MessageFormat
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runners.Parameterized

class JituoViewportNamesTest {
    @Test fun allGoldenNamesAreStableAcrossNumberFormats() {
        val cases = JituoViewportSnapshotTest.cases()
        val method = JituoViewportSnapshotTest::class.java.getMethod("cases")
        val pattern = requireNotNull(method.getAnnotation(Parameterized.Parameters::class.java)) {
            "Jituo viewport cases must declare @Parameterized.Parameters"
        }.name
        val expected = setOf(
            "1,280x720-dark=false-ime=0", "1,280x720-dark=false-ime=300",
            "1,280x720-dark=true-ime=0", "1,280x720-dark=true-ime=300",
            "520x720-dark=false-ime=0", "520x720-dark=false-ime=300",
            "520x720-dark=true-ime=0", "520x720-dark=true-ime=300",
            "1,280x800-dark=false-ime=0", "1,280x800-dark=true-ime=0",
            "1,440x900-dark=false-ime=0", "1,440x900-dark=true-ime=0",
        )
        assertEquals(expected.size, cases.size)
        // Exercise comma, period, narrow space and non-ASCII digits without changing JVM defaults.
        for (locale in listOf(Locale.US, Locale.GERMANY, Locale.FRANCE, Locale.forLanguageTag("ar-EG"))) {
            val formatter = MessageFormat(pattern, locale)
            val names = cases.map { formatter.format(arrayOf(it)) }
            assertEquals(locale.toString(), expected, names.toSet())
        }
    }
}
