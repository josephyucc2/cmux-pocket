package app.cmuxpocket.ui

/** What the gateway should stream to this connection: see `mobile.client.visibility`. */
data class ClientVisibility(val visible: Boolean, val view: String, val surfaceId: String?)

fun clientVisibility(foreground: Boolean, chatShown: Boolean, surfaceId: String?) =
    ClientVisibility(foreground, if (chatShown && foreground) "chat" else "terminal", surfaceId)
