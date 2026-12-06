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

enum class Step { SET, CLEAR, KEEP }

enum class Kind { UNKNOWN, THROUGH, READY, OWN_VPN, STOPPED, OTHER_PROXY, NOT_ALLOWED, STUCK }

object Rule {
    const val PORT = 7890
    /** How Android writes "no system proxy". */
    const val NONE = ":0"

    fun ours(port: Int) = "127.0.0.1:$port"

    fun none(proxy: String?) = proxy.isNullOrBlank() || proxy == NONE || proxy == "null"

    fun validPort(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    /** A route that takes everything: the default route, or one of the two halves some VPNs use in its place. */
    fun carriesAll(prefixLength: Int, v4: Boolean, unicast: Boolean) = v4 && unicast && prefixLength <= 1

    /** The local proxy should be the system proxy exactly while it runs and no VPN carries everything itself. */
    fun wanted(seen: Seen) = seen.portAnswers && !seen.fullVpn

    /**
     * The one change to make now. A proxy somebody else set is never touched: it is only set where there is none,
     * and only cleared where it is the one this app sets.
     */
    fun step(seen: Seen, port: Int): Step = when {
        wanted(seen) && none(seen.proxy) -> Step.SET
        !wanted(seen) && seen.proxy == ours(port) -> Step.CLEAR
        else -> Step.KEEP
    }

    fun kind(seen: Seen, port: Int, allowed: Boolean): Kind {
        val mine = seen.proxy == ours(port)
        return when {
            mine && wanted(seen) -> Kind.THROUGH
            // it points at a proxy that is gone: apps that respect it have no internet until it is cleared
            mine && !seen.portAnswers -> Kind.STUCK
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
