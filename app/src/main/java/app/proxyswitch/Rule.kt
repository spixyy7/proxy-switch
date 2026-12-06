package app.proxyswitch

/** What is seen on the phone at one moment. */
data class Seen(
    /** Something listens on the local proxy's port. */
    val portAnswers: Boolean,
    /** A VPN is up that carries all traffic itself (the proxy app in its own VPN mode, or any other full tunnel). */
    val fullVpn: Boolean,
    /** The address of the VPN that is up, null when there is none. */
    val vpn: String?,
    /** The system proxy as the phone has it, empty when there is none. */
    val proxy: String,
)

/** This app's own relay in front of the local proxy: the one that connects names on the direct list itself. */
data class Front(
    /** The port it listens on, or the one it had when it last did. */
    val port: Int,
    /** It listens now. */
    val listens: Boolean,
    /** Sending those names direct is switched on, so the system proxy belongs on it. */
    val on: Boolean,
)

enum class Step { SET, CLEAR, KEEP }

enum class Kind { UNKNOWN, THROUGH, READY, OWN_VPN, STOPPED, OTHER_PROXY, NOT_ALLOWED, STUCK }

object Rule {
    const val PORT = 7890
    /** Where the relay listens unless that port is taken. */
    const val RELAY = 17890
    /** How Android writes "no system proxy". */
    const val NONE = ":0"

    fun ours(port: Int) = "127.0.0.1:$port"

    fun none(proxy: String?) = proxy.isNullOrBlank() || proxy == NONE || proxy == "null"

    fun validPort(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    /** A route that takes everything: the default route, or one of the two halves some VPNs use in its place. */
    fun carriesAll(prefixLength: Int, v4: Boolean, unicast: Boolean) = v4 && unicast && prefixLength <= 1

    /** The local proxy should be the system proxy exactly while it runs and no VPN carries everything itself. */
    fun wanted(seen: Seen) = seen.portAnswers && !seen.fullVpn

    /** What the system proxy is set to: the relay while it is switched on and listens, the local proxy itself otherwise. */
    fun target(port: Int, front: Front? = null) = if (front != null && front.on && front.listens) ours(front.port) else ours(port)

    /** A value this app writes: the local proxy, or its own relay in front of it. */
    fun mine(proxy: String, port: Int, front: Front? = null) = proxy == ours(port) || (front != null && proxy == ours(front.port))

    /**
     * The one change to make now. A proxy somebody else set is never touched: it is only set where there is none,
     * moved only between the two values this app writes, and only cleared where it is one of them.
     */
    fun step(seen: Seen, port: Int, front: Front? = null): Step = when {
        wanted(seen) && none(seen.proxy) -> Step.SET
        wanted(seen) && mine(seen.proxy, port, front) && seen.proxy != target(port, front) -> Step.SET
        !wanted(seen) && mine(seen.proxy, port, front) -> Step.CLEAR
        else -> Step.KEEP
    }

    fun kind(seen: Seen, port: Int, allowed: Boolean, front: Front? = null): Kind {
        val mine = mine(seen.proxy, port, front)
        // what it points at is gone: the local proxy, or the relay in front of it
        val gone = !seen.portAnswers || (front != null && !front.listens && seen.proxy == ours(front.port))
        return when {
            mine && !gone && wanted(seen) -> Kind.THROUGH
            // apps that respect it have no internet until it is cleared
            mine && gone -> Kind.STUCK
            seen.fullVpn -> Kind.OWN_VPN
            !seen.portAnswers -> Kind.STOPPED
            !none(seen.proxy) -> Kind.OTHER_PROXY
            !allowed -> Kind.NOT_ALLOWED
            else -> Kind.READY
        }
    }

    /** The newest lines first, no more than are worth reading. */
    fun kept(lines: List<String>, added: String, most: Int = 12): List<String> = (listOf(added) + lines).take(most)
}
