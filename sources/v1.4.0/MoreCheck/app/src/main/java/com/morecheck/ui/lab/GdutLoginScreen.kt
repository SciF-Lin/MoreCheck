package com.morecheck.ui.lab

import android.annotation.SuppressLint
import android.graphics.Color
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * 「官方网址登录」页：打开广工统一身份认证页，用户自己输入账号密码。
 *
 * ## 密码零接触
 *
 * 本页只负责显示学校官方页面 + 观察 URL 跳转，**不读取、不保存、不传输**用户输入的任何
 * 账号密码——它们只存在于学校页面与学校服务器之间。这与参考项目 (gdut-help) 的做法一致，
 * 也是比「账号密码登录」更安全、更推荐的方式。
 *
 * ## 登录成功判定
 *
 * URL 回跳到 `jxfw.gdut.edu.cn` 且不含 `/login`、`/ssoLogin`（说明 CAS 已 302 回跳、
 * 教务已签发 JSESSIONID）时，回调 [onLoginSuccess]，由调用方关闭页面并拉取课表。
 * Cookie 由系统 [CookieManager] 共享，无需本页搬运。
 *
 * ## 安全边界
 *
 * 非白名单域名（gdut.edu.cn / qq.com 之外）的跳转直接拦截并停在错误态，
 * 防止钓鱼页诱导输入（对应参考项目的 `ALLOWED_HOSTS`）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GdutBrowserLoginScreen(
    loginUrl: String,
    onBack: () -> Unit,
    onLoginSuccess: () -> Unit,
    onError: (String) -> Unit
) {
    var loading by remember { mutableStateOf(true) }
    var blocked by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("广工统一认证") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                )
            )
        }
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (loading) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (blocked) {
                Text(
                    "检测到跳转到非广工官方页面，已停止加载。请确认网络环境后重试。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(16.dp)
                )
            }
            Box(Modifier.fillMaxSize().weight(1f)) {
                BrowserLoginWebView(
                    url = loginUrl,
                    onPageFinish = { loading = false },
                    onSuccess = onLoginSuccess,
                    onBlocked = { blocked = true; onError("已拦截非官方页面跳转") }
                )
            }
        }
    }
}

/** 持有最新回调的容器：WebViewClient 在 factory 里只创建一次，回调必须穿透到当前重组。 */
private class LoginWebViewHolder {
    var onPageFinish: () -> Unit = {}
    var onSuccess: () -> Unit = {}
    var onBlocked: () -> Unit = {}
    /** onSuccess 只触发一次，防止 shouldOverride 与 onPageFinished 双路径重复回调。 */
    var successFired = false
}

/** 承载 CAS 登录页的 WebView。回调经 [LoginWebViewHolder] 转发，避免持有过期的闭包。 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun BrowserLoginWebView(
    url: String,
    onPageFinish: () -> Unit,
    onSuccess: () -> Unit,
    onBlocked: () -> Unit
) {
    val holder = remember { LoginWebViewHolder() }
    holder.onPageFinish = onPageFinish
    holder.onSuccess = onSuccess
    holder.onBlocked = onBlocked

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
                setBackgroundColor(Color.WHITE)

                // Cookie 由系统 CookieManager 共享：这里显式打开，确保 WebView 会话能被 GdutCookieJar 读到。
                CookieManager.getInstance().setAcceptCookie(true)

                webViewClient = object : WebViewClient() {
                    private fun checkSuccess(targetUrl: String): Boolean {
                        if (holder.successFired) return false
                        val host = android.net.Uri.parse(targetUrl).host.orEmpty()
                        if (host == "jxfw.gdut.edu.cn" &&
                            !targetUrl.contains("/login", ignoreCase = true) &&
                            !targetUrl.contains("/ssoLogin", ignoreCase = true)
                        ) {
                            holder.successFired = true
                            holder.onSuccess()
                            return true
                        }
                        return false
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest
                    ): Boolean {
                        val target = request.url.toString()
                        val host = request.url.host.orEmpty()
                        // 白名单：学校域名 + 扫码登录可能用到的 qq.com（对应参考项目 ALLOWED_HOSTS）。
                        // ssoLogin 是回跳中转页，必须放行才能完成 CAS 握手。
                        val allowed = host == "authserver.gdut.edu.cn" ||
                            host == "jxfw.gdut.edu.cn" || host == "ehall.gdut.edu.cn" ||
                            host.endsWith(".gdut.edu.cn") ||
                            host == "qq.com" || host.endsWith(".qq.com")
                        if (!allowed) {
                            holder.onBlocked()
                            return true
                        }
                        return checkSuccess(target)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        holder.onPageFinish()
                        // 兜底：回跳若由 JS 发起、shouldOverride 未覆盖，这里再按当前 URL 判一次。
                        if (!url.isNullOrEmpty()) checkSuccess(url)
                    }
                }
                loadUrl(url)
            }
        }
    )
}
