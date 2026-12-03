package org.compass.cng.auth

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.compass.cng.CompassApplication

@Composable
fun OidcConnectionContent(onContinue: () -> Unit) {
    val session = (LocalContext.current.applicationContext as CompassApplication).container.oidcSession
    val account by session.activeAccount.collectAsState()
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
            } catch (_: Exception) {
                message = "Operazione non riuscita. Controlla la connessione e riprova."
            } finally {
                busy = false
            }
        }
    }
    val login = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val intent = result.data
        if (result.resultCode == Activity.RESULT_OK && intent != null) {
            action { session.finishLogin(intent); onContinue() }
        }
    }
    val logout = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {}
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (account == null) "Accedi a Compass" else "Account connesso")
        if (account == null) {
            Button(enabled = !busy, onClick = { action { login.launch(session.loginIntent()) } }) {
                Text("Accedi con il browser")
            }
        } else {
            Button(enabled = !busy, onClick = onContinue) { Text("Continua") }
            Button(enabled = !busy, onClick = { action { session.logout()?.let { logout.launch(it) } } }) {
                Text("Esci dall’account")
            }
        }
        if (message.isNotEmpty()) Text(message)
    }
}
