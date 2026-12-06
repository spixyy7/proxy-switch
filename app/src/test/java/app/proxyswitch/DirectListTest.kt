package app.proxyswitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DirectListTest {
    private val list = DirectList.parse(sequenceOf("# a comment", "", "qq.com", "cn   # every name that ends in .cn", "=only.example.com", "*.wild.net", ".dotted.org"))

    @Test
    fun aNameCountsWithEverythingUnderIt() {
        assertTrue(list.holds("qq.com"))
        assertTrue(list.holds("mp.weixin.qq.com"))
        assertTrue(list.holds("example.cn"))
        assertTrue(list.holds("a.b.c.com.cn"))
        assertTrue(list.holds("sub.wild.net"))
        assertTrue(list.holds("wild.net"))
        assertTrue(list.holds("www.dotted.org"))
        // as clients write them
        assertTrue(list.holds("QQ.com"))
        assertTrue(list.holds("www.qq.com."))
        assertTrue(list.holds("  www.qq.com "))
    }

    @Test
    fun aNameThatOnlyLooksLikeOneOnTheListIsNotOnIt() {
        assertFalse(list.holds("notqq.com"))
        assertFalse(list.holds("qq.com.example.net"))
        assertFalse(list.holds("example.com"))
        assertFalse(list.holds("cn.example.com"))
        assertFalse(list.holds("com"))
        assertFalse(list.holds(""))
    }

    @Test
    fun aSingleNameDoesNotBringWhatIsUnderIt() {
        assertTrue(list.holds("only.example.com"))
        assertFalse(list.holds("www.only.example.com"))
        assertFalse(list.holds("example.com"))
    }

    @Test
    fun anAddressIsNeverOnTheList() {
        val all = DirectList.parse(sequenceOf("cn", "com", "1", "0.1"))
        assertFalse(all.holds("203.0.113.7"))
        assertFalse(all.holds("127.0.0.1"))
        assertFalse(all.holds("2001:db8::1"))
        assertNull(DirectList.clean("10.0.0.1"))
        assertNull(DirectList.clean("::1"))
        assertNull(DirectList.clean("two words"))
        assertEquals("example.com", DirectList.clean(" Example.COM. "))
    }

    @Test
    fun whatAPersonTypes() {
        assertEquals(
            listOf("example.com", "foo.net", "bar.org", "=one.only", "wild.io"),
            DirectList.entries("https://Example.com/some/path, foo.net:8443  bar.org\n=One.Only ;*.wild.io example.com 10.0.0.1 ,, ="),
        )
        assertEquals(emptyList<String>(), DirectList.entries("   "))
        val typed = DirectList.typed("example.com =one.only")
        assertTrue(typed.holds("www.example.com"))
        assertTrue(typed.holds("one.only"))
        assertFalse(typed.holds("www.one.only"))
        // added to the list that comes with the app, not in place of it
        val both = list + typed
        assertTrue(both.holds("www.qq.com"))
        assertTrue(both.holds("www.example.com"))
        assertEquals(list.size + 2, both.size)
        assertEquals(0, DirectList.EMPTY.size)
        assertFalse(DirectList.EMPTY.holds("qq.com"))
    }

    @Test
    fun theListThatComesWithTheApp() {
        val file = File("src/main/assets/direct-cn.txt")
        val entries = file.readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }
        val bundled = file.useLines { DirectList.parse(it) }
        // every line is an entry, and none is written twice
        assertEquals(entries.size, bundled.size)
        assertTrue(bundled.size > 5000)
        for (name in listOf("www.qq.com", "weixin.qq.com", "www.wechat.com", "sgshort.wechat.com", "www.bilibili.com", "www.taobao.com", "www.baidu.com", "anything.cn", "a.b.gov.cn")) {
            assertTrue(name, bundled.holds(name))
        }
        for (name in listOf("www.google.com", "www.youtube.com", "www.instagram.com", "github.com", "www.tiktok.com", "www.apple.com", "www.wikipedia.org", "x.com", "example.com", "com", "net")) {
            assertFalse(name, bundled.holds(name))
        }
        // the endings it takes whole are China's own, never one that the rest of the world shares
        for (ending in listOf("com", "net", "org", "io", "co", "app", "dev", "info", "xyz", "top", "cc", "me", "tv", "hk", "tw", "jp", "us")) {
            assertFalse(ending, ending in entries)
            assertFalse(ending, bundled.holds("example.$ending"))
        }
    }
}
