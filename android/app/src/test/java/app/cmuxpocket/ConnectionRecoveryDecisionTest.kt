package app.cmuxpocket

import app.cmuxpocket.transport.ConnectionStatus
import app.cmuxpocket.ui.probeFailureShouldReconnect
import app.cmuxpocket.ui.shouldRecoverConnectionOnPictureInPictureExit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionRecoveryDecisionTest {
    @Test
    fun networkChangesDecideBetweenProbeAndReconnect() {
        val t = app.cmuxpocket.ui.NetworkTracker()
        val none = app.cmuxpocket.ui.NetworkAction.NONE
        val probe = app.cmuxpocket.ui.NetworkAction.PROBE
        val reconnect = app.cmuxpocket.ui.NetworkAction.RECONNECT
        org.junit.Assert.assertEquals(
            listOf(probe, none, none, probe, reconnect, none, none, reconnect, reconnect),
            listOf(
                t.onAvailable("vpn"), // what the app already uses
                t.onTransports(1),
                t.onTransports(1),
                t.onTransports(2), // Wi-Fi -> mobile under the VPN
                t.onAvailable("wifi"),
                t.onTransports(1),
                t.onLost("vpn"), // late news about the old network
                t.onLost("wifi"),
                t.onAvailable("wifi"),
            ),
        )
    }

    @Test
    fun lateProbeFailureDoesNotReplaceANewerConnection() {
        assertFalse(
            probeFailureShouldReconnect(
                probeGeneration = 4,
                currentGeneration = 5,
                manualDisconnect = false,
                sameTarget = true,
                status = ConnectionStatus.CONNECTED,
            )
        )
    }

    @Test
    fun currentProbeFailureStillReplacesASilentSocket() {
        assertTrue(
            probeFailureShouldReconnect(
                probeGeneration = 4,
                currentGeneration = 4,
                manualDisconnect = false,
                sameTarget = true,
                status = ConnectionStatus.CONNECTED,
            )
        )
    }

    @Test
    fun leavingPictureInPictureRecoversWhileTheActivityStaysStarted() {
        assertTrue(
            shouldRecoverConnectionOnPictureInPictureExit(
                wasInPictureInPicture = true,
                isInPictureInPicture = false,
            )
        )
        assertFalse(
            shouldRecoverConnectionOnPictureInPictureExit(
                wasInPictureInPicture = false,
                isInPictureInPicture = true,
            )
        )
        assertFalse(
            shouldRecoverConnectionOnPictureInPictureExit(
                wasInPictureInPicture = false,
                isInPictureInPicture = false,
            )
        )
    }
}
