package app.proxyswitch

import java.util.Locale

/** The app speaks the phone's language where it is Serbian or Chinese, English otherwise. */
fun tr(sr: String, zh: String, en: String): String = when (Locale.getDefault().language) {
    "sr", "bs", "hr" -> sr
    "zh" -> zh
    else -> en
}

object Texts {
    fun title(kind: Kind): String = when (kind) {
        Kind.UNKNOWN -> tr("Gledam…", "正在查看…", "Looking…")
        Kind.THROUGH -> tr("Aplikacije idu kroz lokalni proxy", "应用正在走本机代理", "Apps go through the local proxy")
        Kind.READY -> tr("Spremno", "已就绪", "Ready")
        Kind.OWN_VPN -> tr("VPN sam nosi sav saobraćaj", "VPN 自己承载全部流量", "A VPN carries all traffic itself")
        Kind.STOPPED -> tr("Lokalni proxy ne radi", "本机代理没有运行", "The local proxy is not running")
        Kind.OTHER_PROXY -> tr("Postavljen je drugi sistemski proxy", "已设置了别的系统代理", "Another system proxy is set")
        Kind.NOT_ALLOWED -> tr("Još nema dozvolu da menja sistemski proxy", "还没有修改系统代理的权限", "Not allowed to change the system proxy yet")
        Kind.STUCK -> tr("Sistemski proxy pokazuje na proxy koji ne radi", "系统代理指向了没有运行的代理", "The system proxy points at a proxy that is not running")
    }

    fun detail(state: State): String {
        val seen = state.seen ?: return ""
        val at = Rule.ours(state.port)
        return when (state.kind) {
            Kind.UNKNOWN -> ""
            Kind.THROUGH -> if (seen.vpn != null) tr("Sistemski proxy je $at. VPN (${seen.vpn}) nosi samo svoju mrežu.", "系统代理为 $at。VPN（${seen.vpn}）只承载自己的网络。", "The system proxy is $at. The VPN (${seen.vpn}) carries only its own network.")
            else tr("Sistemski proxy je $at.", "系统代理为 $at。", "The system proxy is $at.")
            Kind.READY -> if (state.watching) tr("Lokalni proxy radi, postavljam sistemski proxy.", "本机代理在运行，正在设置系统代理。", "The local proxy runs; setting the system proxy.")
            else tr("Lokalni proxy radi. Uključi prebacivanje i sistemski proxy će ga pratiti.", "本机代理在运行。打开自动切换后，系统代理会跟随它。", "The local proxy runs. Turn switching on and the system proxy will follow it.")
            Kind.OWN_VPN -> tr("Nema šta da se radi: sistemski proxy se ne dira.", "无需处理：不改动系统代理。", "Nothing to do: the system proxy is left alone.")
            Kind.STOPPED -> tr("Ništa ne odgovara na portu ${state.port}. Aplikacije idu direktno.", "端口 ${state.port} 无响应。应用直连。", "Nothing answers on port ${state.port}. Apps go direct.")
            Kind.OTHER_PROXY -> tr("To je ${seen.proxy} i nije postavljen odavde, pa se ne dira.", "它是 ${seen.proxy}，不是这里设置的，所以不改动。", "It is ${seen.proxy} and was not set here, so it is left alone.")
            Kind.NOT_ALLOWED -> tr("Android to dozvoljava tek kad se jednom pusti komanda sa računara, ispod.", "需要先在电脑上运行一次下面的命令，Android 才允许。", "Android allows it only after the command below is run once from a computer.")
            Kind.STUCK -> tr("Aplikacije koje ga poštuju nemaju internet dok se ne skine.", "遵循它的应用在清除之前无法上网。", "Apps that respect it have no internet until it is cleared.")
        }
    }

    fun event(code: String): String = when (code) {
        "set" -> tr("postavljen", "已设置", "set")
        "clear-stopped" -> tr("skinut: lokalni proxy je stao", "已清除：本机代理停止", "cleared: the local proxy stopped")
        "clear-vpn" -> tr("skinut: VPN je preuzeo sav saobraćaj", "已清除：VPN 接管了全部流量", "cleared: a VPN took all traffic")
        "clear-off" -> tr("skinut: prebacivanje isključeno", "已清除：自动切换已关闭", "cleared: switching turned off")
        "clear-hand" -> tr("skinut ručno", "已手动清除", "cleared by hand")
        "clear-port" -> tr("skinut: promenjen port", "已清除：端口已更改", "cleared: the port was changed")
        "on" -> tr("prebacivanje uključeno", "自动切换已打开", "switching turned on")
        "refused" -> tr("upis nije uspeo", "写入失败", "the write was refused")
        else -> code
    }
}
