# Proxy Switch

A small Android app that keeps the phone's **system proxy** pointed at a proxy running on the phone itself, for as
long as that proxy runs, and takes it away again when the proxy stops.

<img src="docs/screen.png" alt="Proxy Switch with switching on and Chinese sites going direct" width="300">

## Why

Android lets only one app hold the VPN at a time.

If that app is a mesh or private-network VPN (one that carries only its own network, such as a tunnel to your own
computers), a proxy client that wants the VPN for itself cannot run next to it. Most proxy clients can still run
without their VPN, as a plain proxy on a local port (Clash clients use `7890` unless told otherwise). Apps do not use
that port by themselves, though: something has to tell Android about it, and has to take the setting away again when
the proxy is gone, or every app that respects the system proxy is left without internet.

Proxy Switch does exactly that, and nothing else.

## What it does

While **Switch automatically** is on, it looks at the phone every few seconds and at once when a VPN comes or goes:

| What it sees | What it does |
| --- | --- |
| Something answers on the local port, and no VPN carries all traffic | sets the system proxy to `127.0.0.1:<port>` |
| Nothing answers on the port any more | clears the system proxy |
| A VPN that carries everything comes up (the proxy client back in its own VPN mode, or any full tunnel) | clears the system proxy |
| A system proxy that somebody else set | leaves it alone, always |

Turning switching off clears the proxy too. The same switch is available as a quick settings tile, and switching
that was on stays on after a restart.

The screen shows what is seen right now (the local port, the VPN, the system proxy), the last changes, and a
**Check** button that makes one request the way any proxy-respecting app would and tells you which way it went.

### Chinese sites go direct

A second switch, off unless you turn it on. With it, sites in China are reached straight from the phone and only the
rest goes through the proxy. It does not depend on the proxy client, its profile or its rules, so it works the same
with every Clash or mihomo client and with anything else that listens on a local port, and it survives a change of
profile or subscription.

While it is on, the system proxy points at Proxy Switch itself (`127.0.0.1:17890`, or another port if that one is
taken), and Proxy Switch does one thing with each connection:

| The connection | Where it goes |
| --- | --- |
| A tunnel (`CONNECT`, which is every HTTPS request) to a name on the list | straight to that site |
| The same, when the site cannot be reached directly | to the local proxy, as before |
| Everything else: other names, plain addresses, plain HTTP | to the local proxy, untouched |

