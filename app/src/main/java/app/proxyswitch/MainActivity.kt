package app.proxyswitch

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Back = Color(0xFF0B0D10)
private val Card = Color(0xFF15181D)
private val Line = Color(0xFF242932)
private val Ink = Color(0xFFE8EAED)
private val Dim = Color(0xFF9AA0A6)
private val Green = Color(0xFF5BE49B)
private val Amber = Color(0xFFF5B94A)
private val Red = Color(0xFFFF6B6B)
private val Grey = Color(0xFF5F6670)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        // switching that is on but was stopped by the phone starts again when the app is opened
        if (Watch.enabled(this)) runCatching { Watch.start(this) }
        setContent { MaterialTheme(colorScheme = darkColorScheme()) { Screen() } }
    }
}

private fun tone(kind: Kind) = when (kind) {
    Kind.THROUGH -> Green
    Kind.OTHER_PROXY, Kind.NOT_ALLOWED -> Amber
    Kind.STUCK -> Red
    else -> Grey
}

@Composable
private fun Screen() {
    val ctx = LocalContext.current
    val state by Watch.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    var probe by remember { mutableStateOf<Probe?>(null) }
    var probing by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }

    // while the screen is looked at it shows the phone as it is now; changing anything stays the service's work
    LaunchedEffect(owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                runCatching { Watch.tick(ctx, apply = false) }
                delay(2000)
            }
        }
    }

    val notices = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { Watch.start(ctx); scope.launch { Watch.tick(ctx, false) } }
    fun turn(on: Boolean) {
        if (!on) Watch.stop(ctx)
        else if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) notices.launch(Manifest.permission.POST_NOTIFICATIONS)
        else Watch.start(ctx)
        scope.launch {
            delay(300)
            Watch.tick(ctx, false)
        }
    }

    Column(
        Modifier.fillMaxSize().background(Back).safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Proxy Switch", color = Ink, fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
        Text(
            tr("Drži sistemski proxy telefona na lokalnom proxy-ju dok VPN drži druga aplikacija.", "当其他应用占用 VPN 时，让手机的系统代理指向本机代理。", "Keeps the phone's system proxy on the local proxy while another app holds the VPN."),
            color = Dim, fontSize = 14.sp, lineHeight = 20.sp,
        )

        Block {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).clip(CircleShape).background(tone(state.kind)))
                Spacer(Modifier.width(12.dp))
                Text(Texts.title(state.kind), color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Medium, lineHeight = 24.sp)
            }
            Texts.detail(state).takeIf { it.isNotEmpty() }?.let { Text(it, color = Dim, fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.padding(top = 8.dp)) }
            if (state.kind == Kind.STUCK) Button(tr("Skini ga sada", "立即清除", "Clear it now"), Red, Modifier.padding(top = 12.dp)) {
                scope.launch {
                    Watch.release(ctx, "clear-hand")
                    Watch.tick(ctx, false)
                }
            }
        }

        Block {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr("Prebacuj automatski", "自动切换", "Switch automatically"), color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    Text(
                        tr("Postavlja sistemski proxy kad lokalni proxy radi a ne drži VPN, i skida ga kad stane ili sam uzme VPN.", "本机代理在运行且不占用 VPN 时设置系统代理；它停止或自己占用 VPN 时清除。", "Sets the system proxy when the local proxy runs without holding the VPN, and clears it when that stops or takes the VPN itself."),
                        color = Dim, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp, end = 12.dp),
                    )
                }
                Switch(
                    checked = state.watching,
                    onCheckedChange = { turn(it) },
                    colors = SwitchDefaults.colors(checkedThumbColor = Back, checkedTrackColor = Green, uncheckedThumbColor = Dim, uncheckedTrackColor = Line, uncheckedBorderColor = Line),
                )
            }
        }

        Block {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr("Kineski sajtovi idu direktno", "中国网站直连", "Chinese sites go direct"), color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    Text(
                        tr(
                            "Veze ka sajtovima iz Kine (qq.com, wechat.com, sve na .cn i hiljade drugih) otvara pravo ka sajtu, a sve ostalo predaje lokalnom proxy-ju, koji god da je. Dok je uključeno, saobraćaj aplikacija prolazi kroz Proxy Switch.",
                            "访问中国网站（qq.com、wechat.com、所有 .cn 以及数千个其他域名）时直接连接网站，其余一律交给本机代理，无论它是哪一个。开启后，应用的流量会经过 Proxy Switch。",
                            "Opens connections to sites in China (qq.com, wechat.com, everything under .cn and thousands more) straight to the site, and hands everything else to the local proxy, whichever it is. While it is on, the apps' traffic passes through Proxy Switch.",
                        ),
                        color = Dim, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp, end = 12.dp),
                    )
                }
                Switch(
                    checked = state.direct,
                    onCheckedChange = { on -> scope.launch { Watch.setDirect(ctx, on) } },
                    colors = SwitchDefaults.colors(checkedThumbColor = Back, checkedTrackColor = Green, uncheckedThumbColor = Dim, uncheckedTrackColor = Line, uncheckedBorderColor = Line),
                )
            }
            if (state.direct) {
                Text(Texts.direct(state), color = if (state.front?.listens == true && state.seen?.proxy == Rule.ours(state.front!!.port)) Green else Dim, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 10.dp))
                Text(Texts.directNeeds(), color = Grey, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 8.dp))
                Hairline()
                NamesRow(state.more) { text -> scope.launch { Watch.setMore(ctx, text) } }
            }
        }

        if (!state.allowed) Block {
            Text(tr("Jedan korak sa računara", "需要在电脑上做一步", "One step from a computer"), color = Amber, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text(
                tr("Android dozvoljava aplikaciji da menja sistemski proxy tek kad se ovo jednom pusti preko USB-a:", "只有通过 USB 运行一次下面的命令，Android 才允许应用修改系统代理：", "Android lets an app change the system proxy only after this is run once over USB:"),
                color = Dim, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp),
            )
            Text(
                Watch.GRANT, color = Ink, fontSize = 12.sp, fontFamily = FontFamily.Monospace, lineHeight = 17.sp,
                modifier = Modifier.padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Back).padding(12.dp),
            )
            Text(
                tr(
                    "Neki telefoni to odbiju dok se u opcijama za programere ne uključi: „Disable permission monitoring“ na OPPO, OnePlus i realme (novije verzije je zovu „Disable system optimization“, a skrivena je dok opcije za programere nisu potpuno otključane), „USB debugging (Security settings)“ na Xiaomi.",
                    "有些手机会拒绝，直到在开发者选项中打开：OPPO、一加、realme 的“禁止权限监控”（较新的版本叫 Disable system optimization，开发者选项未完全解锁时不显示），小米的“USB 调试（安全设置）”。",
                    "Some phones refuse it until a developer option is on: “Disable permission monitoring” on OPPO, OnePlus and realme (newer versions call it “Disable system optimization”, and it is hidden until developer options are fully unlocked), “USB debugging (Security settings)” on Xiaomi.",
                ),
                color = Dim, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 10.dp),
            )
            Button(if (copied) tr("Kopirano", "已复制", "Copied") else tr("Kopiraj", "复制", "Copy"), Ink, Modifier.padding(top = 10.dp)) {
                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("adb", Watch.GRANT))
                copied = true
            }
        }

        Block {
            val seen = state.seen
            Fact(tr("Lokalni proxy", "本机代理", "Local proxy"), when {
                seen == null -> "…"
                seen.portAnswers -> tr("odgovara na portu ${state.port}", "端口 ${state.port} 有响应", "answers on port ${state.port}")
                else -> tr("ništa na portu ${state.port}", "端口 ${state.port} 无响应", "nothing on port ${state.port}")
            }, if (seen?.portAnswers == true) Green else Grey, first = true)
            Hairline()
            Fact("VPN", when {
                seen == null -> "…"
                seen.vpn == null -> tr("nema", "无", "none")
                seen.fullVpn -> seen.vpn + " · " + tr("sav saobraćaj", "全部流量", "all traffic")
                else -> seen.vpn + " · " + tr("samo svoja mreža", "仅自己的网络", "own network only")
            }, if (seen?.vpn == null) Grey else if (seen.fullVpn) Amber else Green)
            Hairline()
            Fact(tr("Sistemski proxy", "系统代理", "System proxy"), when {
                seen == null -> "…"
                seen.proxy.isEmpty() -> tr("nema", "无", "none")
                else -> seen.proxy
            }, if (seen == null || seen.proxy.isEmpty()) Grey else if (state.kind == Kind.STUCK) Red else if (Rule.mine(seen.proxy, state.port, state.front)) Green else Amber)
        }

        Block {
            PortRow(state.port) { port -> scope.launch { Watch.setPort(ctx, port) } }
            Hairline()
            Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(tr("Probni zahtev", "测试请求", "A test request"), color = Ink, fontSize = 15.sp)
                    Text(
                        when {
                            probing -> tr("Šaljem…", "发送中…", "Sending…")
                            probe == null -> tr("Pokazuje kojim putem ide zahtev aplikacije koja poštuje sistemski proxy.", "显示遵循系统代理的应用的请求走哪条路。", "Shows which way a request goes from an app that respects the system proxy.")
                            else -> probe!!.let { p ->
                                val way = p.via?.let { tr("Kroz $it", "经由 $it", "Through $it") } ?: tr("Direktno", "直连", "Direct")
                                if (p.code != null) way + tr(", odgovor za ${p.millis} ms.", "，${p.millis} 毫秒后应答。", ", answered in ${p.millis} ms.") else way + tr(", bez odgovora.", "，无应答。", ", no answer.")
                            }
                        },
                        color = if (probe?.code != null && !probing) Green else Dim, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Button(tr("Proveri", "测试", "Check"), Ink) {
                    if (!probing) scope.launch {
                        probing = true
                        probe = Watch.probe()
                        probing = false
                    }
                }
            }
        }

        if (state.events.isNotEmpty()) Block {
            Text(tr("Nedavno", "最近", "Recent"), color = Dim, fontSize = 13.sp)
            state.events.forEach { line ->
                Row(Modifier.padding(top = 8.dp)) {
                    Text(line.substringBefore('|'), color = Dim, fontSize = 13.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(52.dp))
                    Text(Texts.event(line.substringAfter('|')), color = Ink, fontSize = 13.sp, lineHeight = 18.sp)
                }
            }
        }

        Text(
            tr(
                "Prate ga samo aplikacije koje poštuju sistemski proxy. Aplikacije sa sopstvenim mrežnim kodom (neki mesindžeri, igre) idu direktno; neke imaju svoje proxy podešavanje koje može da pokaže na 127.0.0.1 i ovaj port.",
                "只有遵循系统代理的应用会跟随。使用自有网络代码的应用（部分通讯软件、游戏）会直连；其中一些有自己的代理设置，可以指向 127.0.0.1 和这个端口。",
                "Only apps that respect the system proxy follow it. Apps with their own network code (some messengers, games) go direct; some have a proxy setting of their own that can point at 127.0.0.1 and this port.",
            ),
            color = Grey, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun Block(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Card).padding(18.dp)) { content() }
}

