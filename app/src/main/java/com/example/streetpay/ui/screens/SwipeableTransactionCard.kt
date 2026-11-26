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
import com.example.streetpay.ui.gestures.DoubleSwipeDetector
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Card interactions:
 *  - swipe sideways twice within 3 seconds: mark as seen (never un-sees);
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
    val swipeDetector = remember(transaction.id) { DoubleSwipeDetector() }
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
                        if (abs(offsetX.value) >= swipeThreshold &&
                            swipeDetector.onSwipe(SystemClock.elapsedRealtime()) &&
                            !transaction.isSeen
                        ) {
                            onSetSeen(transaction, true)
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
