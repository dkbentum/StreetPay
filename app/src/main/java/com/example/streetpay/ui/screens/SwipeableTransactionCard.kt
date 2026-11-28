package com.example.streetpay.ui.screens

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.example.streetpay.data.TransactionEntity
import com.example.streetpay.tts.TapCounter
import com.example.streetpay.ui.gestures.SwipeCounter
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Card interactions:
 *  - unseen card: swipe sideways 2 times within 3 seconds to mark it seen (grey);
 *  - seen card: swipe 4 times within 5 seconds to mark it unseen (green) again;
 *  - triple-tap (3 taps within 0.6 s): read the transaction aloud;
 *  - long-press: menu with "Mark as unseen" / "Mark as seen" and "Read aloud".
 */
@Composable
fun SwipeableTransactionCard(
    transaction: TransactionEntity,
    isSelected: Boolean,
    onSetSeen: (TransactionEntity, Boolean) -> Unit,
    onSpeak: (TransactionEntity) -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    val offsetX = remember { Animatable(0f) }
    val screenWidthPx = with(LocalDensity.current) { LocalConfiguration.current.screenWidthDp.dp.toPx() }
    val swipeThreshold = screenWidthPx * 0.3f
    // A fresh counter whenever the card changes state, so swipes never carry over.
    val swipeCounter = remember(transaction.id, transaction.isSeen) { SwipeCounter.forCard(transaction.isSeen) }
    val required = if (transaction.isSeen) SwipeCounter.TO_UNSEEN else SwipeCounter.TO_SEEN
    val window = if (transaction.isSeen) SwipeCounter.TO_UNSEEN_WINDOW_MS else SwipeCounter.TO_SEEN_WINDOW_MS
    var progress by remember(transaction.id, transaction.isSeen) { mutableIntStateOf(0) }
    var progressTick by remember { mutableIntStateOf(0) }
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(progressTick) {
        if (progress > 0) { delay(window); progress = 0 }
    }
    var menuOpen by remember { mutableStateOf(false) }
    val tapCounter = remember(transaction.id) { TapCounter() }

    Box(
        modifier = Modifier
            .offset { IntOffset(offsetX.value.roundToInt(), 0) }
            .draggable(
                orientation = Orientation.Horizontal,
                state = rememberDraggableState { delta ->
                    coroutineScope.launch { offsetX.snapTo(offsetX.value + delta) }
                },
                onDragStopped = {
                    coroutineScope.launch {
                        if (abs(offsetX.value) >= swipeThreshold) {
                            val done = swipeCounter.onSwipe(SystemClock.elapsedRealtime())
                            if (done) {
                                progress = 0
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                onSetSeen(transaction, !transaction.isSeen)
                            } else {
                                progress = swipeCounter.count
                                progressTick++
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                        offsetX.animateTo(targetValue = 0f, animationSpec = spring())
                    }
                }
            )
    ) {
        TransactionCard(
            transaction = transaction,
            isSelected = isSelected,
            onLongPress = { menuOpen = true },
            onTap = { if (tapCounter.onTap(SystemClock.elapsedRealtime())) onSpeak(transaction) }
        )
        if (progress > 0) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.85f),
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 10.dp, end = 18.dp)
            ) {
                Text(
                    "$progress of $required" + if (transaction.isSeen) " to mark unseen" else " to mark seen",
                    color = MaterialTheme.colorScheme.inverseOnSurface,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            if (transaction.isSeen) {
                DropdownMenuItem(
                    text = { Text("Mark as unseen") },
                    leadingIcon = { Icon(Icons.Default.VisibilityOff, contentDescription = null) },
                    onClick = { menuOpen = false; onSetSeen(transaction, false) }
                )
            } else {
                DropdownMenuItem(
                    text = { Text("Mark as seen") },
                    leadingIcon = { Icon(Icons.Default.Visibility, contentDescription = null) },
                    onClick = { menuOpen = false; onSetSeen(transaction, true) }
                )
            }
            DropdownMenuItem(
                text = { Text("Read aloud") },
                leadingIcon = { Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null) },
                onClick = { menuOpen = false; onSpeak(transaction) }
            )
        }
    }
}