@Composable
private fun Hairline() {
    Box(Modifier.padding(top = 12.dp).fillMaxWidth().height(1.dp).background(Line))
}

@Composable
private fun Fact(name: String, value: String, dot: Color, first: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(top = if (first) 0.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name, color = Dim, fontSize = 14.sp, modifier = Modifier.width(118.dp))
        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(10.dp))
        Text(value, color = Ink, fontSize = 14.sp, lineHeight = 19.sp)
    }
}

@Composable
private fun Button(text: String, color: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Text(
        text, color = color, fontSize = 14.sp, fontWeight = FontWeight.Medium,
        modifier = modifier.clip(RoundedCornerShape(12.dp)).background(Line).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

@Composable
private fun NamesRow(more: String, onMore: (String) -> Unit) {
    val focus = LocalFocusManager.current
    var text by remember(more) { mutableStateOf(more) }
    fun done() {
        if (DirectList.entries(text).joinToString(" ") != more) onMore(text) else text = more
    }
    Column(Modifier.padding(top = 12.dp)) {
        Text(tr("I ova imena", "还有这些域名", "These names too"), color = Ink, fontSize = 15.sp)
        Text(
            tr("Odvojena razmakom. Ime važi i za sve ispod njega: example.com je i www.example.com.", "用空格分隔。域名包含其下的全部子域名：example.com 也包括 www.example.com。", "Separated by spaces. A name counts with everything under it: example.com is also www.example.com."),
            color = Dim, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp),
        )
        BasicTextField(
            value = text,
            onValueChange = { new -> text = new.take(4000) },
            maxLines = 5,
            textStyle = TextStyle(color = Ink, fontSize = 14.sp, fontFamily = FontFamily.Monospace, lineHeight = 20.sp),
            cursorBrush = SolidColor(Green),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onDone = {
                done()
                focus.clearFocus()
            }),
            modifier = Modifier.padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Back).padding(horizontal = 14.dp, vertical = 10.dp).onFocusChanged { if (!it.isFocused) done() },
        )
    }
}