The list is the `cn` list of [v2fly/domain-list-community](https://github.com/v2fly/domain-list-community): about
6,400 names with everything under them, among them `qq.com`, `wechat.com`, `bilibili.com`, `taobao.com` and every
name that ends in `.cn`. **These names too** takes more of your own, separated by spaces.

Switching it off puts the system proxy back on the local proxy and stops the relay.

## What it does not do

- It is not a VPN, and as it comes it is not a proxy either: it carries no traffic. Only with **Chinese sites go
  direct** on do the connections of apps pass through it, and then it only hands them on or opens them; it does not
  look inside them, and it keeps no record of them beyond two counters on the screen.
- Only apps that respect the system proxy follow it (browsers, and most apps that use the platform's HTTP stack).
  Apps with their own network code, such as some messengers and games, go direct. Some of them have a proxy setting
  of their own that can be pointed at `127.0.0.1` and the same port.
- It cannot make an exception for one app. The system proxy is one setting for the whole phone, and neither this
  app nor a proxy client that does not hold the VPN can tell which app a connection comes from. What goes direct is
  chosen by where it goes: with the switch above, or with rules in the proxy client itself (in a Clash profile, for
  example, `DOMAIN-SUFFIX,example.cn,DIRECT` placed above the rule that sends everything else to the proxy).
- It needs no root.
- It collects nothing and has no account, analytics or ads. The only request it makes of its own is the one behind
  the **Check** button, to `https://www.gstatic.com/generate_204`.

## Setting it up

1. Build and install the app (see below).
2. Let it change the system proxy. Android gives that right only from a computer, once:

   ```
   adb shell pm grant app.proxyswitch android.permission.WRITE_SECURE_SETTINGS
   ```

   Some phones refuse this (`Neither user 2000 nor current process has android.permission.GRANT_RUNTIME_PERMISSIONS`)
   until a developer option is switched on:

   - OPPO, OnePlus, realme (ColorOS, OxygenOS, realme UI): *Disable permission monitoring*. Newer versions call it
     *Disable system optimization*, and it stays hidden until developer options are fully unlocked.
   - Xiaomi, Redmi, POCO: *USB debugging (Security settings)*.
   - vivo, iQOO: *USB security operation*.
3. In your proxy client, turn off its VPN mode, so it only listens on its local port, and start it.
4. Turn on the other VPN.
5. Open Proxy Switch, check that the port is the one your proxy client uses, and turn on **Switch automatically**.

If something ever goes wrong and apps have no internet, turn the switch (or the tile) off. From a computer, the same
is `adb shell settings put global http_proxy :0`.

Some phones stop background apps aggressively. If switching stops by itself, allow the app to run in the background
in the phone's battery settings. This matters more with **Chinese sites go direct** on: the system proxy then points
at Proxy Switch, so if the phone stops the app, apps that respect the system proxy have no internet until it runs
again. Android starts it again by itself within seconds; OPPO, OnePlus and realme phones do that only for apps that
are allowed to *auto-launch* (in the app's page in the phone's settings), and without it the app stays stopped until
you open it. When the app is swiped away it first puts the system proxy back on the local proxy itself, so that
what is left behind still leads somewhere.

## Building

Needs JDK 17 and the Android SDK (platform 36).

```
./gradlew :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/`. `./gradlew :app:testDebugUnitTest` runs the tests: of the
rule, of the list of names and of the relay, the last between real sockets on the computer.

The list of names is a file in the app, [`direct-cn.txt`](app/src/main/assets/direct-cn.txt). To write it anew from
the source list:

```
git clone --depth 1 https://github.com/v2fly/domain-list-community
python tools/direct-list.py domain-list-community
```

`settings.gradle.kts` and the Gradle wrapper list mirrors in China first, with the usual repositories after them;
remove the mirror lines if you do not need them.

## How it works

- The system proxy is the global setting `http_proxy` (`Settings.Global.HTTP_PROXY`), the same one
  `adb shell settings put global http_proxy host:port` writes. Writing it needs `WRITE_SECURE_SETTINGS`.
- "Something answers on the local port" is a TCP connection to `127.0.0.1:<port>`.
- "A VPN carries all traffic" is read from the routes of the VPN networks `ConnectivityManager` reports: a default
  IPv4 route, or the two halves some VPNs use in its place.
- The rule itself is a few lines without any Android in them: [`Rule.kt`](app/src/main/java/app/proxyswitch/Rule.kt),
  with its tests in [`RuleTest.kt`](app/src/test/java/app/proxyswitch/RuleTest.kt).
- A foreground service keeps watching while switching is on.
- The relay behind **Chinese sites go direct** is [`Relay.kt`](app/src/main/java/app/proxyswitch/Relay.kt): it
  listens on `127.0.0.1` only, reads the first line of each connection, and for `CONNECT name:port` with a name on
  the list ([`DirectList.kt`](app/src/main/java/app/proxyswitch/DirectList.kt)) connects there itself and answers
  `200`; every other connection is joined to the local proxy with the bytes it already sent. It starts before the
  system proxy is pointed at it and stops only after the system proxy has been pointed away.

## License

[MIT](LICENSE)

The list of names in `app/src/main/assets/direct-cn.txt` is made from
[v2fly/domain-list-community](https://github.com/v2fly/domain-list-community), which is MIT licensed as well; its
licence is next to the list, in [`direct-cn.license.txt`](app/src/main/assets/direct-cn.license.txt).
