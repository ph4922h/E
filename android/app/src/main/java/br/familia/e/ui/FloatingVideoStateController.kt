package br.familia.e.ui

import br.familia.e.data.PeerConnPhase

/**
 * Máquina de estados pura para o minivisor flutuante personalizado de vídeo.
 *
 * Regras obrigatórias:
 * - Nunca exibir sem uma chamada de VÍDEO realmente ativa (sessão WebRTC válida,
 *   tipo video_call, faixa de vídeo remoto válida e fase não encerrada/falha/ociosa).
 * - Chamada somente de áudio, transmissão de tela ou simples vínculo NUNCA habilitam o visor.
 * - Interrupções transitórias (CONNECTING / RECONNECTING) NÃO fecham o visor.
 * - Ao fechar pelo botão X (duplo toque), NÃO reabre automaticamente em callbacks,
 *   reconexões ou atualizações até o usuário ENTRAR no E e SAIR novamente.
 * - Ao encerrar a sessão/chamada de verdade, limpa tudo imediatamente.
 */
class FloatingVideoStateController {
    var isAppInForeground: Boolean = false
        private set
    var hasActiveCallSession: Boolean = false
        private set
    var isVideoCall: Boolean = false
        private set
    var hasRemoteVideo: Boolean = false
        private set
    var callPhase: PeerConnPhase = PeerConnPhase.IDLE
        private set
    var activeSessionId: Long = 0L
        private set
    var dismissedForCurrentExit: Boolean = false
        private set

    fun onForegroundChanged(inForeground: Boolean) {
        isAppInForeground = inForeground
        if (inForeground) {
            // Somente ao retornar para o app E o ciclo de fechamento manual é rearmado.
            dismissedForCurrentExit = false
        }
    }

    /**
     * Atualiza o estado real da chamada de vídeo vindo do coordenador/WebRTC.
     * Evita depender de um único booleano antigo que poderia permanecer verdadeiro após encerramento.
     */
    fun updateCallState(
        sessionId: Long,
        hasActiveSession: Boolean,
        isVideoCall: Boolean,
        hasRemoteVideoTrack: Boolean,
        phase: PeerConnPhase
    ) {
        val isNewSession = hasActiveSession && sessionId != activeSessionId
        val sessionEnded = !hasActiveSession ||
            !isVideoCall ||
            phase == PeerConnPhase.IDLE ||
            phase == PeerConnPhase.FAILED ||
            phase == PeerConnPhase.CLOSED

        if (isNewSession) {
            activeSessionId = sessionId
            dismissedForCurrentExit = false
        }

        this.hasActiveCallSession = hasActiveSession && !sessionEnded
        this.isVideoCall = isVideoCall && !sessionEnded
        this.hasRemoteVideo = hasRemoteVideoTrack && !sessionEnded
        this.callPhase = if (sessionEnded) PeerConnPhase.IDLE else phase

        if (sessionEnded) {
            activeSessionId = 0L
            dismissedForCurrentExit = false
        }
    }

    fun onUserDismissedWithDoubleTap(sessionId: Long) {
        // Ignora callbacks atrasados de uma sessão anterior já substituída ou encerrada
        if (!hasActiveCallSession || sessionId != activeSessionId) return
        dismissedForCurrentExit = true
    }

    fun reset() {
        hasActiveCallSession = false
        isVideoCall = false
        hasRemoteVideo = false
        callPhase = PeerConnPhase.IDLE
        activeSessionId = 0L
        dismissedForCurrentExit = false
    }

    fun shouldShowOverlay(): Boolean =
        hasActiveCallSession &&
            isVideoCall &&
            hasRemoteVideo &&
            (callPhase == PeerConnPhase.CONNECTING ||
                callPhase == PeerConnPhase.CONNECTED ||
                callPhase == PeerConnPhase.RECONNECTING) &&
            !isAppInForeground &&
            !dismissedForCurrentExit
}
