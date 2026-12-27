package br.familia.e.ui

/**
 * Máquina de estados pura para o minivisor flutuante personalizado de vídeo.
 * Regras:
 * - Aparece somente quando há vídeo remoto, o app E está em segundo plano e o usuário
 *   não fechou o minivisor nesta saída do app.
 * - Ao fechar pelo botão X (duplo toque), NÃO reaparece automaticamente em reconexões,
 *   atualizações da chamada ou callbacks até o usuário ENTRAR no E e SAIR novamente.
 */
class FloatingVideoStateController {
    var isAppInForeground: Boolean = false
        private set
    var hasRemoteVideo: Boolean = false
        private set
    var dismissedForCurrentExit: Boolean = false
        private set

    fun onForegroundChanged(inForeground: Boolean) {
        isAppInForeground = inForeground
        if (inForeground) {
            // Somente ao retornar para o app E o ciclo de fechamento é rearmado.
            dismissedForCurrentExit = false
        }
    }

    fun onRemoteVideoChanged(available: Boolean) {
        hasRemoteVideo = available
        if (!available) {
            dismissedForCurrentExit = false
        }
    }

    fun onUserDismissedWithDoubleTap() {
        dismissedForCurrentExit = true
    }

    fun reset() {
        hasRemoteVideo = false
        dismissedForCurrentExit = false
    }

    fun shouldShowOverlay(): Boolean =
        hasRemoteVideo && !isAppInForeground && !dismissedForCurrentExit
}
