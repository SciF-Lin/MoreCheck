package com.morecheck.data.gdut

import android.webkit.CookieManager
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * 广工登录的 Cookie 桥接层：让 **WebView 官方登录** 与 **OkHttp 教务请求** 共用同一份 Cookie。
 *
 * ## 为什么用 WebView CookieManager 当唯一存储
 *
 * 两种登录方式拿到会话的途径不同：
 * - 「官方网址登录」在 WebView 里完成，Cookie 落在系统 [CookieManager]；
 * - 「账号密码登录」走 OkHttp，Cookie 落在 OkHttp 自己的 CookieJar。
 *
 * 若各存各的，用户在 WebView 登录后就拉不到课表。参考项目（Capacitor）的做法是让
 * CapacitorHttp 与 WebView 共享同一个 CookieManager。这里照搬这个思路：
 * CookieManager 是**唯一真相源**，OkHttp 通过本 [CookieJar] 读它、写回它。
 * 于是两种登录方式殊途同归，且 WebView 登录态天然可用于后台心跳。
 *
 * ## 显式过期（保活第一层）
 *
 * 系统 CookieManager 里的**会话级 Cookie**（无 Expires）在冷启动后可能被清掉，
 * 表现为"每次重开 App 都要重新登录"。写回时统一加 14 天显式 Expires，
 * 与参考项目 `COOKIE_PERSIST_DAYS` 同口径，把会话 Cookie 变成持久 Cookie。
 *
 * ## 线程安全
 *
 * CookieManager 自身是线程安全的单例；本类不额外持有可变状态，读写都直接穿透到它。
 */
class GdutCookieJar : CookieJar {

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val raw = synchronized(CookieManager.getInstance()) {
            runCatching { CookieManager.getInstance().getCookie(url.toString()) }.getOrNull()
        } ?: return emptyList()
        // getCookie 返回 "a=1; b=2"，没有属性；逐个用请求 URL 解析成 hostOnly Cookie。
        // 分别请求 authserver / jxfw 时会各自读到该域下的 Cookie，符合 CAS 会话结构。
        return raw.split(';').mapNotNull { part ->
            runCatching { Cookie.parse(url, part.trim()) }.getOrNull()
        }
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val manager = CookieManager.getInstance()
        synchronized(manager) {
            for (cookie in cookies) {
                runCatching {
                    val sb = StringBuilder()
                    sb.append(cookie.name).append('=').append(cookie.value)
                    // Domain 只在 domain cookie 时写；hostOnly cookie 不写，避免跨域串味。
                    if (!cookie.hostOnly) sb.append("; Domain=").append(cookie.domain)
                    sb.append("; Path=").append(cookie.path)
                    sb.append("; Expires=").append(expiresIn(days = COOKIE_PERSIST_DAYS))
                    if (cookie.secure) sb.append("; Secure")
                    manager.setCookie(url.toString(), sb.toString())
                }
            }
            runCatching { manager.flush() }
        }
    }

    /** 是否已有教务会话 Cookie（用于快速判断"看起来已登录"）。 */
    fun hasJwSession(): Boolean {
        val raw = synchronized(CookieManager.getInstance()) {
            runCatching { CookieManager.getInstance().getCookie(JW_ORIGIN_URL) }.getOrNull()
        }.orEmpty()
        return raw.contains("JSESSIONID=")
    }

    /** 清掉广工三个域名的 Cookie（注销）。 */
    fun clearAll() {
        val manager = CookieManager.getInstance()
        synchronized(manager) {
            for (origin in listOf(AUTH_ORIGIN_URL, JW_ORIGIN_URL, EHALL_ORIGIN_URL)) {
                runCatching {
                    val raw = manager.getCookie(origin).orEmpty()
                    for (part in raw.split(';')) {
                        val name = part.trim().substringBefore('=')
                        if (name.isNotEmpty()) {
                            manager.setCookie(origin, "$name=; Expires=${expiresIn(days = -1)}; Path=/")
                        }
                    }
                }
            }
            runCatching { manager.flush() }
        }
    }

    companion object {
        const val AUTH_ORIGIN_URL = "https://authserver.gdut.edu.cn"
        const val JW_ORIGIN_URL = "https://jxfw.gdut.edu.cn"
        const val EHALL_ORIGIN_URL = "https://ehall.gdut.edu.cn"

        private const val COOKIE_PERSIST_DAYS = 14

        /** RFC 1123 格式的过期时间（Cookie 规范要求的格式，与 Locale 无关）。 */
        private fun expiresIn(days: Int): String {
            val cal = Calendar.getInstance(TimeZone.getTimeZone("GMT"))
            cal.add(Calendar.DAY_OF_YEAR, days)
            return String.format(
                Locale.US, "%s, %02d %s %04d %02d:%02d:%02d GMT",
                WEEKDAYS[cal.get(Calendar.DAY_OF_WEEK) - 1],
                cal.get(Calendar.DAY_OF_MONTH),
                MONTHS[cal.get(Calendar.MONTH)],
                cal.get(Calendar.YEAR),
                cal.get(Calendar.HOUR_OF_DAY),
                cal.get(Calendar.MINUTE),
                cal.get(Calendar.SECOND)
            )
        }

        private val WEEKDAYS = arrayOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
        private val MONTHS = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    }
}
