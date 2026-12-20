package me.mallows.komado

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// Android 12以降のToastは2行で切れるため、対処方法まで読めるようSnackbarで伝える。
internal class ScreenMessages(private val scope: CoroutineScope) {
    val host = SnackbarHostState()

    fun show(text: String, long: Boolean = false) {
        scope.launch {
            host.currentSnackbarData?.dismiss()
            host.showSnackbar(text, withDismissAction = long,
                duration = if (long) SnackbarDuration.Long else SnackbarDuration.Short)
        }
    }
}

internal val LocalScreenMessages = staticCompositionLocalOf<ScreenMessages?> { null }

@Composable
internal fun ScreenMessageHost(modifier: Modifier = Modifier) {
    LocalScreenMessages.current?.let { SnackbarHost(it.host, modifier) }
}
