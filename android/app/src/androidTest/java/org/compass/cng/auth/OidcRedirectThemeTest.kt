package org.compass.cng.auth

import android.content.ComponentName
import android.util.TypedValue
import androidx.test.platform.app.InstrumentationRegistry
import net.openid.appauth.RedirectUriReceiverActivity
import org.junit.Assert.assertTrue
import org.junit.Test

class OidcRedirectThemeTest {
    @Test fun installedCallbackActivityHasAppCompatWindowAttributes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val component = ComponentName(context, RedirectUriReceiverActivity::class.java)
        val info = context.packageManager.getActivityInfo(component, 0)
        val theme = context.resources.newTheme().apply { applyStyle(info.themeResource, true) }
        assertTrue(theme.resolveAttribute(androidx.appcompat.R.attr.windowActionBar, TypedValue(), true))
    }
}
