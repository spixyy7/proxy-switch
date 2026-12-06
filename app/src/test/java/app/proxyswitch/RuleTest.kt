package app.proxyswitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleTest {
    private val port = 7890
    private val ours = "127.0.0.1:7890"
    private val mesh = "10.144.0.2/24"

    private fun seen(answers: Boolean, full: Boolean = false, vpn: String? = null, proxy: String = "") = Seen(answers, full, vpn, proxy)

    @Test
    fun theProxyIsSetWhileTheLocalProxyRunsWithoutHoldingTheVpn() {
        // the mesh VPN is up and the local proxy runs beside it: this is the case the app is for
        assertEquals(Step.SET, Rule.step(seen(true, vpn = mesh), port))
        // the same with no VPN at all
        assertEquals(Step.SET, Rule.step(seen(true), port))
        // once it is set there is nothing more to do
        assertEquals(Step.KEEP, Rule.step(seen(true, vpn = mesh, proxy = ours), port))
        // Android writes "none" in more than one way
        for (none in listOf("", ":0", "null")) assertEquals(Step.SET, Rule.step(seen(true, proxy = none), port))
    }

    @Test
    fun itIsClearedWhenTheLocalProxyStopsOrTakesTheVpnItself() {
        assertEquals(Step.CLEAR, Rule.step(seen(false, vpn = mesh, proxy = ours), port))
        assertEquals(Step.CLEAR, Rule.step(seen(false, proxy = ours), port))
        // the proxy app went back to its own VPN mode: its port still answers, but it carries everything itself
        assertEquals(Step.CLEAR, Rule.step(seen(true, full = true, vpn = "172.19.0.1/30", proxy = ours), port))
        // and in that mode nothing is ever set
        assertEquals(Step.KEEP, Rule.step(seen(true, full = true, vpn = "172.19.0.1/30"), port))
        assertEquals(Step.KEEP, Rule.step(seen(false), port))
    }

    @Test
    fun aProxySomebodyElseSetIsNeverTouched() {
        val other = "10.0.0.5:3128"
        assertEquals(Step.KEEP, Rule.step(seen(true, proxy = other), port))
        assertEquals(Step.KEEP, Rule.step(seen(false, proxy = other), port))
        assertEquals(Step.KEEP, Rule.step(seen(true, full = true, proxy = other), port))
        // the same address on another port is not this app's either
        assertEquals(Step.KEEP, Rule.step(seen(false, proxy = "127.0.0.1:8888"), port))
        assertEquals(Kind.OTHER_PROXY, Rule.kind(seen(true, proxy = other), port, allowed = true))
    }

    @Test
    fun whatTheScreenSays() {
        assertEquals(Kind.THROUGH, Rule.kind(seen(true, vpn = mesh, proxy = ours), port, true))
        assertEquals(Kind.READY, Rule.kind(seen(true, vpn = mesh), port, true))
        assertEquals(Kind.NOT_ALLOWED, Rule.kind(seen(true, vpn = mesh), port, false))
        assertEquals(Kind.STOPPED, Rule.kind(seen(false, vpn = mesh), port, true))
        assertEquals(Kind.OWN_VPN, Rule.kind(seen(true, full = true, vpn = "172.19.0.1/30"), port, true))
        // left pointing at a proxy that is gone, with nobody watching: the one state that breaks apps
        assertEquals(Kind.STUCK, Rule.kind(seen(false, proxy = ours), port, true))
        // set, and the proxy app took the VPN: not broken, the port still answers
        assertEquals(Kind.OWN_VPN, Rule.kind(seen(true, full = true, proxy = ours), port, true))
    }

    @Test
    fun withTheRelayOnTheSystemProxyPointsAtTheRelay() {
        val relay = "127.0.0.1:17890"
        val on = Front(17890, listens = true, on = true)
        assertEquals(relay, Rule.target(port, on))
        assertEquals(Step.SET, Rule.step(seen(true, vpn = mesh), port, on))
        assertEquals(Step.KEEP, Rule.step(seen(true, vpn = mesh, proxy = relay), port, on))
        // switched on while the local proxy was already the system proxy: it is moved
        assertEquals(Step.SET, Rule.step(seen(true, vpn = mesh, proxy = ours), port, on))
        assertEquals(Kind.THROUGH, Rule.kind(seen(true, vpn = mesh, proxy = relay), port, true, on))
        // the local proxy stops, or takes the VPN itself: cleared, exactly as without the relay
        assertEquals(Step.CLEAR, Rule.step(seen(false, vpn = mesh, proxy = relay), port, on))
        assertEquals(Step.CLEAR, Rule.step(seen(true, full = true, vpn = "172.19.0.1/30", proxy = relay), port, on))
        assertEquals(Step.KEEP, Rule.step(seen(false), port, on))
        // somebody else's proxy stays theirs
        assertEquals(Step.KEEP, Rule.step(seen(true, proxy = "10.0.0.5:3128"), port, on))
        assertEquals(Step.KEEP, Rule.step(seen(true, proxy = "127.0.0.1:8888"), port, on))
    }

    @Test
    fun switchedOffItGoesBackToTheLocalProxyBeforeTheRelayStops() {
        val relay = "127.0.0.1:17890"
        // switched off, the relay still listening: the system proxy is moved away from it first
        val off = Front(17890, listens = true, on = false)
        assertEquals(ours, Rule.target(port, off))
        assertEquals(Step.SET, Rule.step(seen(true, vpn = mesh, proxy = relay), port, off))
        assertEquals(Kind.THROUGH, Rule.kind(seen(true, vpn = mesh, proxy = relay), port, true, off))
        assertEquals(Step.KEEP, Rule.step(seen(true, vpn = mesh, proxy = ours), port, off))
        // switched on, but no port could be had: the local proxy itself is used
        val none = Front(17890, listens = false, on = true)
        assertEquals(ours, Rule.target(port, none))
        assertEquals(Step.SET, Rule.step(seen(true), port, none))
        assertEquals(Step.KEEP, Rule.step(seen(true, proxy = ours), port, none))
        // with no relay at all nothing changes
        assertEquals(ours, Rule.target(port))
        assertFalse(Rule.mine(relay, port))
        assertTrue(Rule.mine(relay, port, off))
        assertTrue(Rule.mine(ours, port, off))
    }

    @Test
    fun aSystemProxyLeftOnARelayThatIsGoneIsStuckAndIsOurs() {
        val relay = "127.0.0.1:17890"
        // the app was stopped by the phone: the relay it had is not listening, and the proxy still points at it
        val gone = Front(17890, listens = false, on = true)
        assertEquals(Kind.STUCK, Rule.kind(seen(true, vpn = mesh, proxy = relay), port, true, gone))
        // with switching on it is put back on the local proxy at once
        assertEquals(Step.SET, Rule.step(seen(true, vpn = mesh, proxy = relay), port, gone))
        assertEquals(Step.CLEAR, Rule.step(seen(false, proxy = relay), port, gone))
        // on the local proxy itself the relay's state does not matter
        assertEquals(Kind.THROUGH, Rule.kind(seen(true, proxy = ours), port, true, gone))
        assertEquals(Kind.STUCK, Rule.kind(seen(false, proxy = ours), port, true, gone))
        // a relay that listens in front of a local proxy that stopped leads nowhere either
        assertEquals(Kind.STUCK, Rule.kind(seen(false, proxy = relay), port, true, Front(17890, listens = true, on = true)))
    }

    @Test
    fun whichRoutesMakeAVpnCarryEverything() {
        assertTrue(Rule.carriesAll(0, v4 = true, unicast = true))
        // the two halves some VPNs use in place of a default route
        assertTrue(Rule.carriesAll(1, v4 = true, unicast = true))
        // a mesh network's own range
        assertFalse(Rule.carriesAll(24, v4 = true, unicast = true))
        assertFalse(Rule.carriesAll(30, v4 = true, unicast = true))
        // "::/0 unreachable" only blocks IPv6, it carries nothing
        assertFalse(Rule.carriesAll(0, v4 = false, unicast = false))
        assertFalse(Rule.carriesAll(0, v4 = true, unicast = false))
    }

    @Test
    fun portsAndTheShortListOfEvents() {
        assertEquals(7890, Rule.validPort(" 7890 "))
        assertNull(Rule.validPort("0"))
        assertNull(Rule.validPort("70000"))
        assertNull(Rule.validPort(""))
        assertNull(Rule.validPort("78a"))
        assertEquals("127.0.0.1:1080", Rule.ours(1080))
        val many = (1..20).map { "10:%02d|set".format(it) }
        val kept = Rule.kept(many, "11:00|clear-stopped")
        assertEquals(12, kept.size)
        assertEquals("11:00|clear-stopped", kept.first())
        assertEquals("10:01|set", kept[1])
    }
}