@Composable
private fun PortRow(port: Int, onPort: (Int) -> Unit) {
    val focus = LocalFocusManager.current
    var text by remember(port) { mutableStateOf(port.toString()) }
    val valid = Rule.validPort(text)
    fun done() {
        if (valid != null) onPort(valid) else text = port.toString()
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(tr("Port lokalnog proxy-ja", "本机代理的端口", "Port of the local proxy"), color = Ink, fontSize = 15.sp)
            Text(tr("Clash klijenti, kao FlClash, koriste 7890 ako nije menjan.", "FlClash 等 Clash 客户端默认使用 7890。", "Clash clients such as FlClash use 7890 unless it was changed."), color = Dim, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp))
        }
        BasicTextField(
            value = text,
            onValueChange = { new -> text = new.filter { it.isDigit() }.take(5) },
            singleLine = true,
            textStyle = TextStyle(color = if (valid != null) Ink else Red, fontSize = 16.sp, fontFamily = FontFamily.Monospace),
            cursorBrush = SolidColor(Green),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = {
                done()
                focus.clearFocus()
            }),
            modifier = Modifier.width(92.dp).clip(RoundedCornerShape(12.dp)).background(Back).padding(horizontal = 14.dp, vertical = 10.dp).onFocusChanged { if (!it.isFocused && text != port.toString()) done() },
        )
    }
}
