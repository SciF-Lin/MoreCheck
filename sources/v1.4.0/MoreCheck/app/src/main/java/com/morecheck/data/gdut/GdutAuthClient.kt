package com.morecheck.data.gdut

import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 广工统一认证 + 教务请求网关（原生移植自 gdut-help 的 `gdut-auth.ts` / `jw.ts`）。
 *
 * ## 两种登录方式，一套会话
 *
 * 1. **官方网址登录**（[loginByBrowser] 的配套流程在 UI 层）：WebView 打开学校 CAS 页面，
 *    用户自己输密码，Cookie 落进系统 [CookieManager]。本客户端用 [GdutCookieJar] 读同一份
 *    Cookie，因此浏览器登录完就能直接请求教务。**密码不经过本应用**——这是参考项目的主推方式。
 * 2. **账号密码登录**（[loginWithPassword]）：本应用按标准 CAS 表单提交账号密码，
 *    拿到 CASTGC + 教务 JSESSIONID 后写入同一个 CookieManager。
 *
 * 两种方式最终都收敛到"CookieManager 里有教务会话"这一个状态，之后 [request] /
 * [fetchSemesters] / [fetchTimetable] 完全共用，UI 层无需关心用户选了哪种。
 *
 * ## 三层保活（移植参考报告 §2.3）
 *
 * - Cookie 显式过期：见 [GdutCookieJar]（14 天 Expires）；
 * - CAS 静默续期：[request] 探测到登录页时先走 [trySilentRenew]，CASTGC 有效则零弹窗换会话并重放；
 * - 前台心跳：由 UI 层在课表页进入时调 [warmUp]（轻量请求一次），不在这里起常驻定时器——
 *   避免为课表这一个新入口在 Application 里挂一个全局轮询（参考项目是整 App 共用心跳，本应用不是）。
 *
 * ## 失败语义
 *
 * [GdutAuthRequired] 表示"认证失效且无法静默恢复"，UI 据此引导用户重新登录。
 * 网络 / 解析错误抛 [IOException] / [IllegalStateException]，UI 分别给不同提示。
 */
class GdutAuthClient {

    /** 认证失效（静默续期也失败）——UI 应引导重新登录。 */
    class GdutAuthRequired(message: String = "广工统一认证已失效，请重新登录") : Exception(message)

    private val cookieJar = GdutCookieJar()

    /** 广工专用 client：独立 CookieJar，但连接超时口径沿用全局 10s。 */
    private val client: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** CAS 登录地址（service 回跳教务 SSO）。 */
    private fun casLoginUrl(): String =
        "${GdutCookieJar.AUTH_ORIGIN_URL}/authserver/login?service=" +
            URLEncoder.encode("${GdutCookieJar.JW_ORIGIN_URL}/new/ssoLogin", "UTF-8")

    /** 浏览器登录入口地址（UI 层 WebView 用它）。 */
    fun browserLoginUrl(): String = casLoginUrl()

    /** 是否已有教务会话 Cookie（快速判断，不实际发请求）。 */
    fun looksConnected(): Boolean = cookieJar.hasJwSession()

