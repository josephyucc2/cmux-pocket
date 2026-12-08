package app.cmuxpocket.ui

import app.cmuxpocket.transport.ConnectionStatus

/**
 * A foreground liveness probe belongs to the connection generation that started it.
 * A failure from an older generation must not discard the socket that replaced it.
 */
internal fun probeFailureShouldReconnect(
    probeGeneration: Long,
    currentGeneration: Long,
    manualDisconnect: Boolean,
    sameTarget: Boolean,
    status: ConnectionStatus,
): Boolean =
    !manualDisconnect &&
        sameTarget &&
        probeGeneration == currentGeneration &&
        status == ConnectionStatus.CONNECTED

/**
 * Picture-in-picture keeps the activity STARTED, so leaving it does not run onStart.
 * Recovery has to be requested from that transition itself.
 */
internal fun shouldRecoverConnectionOnPictureInPictureExit(
    wasInPictureInPicture: Boolean,
    isInPictureInPicture: Boolean,
): Boolean = wasInPictureInPicture && !isInPictureInPicture

enum class NetworkAction { NONE, PROBE, RECONNECT }

/**
 * Follows the default network. A socket cannot outlive the network it was opened on, so a new default
 * network means reconnect. A VPN (Tailscale) keeps its identity while Wi-Fi / mobile changes underneath
 * and usually carries the socket across, so that only needs a probe.
 */
class NetworkTracker {
    private var network: Any? = null
    private var transports: Int? = null
    private var seenAny = false

    fun onAvailable(next: Any): NetworkAction {
        if (next == network) return NetworkAction.NONE
        // The first callback only reports the network the app is already using.
        val action = if (seenAny) NetworkAction.RECONNECT else NetworkAction.PROBE
        seenAny = true
        network = next
        transports = null
        return action
    }

    fun onTransports(next: Int): NetworkAction {
        val changed = transports != null && transports != next
        transports = next
        return if (changed) NetworkAction.PROBE else NetworkAction.NONE
    }

    fun onLost(lost: Any): NetworkAction {
        if (lost != network) return NetworkAction.NONE
        network = null
        return NetworkAction.RECONNECT
    }
}
