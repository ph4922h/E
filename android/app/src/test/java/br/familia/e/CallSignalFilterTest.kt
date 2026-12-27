package br.familia.e

import br.familia.e.data.CallSignalAction
import br.familia.e.data.CallSignalFilter
import br.familia.e.data.HeProtocol
import br.familia.e.data.SignalDoc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CallSignalFilterTest {

    private val myUid = "e-uid-1"
    private val hostUid = "h-uid-1"

    private fun ringingSignal(
        type: String = HeProtocol.TYPE_VIDEO_CALL,
        offer: String? = "v=0\no=- 12345 2 IN IP4 127.0.0.1\n",
        status: String = HeProtocol.SIGNAL_STATUS_RINGING,
        toUid: String = myUid
    ) = SignalDoc(
        type = type,
        status = status,
        fromUid = hostUid,
        toUid = toUid,
        offerSdp = offer
    )

    @Test
    fun `ignores non ringing snapshots such as accepted echo`() {
        val filter = CallSignalFilter()
        val accepted = ringingSignal(status = HeProtocol.SIGNAL_STATUS_ACCEPTED)
        assertEquals(CallSignalAction.Ignore, filter.evaluate(accepted, myUid))
    }

    @Test
    fun `deduplicates repeated ringing snapshots for the same offer`() {
        val filter = CallSignalFilter()
        val req = ringingSignal(type = HeProtocol.TYPE_AUDIO_CALL)

        val first = filter.evaluate(req, myUid)
        assertTrue(first is CallSignalAction.AcceptCall)

        // While in flight
        assertEquals(CallSignalAction.Ignore, filter.evaluate(req, myUid))

        // After completion (before status echo changes or on stale cache)
        filter.markCompleted((first as CallSignalAction.AcceptCall).callKey)
        assertEquals(CallSignalAction.Ignore, filter.evaluate(req, myUid))
    }

    @Test
    fun `accepts a fresh ringing signal after call ends`() {
        val filter = CallSignalFilter()
        val req1 = ringingSignal(offer = "v=0\no=- 111 2 IN IP4 127.0.0.1\n")
        val first = filter.evaluate(req1, myUid)
        assertTrue(first is CallSignalAction.AcceptCall)
        filter.markCompleted((first as CallSignalAction.AcceptCall).callKey)

        val stopped = filter.evaluate(ringingSignal(status = HeProtocol.SIGNAL_STATUS_ENDED), myUid)
        assertEquals(CallSignalAction.StopIfActive, stopped)

        val req2 = ringingSignal(offer = "v=0\no=- 222 2 IN IP4 127.0.0.1\n")
        val second = filter.evaluate(req2, myUid)
        assertTrue(second is CallSignalAction.AcceptCall)
    }

    @Test
    fun `ignores signal addressed to another uid or missing offer`() {
        val filter = CallSignalFilter()
        assertEquals(CallSignalAction.Ignore, filter.evaluate(ringingSignal(toUid = "other"), myUid))
        assertEquals(CallSignalAction.Ignore, filter.evaluate(ringingSignal(offer = "  "), myUid))
        assertEquals(CallSignalAction.Ignore, filter.evaluate(ringingSignal(type = HeProtocol.TYPE_SCREEN_SHARE), myUid))
    }
}
