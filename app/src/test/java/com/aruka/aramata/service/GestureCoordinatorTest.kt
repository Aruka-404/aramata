package com.aruka.aramata.service

import com.aruka.aramata.core.AdaptiveWinkDetector
import org.junit.Assert.assertEquals
import org.junit.Test

class GestureCoordinatorTest {

    private class RecordingCommandHandler : GestureCoordinator.CommandHandler {
        val commands = mutableListOf<GestureCoordinator.GestureCommand>()

        override fun onCommandRequested(
            command: GestureCoordinator.GestureCommand,
            timestampMs: Long
        ): Boolean {
            commands += command
            return true
        }
    }

    @Test
    fun blinkThenBlink_triggersClick() {
        val handler = RecordingCommandHandler()
        val coordinator = GestureCoordinator(commandHandler = handler)

        coordinator.onBlinkDetected(1_000L)
        coordinator.onBlinkDetected(1_320L)

        assertEquals(listOf(GestureCoordinator.GestureCommand.CLICK), handler.commands)
    }

    @Test
    fun blinkArm_ignoresWinkUntilClickExecutes() {
        val handler = RecordingCommandHandler()
        val coordinator = GestureCoordinator(commandHandler = handler)

        coordinator.onBlinkDetected(1_000L)
        coordinator.onWinkDetected(leftWink(1_120L), deliveryTimestampMs = 1_130L)
        coordinator.onBlinkDetected(1_360L)

        assertEquals(listOf(GestureCoordinator.GestureCommand.CLICK), handler.commands)
    }

    @Test
    fun recentWinkThenBlinkThenBlink_prefersClickOverNavigation() {
        val handler = RecordingCommandHandler()
        val coordinator = GestureCoordinator(commandHandler = handler)

        coordinator.onWinkDetected(leftWink(1_000L), deliveryTimestampMs = 1_010L)
        coordinator.onBlinkDetected(1_140L)
        coordinator.onBlinkDetected(1_480L)

        assertEquals(listOf(GestureCoordinator.GestureCommand.CLICK), handler.commands)
    }

    @Test
    fun leftWinkThenBlink_triggersRecents() {
        val handler = RecordingCommandHandler()
        val coordinator = GestureCoordinator(commandHandler = handler)

        coordinator.onWinkDetected(leftWink(1_000L), deliveryTimestampMs = 1_010L)
        coordinator.onBlinkDetected(1_320L)

        assertEquals(listOf(GestureCoordinator.GestureCommand.RECENTS), handler.commands)
    }

    @Test
    fun rightWinkThenBlink_triggersBack() {
        val handler = RecordingCommandHandler()
        val coordinator = GestureCoordinator(commandHandler = handler)

        coordinator.onWinkDetected(rightWink(1_000L), deliveryTimestampMs = 1_010L)
        coordinator.onBlinkDetected(1_320L)

        assertEquals(listOf(GestureCoordinator.GestureCommand.BACK), handler.commands)
    }

    @Test
    fun armedLeftThenRightWink_triggersHome() {
        val handler = RecordingCommandHandler()
        val coordinator = GestureCoordinator(commandHandler = handler)

        coordinator.onWinkDetected(leftWink(1_000L), deliveryTimestampMs = 1_010L)
        coordinator.onWinkDetected(rightWink(1_120L), deliveryTimestampMs = 1_130L)

        assertEquals(listOf(GestureCoordinator.GestureCommand.HOME), handler.commands)
    }

    @Test
    fun armedLeftThenLeftWink_triggersScrollUp() {
        val handler = RecordingCommandHandler()
        val coordinator = GestureCoordinator(commandHandler = handler)

        coordinator.onWinkDetected(leftWink(1_000L), deliveryTimestampMs = 1_010L)
        coordinator.onWinkDetected(leftWink(1_120L), deliveryTimestampMs = 1_130L)

        assertEquals(listOf(GestureCoordinator.GestureCommand.SCROLL_UP), handler.commands)
    }

    @Test
    fun armedRightThenRightWink_triggersScrollDown() {
        val handler = RecordingCommandHandler()
        val coordinator = GestureCoordinator(commandHandler = handler)

        coordinator.onWinkDetected(rightWink(1_000L), deliveryTimestampMs = 1_010L)
        coordinator.onWinkDetected(rightWink(1_120L), deliveryTimestampMs = 1_130L)

        assertEquals(listOf(GestureCoordinator.GestureCommand.SCROLL_DOWN), handler.commands)
    }

    @Test
    fun staleWinkOlderThanActiveNavigationSequence_isIgnored() {
        val handler = RecordingCommandHandler()
        val coordinator = GestureCoordinator(
            commandHandler = handler,
            maxWinkEventAgeMs = 1_000L
        )

        coordinator.onWinkDetected(leftWink(1_000L), deliveryTimestampMs = 1_010L)
        coordinator.onWinkDetected(rightWink(950L), deliveryTimestampMs = 1_050L)
        coordinator.onBlinkDetected(1_320L)

        assertEquals(listOf(GestureCoordinator.GestureCommand.RECENTS), handler.commands)
    }

    @Test
    fun defaultLatencyBudget_acceptsArmFriendlyDelayedWink() {
        val handler = RecordingCommandHandler()
        val coordinator = GestureCoordinator(commandHandler = handler)

        coordinator.onWinkDetected(leftWink(1_000L), deliveryTimestampMs = 1_800L)
        coordinator.onBlinkDetected(1_320L)

        assertEquals(listOf(GestureCoordinator.GestureCommand.RECENTS), handler.commands)
    }

    @Test
    fun defaultLatencyBudget_rejectsTooOldWink() {
        val handler = RecordingCommandHandler()
        val coordinator = GestureCoordinator(commandHandler = handler)

        coordinator.onWinkDetected(leftWink(1_000L), deliveryTimestampMs = 1_950L)
        coordinator.onBlinkDetected(1_120L)

        assertEquals(emptyList<GestureCoordinator.GestureCommand>(), handler.commands)
    }

    @Test
    fun trackingLost_resetsArmedSequenceBeforeNextBlink() {
        val handler = RecordingCommandHandler()
        val coordinator = GestureCoordinator(commandHandler = handler)

        coordinator.onWinkDetected(leftWink(1_000L), deliveryTimestampMs = 1_010L)
        coordinator.onTrackingLost("face metrics stale")
        coordinator.onBlinkDetected(1_120L)

        assertEquals(emptyList<GestureCoordinator.GestureCommand>(), handler.commands)
    }

    private fun leftWink(timestampMs: Long): AdaptiveWinkDetector.WinkResult {
        return AdaptiveWinkDetector.WinkResult(
            timestampMs = timestampMs,
            gesture = AdaptiveWinkDetector.WinkGesture.LEFT_WINK,
            faceDetected = true
        )
    }

    private fun rightWink(timestampMs: Long): AdaptiveWinkDetector.WinkResult {
        return AdaptiveWinkDetector.WinkResult(
            timestampMs = timestampMs,
            gesture = AdaptiveWinkDetector.WinkGesture.RIGHT_WINK,
            faceDetected = true
        )
    }
}
