package br.familia.e

import br.familia.e.data.PeerConnPhase
import br.familia.e.ui.FloatingVideoOverlay
import br.familia.e.ui.FloatingVideoStateController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingVideoStateControllerTest {

    @Test
    fun controlsAutoHide_isExactlyTwoSeconds() {
        assertEquals(2000L, FloatingVideoOverlay.CONTROLS_AUTO_HIDE_MS)
        assertEquals(1500L, FloatingVideoOverlay.CLOSE_CONFIRM_WINDOW_MS)
    }

    @Test
    fun enterAndExitWithoutVideoCall_neverShowsOverlay() {
        val controller = FloatingVideoStateController()
        controller.onForegroundChanged(true)
        controller.onForegroundChanged(false)
        assertFalse(controller.shouldShowOverlay())

        // Mesmo que exista algum track residual sem sessão ativa, nunca exibe
        controller.updateCallState(
            sessionId = 1L,
            hasActiveSession = false,
            isVideoCall = false,
            hasRemoteVideoTrack = true,
            phase = PeerConnPhase.IDLE
        )
        assertFalse(controller.shouldShowOverlay())
    }

    @Test
    fun audioOnlyCallOrScreenShare_neverShowsVideoOverlay() {
        val controller = FloatingVideoStateController()
        controller.onForegroundChanged(false)

        // Apenas chamada de áudio ativa (mesmo se receber flag indevida de track)
        controller.updateCallState(
            sessionId = 2L,
            hasActiveSession = true,
            isVideoCall = false,
            hasRemoteVideoTrack = true,
            phase = PeerConnPhase.CONNECTED
        )
        assertFalse(controller.shouldShowOverlay())

        // Entra e sai do E durante chamada de áudio: continua sem minivisor
        controller.onForegroundChanged(true)
        controller.onForegroundChanged(false)
        assertFalse(controller.shouldShowOverlay())
    }

    @Test
    fun backgroundFirstStart_showsOverlayImmediatelyForRealVideoCall() {
        val controller = FloatingVideoStateController()
        assertFalse(controller.isAppInForeground)
        assertFalse(controller.shouldShowOverlay())

        controller.updateCallState(
            sessionId = 3L,
            hasActiveSession = true,
            isVideoCall = true,
            hasRemoteVideoTrack = true,
            phase = PeerConnPhase.CONNECTED
        )
        assertTrue(controller.shouldShowOverlay())
    }

    @Test
    fun transientReconnect_keepsOverlayVisible_whileRealEndClosesImmediately() {
        val controller = FloatingVideoStateController()
        controller.onForegroundChanged(false)
        controller.updateCallState(
            sessionId = 4L,
            hasActiveSession = true,
            isVideoCall = true,
            hasRemoteVideoTrack = true,
            phase = PeerConnPhase.CONNECTED
        )
        assertTrue(controller.shouldShowOverlay())

        // Oscilação transitória de rede (RECONNECTING) NÃO fecha o minivisor
        controller.updateCallState(
            sessionId = 4L,
            hasActiveSession = true,
            isVideoCall = true,
            hasRemoteVideoTrack = true,
            phase = PeerConnPhase.RECONNECTING
        )
        assertTrue(controller.shouldShowOverlay())

        // Encerramento real por H (CLOSED) fecha imediatamente e limpa o estado
        controller.updateCallState(
            sessionId = 4L,
            hasActiveSession = true,
            isVideoCall = true,
            hasRemoteVideoTrack = true,
            phase = PeerConnPhase.CLOSED
        )
        assertFalse(controller.shouldShowOverlay())
        assertFalse(controller.hasActiveCallSession)
        assertEquals(0L, controller.activeSessionId)
    }

    @Test
    fun staleDoubleTapFromOldSession_doesNotAffectNewSession() {
        val controller = FloatingVideoStateController()
        controller.onForegroundChanged(false)
        controller.updateCallState(
            sessionId = 10L,
            hasActiveSession = true,
            isVideoCall = true,
            hasRemoteVideoTrack = true,
            phase = PeerConnPhase.CONNECTED
        )
        assertTrue(controller.shouldShowOverlay())

        // Nova sessão começa
        controller.updateCallState(
            sessionId = 11L,
            hasActiveSession = true,
            isVideoCall = true,
            hasRemoteVideoTrack = true,
            phase = PeerConnPhase.CONNECTED
        )
        assertTrue(controller.shouldShowOverlay())

        // Callback atrasado da sessão 10 NÃO fecha a sessão 11
        controller.onUserDismissedWithDoubleTap(10L)
        assertTrue(controller.shouldShowOverlay())

        // Fechamento legítimo da sessão 11 bloqueia reabertura até entrar e sair do E
        controller.onUserDismissedWithDoubleTap(11L)
        assertFalse(controller.shouldShowOverlay())
        controller.updateCallState(
            sessionId = 11L,
            hasActiveSession = true,
            isVideoCall = true,
            hasRemoteVideoTrack = true,
            phase = PeerConnPhase.CONNECTED
        )
        assertFalse(controller.shouldShowOverlay())

        controller.onForegroundChanged(true)
        assertFalse(controller.shouldShowOverlay())
        controller.onForegroundChanged(false)
        assertTrue(controller.shouldShowOverlay())
    }

    @Test
    fun leaveDuringVideoCall_showsOverlay_andReturnHidesIt() {
        val controller = FloatingVideoStateController()
        controller.onForegroundChanged(true)
        controller.updateCallState(
            sessionId = 5L,
            hasActiveSession = true,
            isVideoCall = true,
            hasRemoteVideoTrack = true,
            phase = PeerConnPhase.CONNECTED
        )
        assertFalse(controller.shouldShowOverlay())

        controller.onForegroundChanged(false)
        assertTrue(controller.shouldShowOverlay())

        controller.onForegroundChanged(true)
        assertFalse(controller.shouldShowOverlay())

        controller.onForegroundChanged(false)
        assertTrue(controller.shouldShowOverlay())
    }
}
