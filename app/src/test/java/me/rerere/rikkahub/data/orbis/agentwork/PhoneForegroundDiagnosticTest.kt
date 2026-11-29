package me.rerere.rikkahub.data.orbis.agentwork

import org.junit.Assert.*
import org.junit.Test

class PhoneForegroundDiagnosticTest {
    @Test fun grantedTargetDoesNotAuthorizeChangedForegroundOrSystemDialog() {
        val allowed=setOf("com.flomo.app");val host="org.orbis.agent.dev"
        PhoneControlPolicy.requireAllowedPackage("com.flomo.app",allowed,host,"read")
        for(pkg in listOf("com.other.app","com.android.permissioncontroller",host)) {
            val error=runCatching {PhoneControlPolicy.requireAllowedPackage(pkg,allowed,host,"before_click")}.exceptionOrNull() as PhoneAppNotAllowed
            assertEquals("phone_app_not_allowed",error.message);assertEquals(pkg,error.actualPackage);assertEquals("before_click",error.phase)
            assertEquals(pkg!="com.other.app",error.restricted)
        }
        assertTrue(runCatching {PhoneControlPolicy.requireAllowedPackage("com.android.settings",allowed+"com.android.settings",host,"read")}.isFailure)
    }
}