    /**
     * 官方网址登录完成后的落地校验 + 会话预热。
     *
     * UI 层的 WebView 检测到回跳到教务域名（且不是 login/ssoLogin）后调用本方法：
     * 发一次轻量教务请求，确认 Cookie 确实可用、并触发 JSESSIONID 持久化。
     *
     * @return true 表示会话可用；false 表示 Cookie 无效/已过期。
     */
    suspend fun finishBrowserLogin(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            execute(warmUpRequest()).use { res ->
                !looksLikeLoginPage(res.body?.string().orEmpty())
            }
        }.getOrDefault(false)
    }

    /**
     * 账号密码登录：广工 CAS 表单提交（含前端密码加密）。
     *
     * 流程（2026-12-24 对 `authserver.gdut.edu.cn` 实测确认）：
     * 1. GET 登录页，抽取动态 `pwdEncryptSalt` / `lt` / `execution`；
     * 2. 用 [GdutPasswordEncryptor] 按学校 `encrypt.js` 的规则加密密码；
     * 3. POST `username` / `password`(密文) / `cllt=userNameLogin` / `dllt=generalLogin` /
     *    `lt` / `execution` / `_eventId=submit`，跟随 302 回跳教务；
     * 4. 校验教务会话是否建立。
     *
     * 首次登录无需验证码（`captchaSwitch=2` 且 `needCaptcha` 为空）；连续输错 5 次后学校会
     * 启用滑块验证码，此时无法用表单自动登录，报错引导改用「官方网址登录」。
     *
     * ⚠️ 密码仅在本次 POST 里出现，不写日志、不落盘。
     */
    suspend fun loginWithPassword(username: String, password: String): Unit = withContext(Dispatchers.IO) {
        if (username.isBlank() || password.isBlank()) throw IllegalArgumentException("账号或密码为空")

        // 1) GET 登录页，抽取动态盐与隐藏字段（同时让 GdutCookieJar 捕获 JSESSIONID/route）。
        val loginPage = execute(Request.Builder().url(casLoginUrl()).get().build()).use { res ->
            res.body?.string().orEmpty()
        }
        if (!looksLikeLoginPage(loginPage)) {
            // 已经处于登录态，直接去校验教务会话即可。
            if (verifySession()) return@withContext
        }
        val salt = extractHiddenById(loginPage, "pwdEncryptSalt").orEmpty()
        if (salt.isEmpty()) {
            throw GdutAuthRequired("未获取到学校登录加密参数，请改用「官方网址登录」")
        }
        val lt = extractHidden(loginPage, "lt").orEmpty()
        val execution = extractHidden(loginPage, "execution") ?: "e1s1"
        // 加密密码：复刻学校 encrypt.js（64 位随机前缀 + 密码，AES/CBC，key=动态盐）。
        val encryptedPassword = GdutPasswordEncryptor.encrypt(password, salt)

        // 2) POST，跟随重定向。CAS 成功后会 302 → jxfw/new/ssoLogin → 教务首页。
        val form = FormBody.Builder()
            .add("username", username.trim())
            .add("password", encryptedPassword)
            .add("lt", lt)
            .add("dllt", "generalLogin")
            .add("cllt", "userNameLogin")
            .add("execution", execution)
            .add("_eventId", "submit")
            .add("rememberMe", "true")
            .build()
        val finalBody = execute(
            Request.Builder()
                .url(casLoginUrl())
                .post(form)
                .header("Referer", casLoginUrl())
                .build()
        ).use { res -> res.body?.string().orEmpty() }

        if (looksLikeLoginPage(finalBody)) {
            // 服务端业务错误文案里会有「该账号非常用账号或用户名密码有误」；滑块验证码时为「滑块验证码」。
            val msg = when {
                finalBody.contains("滑块验证码") || finalBody.contains("needCaptcha = \"true\"") ->
                    "学校已要求滑块验证码，请改用「官方网址登录」"
                finalBody.contains("密码有误") || finalBody.contains("用户名密码") ->
                    "学号或密码错误"
                else -> "账号或密码错误，或学校登录页已改版；可改用「官方网址登录」"
            }
            throw GdutAuthRequired(msg)
        }

        // 3) 校验：教务会话是否真的建立。
        if (!verifySession()) throw GdutAuthRequired("登录未完成，请重试或改用官方网址登录")
    }

    /**
     * 统一教务请求网关：探测登录页 → 静默续期 → 重放一次 → 仍失败则抛 [GdutAuthRequired]。
     *
     * @param allowSilentRenew 探测类请求传 false（避免不存在的 action 触发假过期，见参考报告 §2.4）。
     */
    suspend fun request(
        path: String,
        method: String = "GET",
        form: Map<String, String> = emptyMap(),
        allowSilentRenew: Boolean = true
    ): String = withContext(Dispatchers.IO) {
        val url = if (path.startsWith("http")) path else "${GdutCookieJar.JW_ORIGIN_URL}$path"
        fun build() = Request.Builder()
            .url(url)
            .apply {
                if (method == "POST") {
                    val b = FormBody.Builder()
                    form.forEach { (k, v) -> b.add(k, v) }
                    post(b.build())
                }
            }
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Accept", "application/json, text/javascript, text/html, */*; q=0.01")
            .build()

        var body = execute(build()).use { it.body?.string().orEmpty() }
        if (looksLikeLoginPage(body)) {
            if (allowSilentRenew && trySilentRenew()) {
                body = execute(build()).use { it.body?.string().orEmpty() }
                if (looksLikeLoginPage(body)) throw GdutAuthRequired()
            } else {
                throw GdutAuthRequired()
            }
        }
        body
    }

    /** CAS 静默续期：CASTGC 有效时后台 302 换发新教务会话（零弹窗）。并发去重靠 synchronized。 */
    private suspend fun trySilentRenew(): Boolean = withContext(Dispatchers.IO) {
        synchronized(this@GdutAuthClient) {
            runCatching {
                execute(Request.Builder().url(casLoginUrl()).build()).use { res ->
                    !looksLikeLoginPage(res.body?.string().orEmpty())
                }
            }.getOrDefault(false)
        }
    }

    /** 轻量预热 + 会话校验：教务菜单页能正常返回即视为会话有效。 */
    private suspend fun verifySession(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val res = execute(warmUpRequest())
            res.use { !looksLikeLoginPage(it.body?.string().orEmpty()) }
        }.getOrDefault(false)
    }

    /** App 进入课表页时调一次，保持会话活跃（对应参考项目的前台心跳的一次触发）。 */
    suspend fun warmUp() = withContext(Dispatchers.IO) {
        if (!cookieJar.hasJwSession()) return@withContext
        runCatching { execute(warmUpRequest()).use { it.body?.close() } }
    }

    private fun warmUpRequest(): Request = Request.Builder()
        .url("${GdutCookieJar.JW_ORIGIN_URL}/xsgrkbcx!getXsgrbkList.action")
        .header("X-Requested-With", "XMLHttpRequest")
        .build()

    private fun execute(request: Request): okhttp3.Response = client.newCall(request).execute()

    /** 注销：清掉三个域名的 Cookie。 */
    fun disconnect() = cookieJar.clearAll()

    companion object {
        /** 响应体前 6000 字符命中这些特征，或 URL 落在 authserver，即判为"被踢回登录页"。 */
        fun looksLikeLoginPage(body: String): Boolean {
            val head = body.take(6000)
            return head.contains("authserver/login") ||
                head.contains("id=\"login_form\"") ||
                head.contains("id='login_form'") ||
                head.contains("统一身份认证")
        }

        /** 按 `<input id="...">` 抽 value（用于 `pwdEncryptSalt` 这类只有 id 没有 name 的隐藏项）。 */
        private fun extractHiddenById(html: String, id: String): String? {
            return Regex("<input[^>]*id=[\"']$id[\"'][^>]*>", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(0)
                ?.let { extractValueFromTag(it) }
        }

        /** 从单个 input 标签里抽 value 属性。 */
        private fun extractValueFromTag(tag: String): String? =
            Regex("value=[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
                .find(tag)?.groupValues?.get(1)

        /** 从 CAS 登录页 HTML 抽隐藏字段 value。 */
        private fun extractHidden(html: String, name: String): String? {
            val patterns = listOf(
                "name=[\"']$name[\"'][^>]*value=[\"']([^\"']*)[\"']",
                "value=[\"']([^\"']*)[\"'][^>]*name=[\"']$name[\"']"
            )
            for (p in patterns) {
                Regex(p, RegexOption.IGNORE_CASE).find(html)?.let {
                    val v = it.groupValues[1]
                    if (v.isNotEmpty()) return v
                }
            }
            return null
        }
    }
}
