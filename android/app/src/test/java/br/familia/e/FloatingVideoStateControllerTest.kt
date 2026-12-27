package br.familia.e

import br.familia.e.ui.FloatingVideoStateController
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingVideoStateControllerTest {

    @Test
    fun leaveDuringVideoCall_showsOverlay_andReturnHidesIt() {
        val controller = FloatingVideoStateController()
        controller.onForegroundChanged(true)
        controller.onRemoteVideoChanged(true)
        assertFalse(controller.shouldShowOverlay())

        controller.onForegroundChanged(false)
        assertTrue(controller.shouldShowOverlay())

        controller.onForegroundChanged(true)
        assertFalse(controller.shouldShowOverlay())

        controller.onForegroundChanged(false)
        assertTrue(controller.shouldShowOverlay())
    }

    @Test
    fun doubleTapClose_blocksReopenUntilEnterAndLeaveAgain() {
        val controller = FloatingVideoStateController()
        controller.onForegroundChanged(true)
        controller.onRemoteVideoChanged(true)
        controller.onForegroundChanged(false)
        assertTrue(controller.shouldShowOverlay())

        controller.onUserDismissedWithDoubleTap()
        assertFalse(controller.shouldShowOverlay())

        // Callbacks, reconexões ou atualizações de vídeo NÃO podem reabrir o minivisor
        controller.onRemoteVideoChanged(true)
        controller.onForegroundChanged(false)
        assertFalse(controller.shouldShowOverlay())

        // Somente ao entrar novamente no E e sair novamente o minivisor reaparece
        controller.onForegroundChanged(true)
        assertFalse(controller.shouldShowOverlay())
        controller.onForegroundChanged(false)
        assertTrue(controller.shouldShowOverlay())
    }

    @Test
    fun callEnd_hidesOverlayAndResetsDismissState() {
        val controller = FloatingVideoStateController()
        controller.onForegroundChanged(false)
        controller.onRemoteVideoChanged(true)
        controller.onUserDismissedWithDoubleTap()
        assertFalse(controller.shouldShowOverlay())

        controller.onRemoteVideoChanged(false)
        assertFalse(controller.shouldShowOverlay())
        assertFalse(controller.dismissedForCurrentExit)
    }
}
