package com.dromav.app.auth

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.dromav.app.DromavApplication
import com.dromav.app.ui.settings.SettingsGroup
import com.dromav.app.ui.settings.SettingsBody
import com.dromav.app.ui.settings.SettingsNote
import com.dromav.app.ui.settings.SettingsRow
import com.dromav.app.ui.theme.DromavButton
import com.dromav.app.ui.theme.DromavOutlinedButton

@Composable
fun OidcConnectionContent(onContinue: () -> Unit) {
    val session = (LocalContext.current.applicationContext as DromavApplication).container.oidcSession
    val account by session.activeAccount.collectAsState()
    androidx.compose.runtime.LaunchedEffect(session) { session.restoreIfNeeded() }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    fun action(block: suspend () -> Unit) {
        scope.launch {
            busy = true
            message = ""
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: LoginFailure) {
                message = failure.message.orEmpty()
            } catch (_: android.content.ActivityNotFoundException) {
                message = "Nessun browser compatibile disponibile. Abilita un browser e riprova."
            } catch (_: Exception) {
                message = "Impossibile completare la sessione Dromav sul telefono."
            } finally {
                busy = false
            }
        }
    }
    fun complete(result: androidx.activity.result.ActivityResult) {
        val intent = result.data
        if (intent != null && (result.resultCode == Activity.RESULT_OK ||
                net.openid.appauth.AuthorizationException.fromIntent(intent) != null)) {
            action { session.finishLogin(intent); onContinue() }
        } else message = "Accesso interrotto nel browser."
    }
    val onlineLogin = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult(), ::complete)
    val login = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.data?.let(session::retryWithoutOfflineScope) == true) {
            action { onlineLogin.launch(session.loginIntent(requestOffline = false)) }
        } else complete(result)
    }
    val logout = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {}
    SettingsBody {
        SettingsGroup {
            SettingsRow(if (account == null) "Accedi a Dromav" else "Account connesso",
                icon = Icons.Rounded.CloudQueue)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (account == null) {
            DromavButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                action {
                    session.restoreIfNeeded()
                    if (session.subject() == null) login.launch(session.loginIntent()) else onContinue()
                }
            }) { Text("Accedi con il browser") }
        } else {
            DromavButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = onContinue) {
                Text("Continua")
            }
            DromavOutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                action { session.logout()?.let { logout.launch(it) } }
            }) { Text("Esci dall’account") }
        }
        if (message.isNotEmpty()) { SettingsNote(message) }
    }
}
