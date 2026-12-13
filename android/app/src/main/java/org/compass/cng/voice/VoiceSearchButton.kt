package org.compass.cng.voice

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.compass.cng.CompassApplication

@Composable
internal fun VoiceSearchButton(
    enabled: Boolean,
    onQuery: (String) -> Unit,
    onNotice: suspend (message: String, offerSettings: Boolean) -> Unit,
) {
    val application = LocalContext.current.applicationContext as? CompassApplication ?: return
    val controller = application.container.voiceSearch
    val state by controller.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val haptics = LocalHapticFeedback.current
    val deliver by rememberUpdatedState(onQuery)
    val notice by rememberUpdatedState(onNotice)
    var active by remember { mutableStateOf(false) }
    var listened by remember { mutableStateOf(false) }

    DisposableEffect(controller, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && active) {
                controller.cancel()
                active = false
                listened = false
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (active) controller.cancel()
        }
    }

    var pendingNotice by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    LaunchedEffect(active, state.phase, state.busy) {
        if (!active || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@LaunchedEffect
        if (state.phase == VoicePhase.LISTENING && !listened) {
            listened = true
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        } else if (state.phase != VoicePhase.LISTENING && listened) {
            listened = false
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        if (!state.busy && !controller.state.value.busy) {
            // Consume only the result of the capture started by this field.
            val result = controller.state.value
            controller.clearResult()
            active = false
            when (result.phase) {
                VoicePhase.SUCCESS -> deliver(result.text)
                VoicePhase.ERROR -> pendingNotice =
                    result.message to (result.errorCode in setOf("model_missing", "permission"))
                else -> Unit
            }
        }
    }

    LaunchedEffect(pendingNotice) {
        val (message, settings) = pendingNotice ?: return@LaunchedEffect
        notice(message, settings)
        pendingNotice = null
    }

    val listening = active && state.phase == VoicePhase.LISTENING
    val processing = active && state.busy && !listening
    IconButton(
        enabled = listening || (enabled && !state.busy),
        onClick = {
            if (listening) {
                controller.finishSpeech()
            } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                keyboard?.hide()
                focus.clearFocus(force = true)
                active = controller.start()
            }
        },
    ) {
        when {
            listening -> ListeningMicrophone(state.level)
            processing -> CircularProgressIndicator(
                modifier = Modifier.size(22.dp).semantics { contentDescription = "Trascrizione in corso" },
                strokeWidth = 2.dp,
            )
            else -> Icon(Icons.Default.Mic, contentDescription = "Avvia ricerca vocale")
        }
    }
}

@Composable
private fun ListeningMicrophone(level: Float) {
    val transition = rememberInfiniteTransition(label = "ascolto")
    val pulse by transition.animateFloat(
        initialValue = .60f,
        targetValue = .78f,
        animationSpec = infiniteRepeatable(tween(620), RepeatMode.Reverse),
        label = "alone",
    )
    val intensity by animateFloatAsState(level, tween(90), label = "intensità")
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(42.dp)) {
        drawCircle(color.copy(alpha = .18f + .18f * intensity), radius = size.minDimension / 2 *
            (pulse + .22f * intensity))
    }
    Icon(Icons.Default.Stop, contentDescription = "Termina registrazione", tint = color)
}
