package app.touchai.core.openui

import android.view.WindowManager
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

@Composable
fun ImagePreviewDialog(
    onDismissRequest: () -> Unit,
    backdrop: Color = Color.Black,
    content: @Composable (dismiss: () -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val onDismiss by rememberUpdatedState(onDismissRequest)
    var progress by remember { mutableFloatStateOf(0f) }
    var closing by remember { mutableStateOf(false) }
    var motion by remember { mutableStateOf<Job?>(null) }

    fun settle(dismiss: Boolean) {
        if (closing) return
        closing = dismiss
        motion?.cancel()
        val target = if (!dismiss) 0f else if (progress < 0f) -1f else 1f
        motion = scope.launch {
            animate(progress, target, animationSpec = tween(220)) { value, _ -> progress = value }
            if (dismiss) onDismiss()
        }
    }

    Dialog(onDismissRequest = { settle(true) }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val window = (LocalView.current.parent as DialogWindowProvider).window
        SideEffect { window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND) }
        Box(Modifier.fillMaxSize()
            .drawBehind { drawRect(backdrop, alpha = 1f - abs(progress)) }
            .pointerInput(Unit) {
                val threshold = 64.dp.toPx()
                var drag = Offset.Zero
                var origin = 0f
                var vertical = false
                detectDragGestures(
                    onDragStart = {
                        if (!closing) motion?.cancel()
                        origin = progress
                        drag = Offset.Zero
                    },
                    onDrag = { _, delta ->
                        if (drag == Offset.Zero) vertical = abs(delta.y) > abs(delta.x)
                        drag += delta
                        if (!closing && vertical) progress = (origin + drag.y / size.height).coerceIn(-1f, 1f)
                    },
                    onDragEnd = { settle(vertical && abs(drag.y) > abs(drag.x) && abs(progress) * size.height >= threshold) },
                    onDragCancel = { settle(false) },
                )
            }
        ) {
            Box(Modifier.fillMaxSize().graphicsLayer {
                translationY = progress * size.height
                alpha = 1f - abs(progress)
            }) { content { settle(true) } }
        }
    }
}
