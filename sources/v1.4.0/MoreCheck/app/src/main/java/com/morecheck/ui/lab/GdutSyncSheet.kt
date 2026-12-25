package com.morecheck.ui.lab

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import com.morecheck.data.gdut.GdutAuthClient
import com.morecheck.data.gdut.GdutTimetableParser
import com.morecheck.data.gdut.JwRepository

/**
 * 「同步课表」底部面板：两种登录方式 + 学期选择 + 拉取 + 来源管理。
 *
 * ## 两种登录方式（需求）
 *
 * - **官方网址登录**（[LoginMethod.BROWSER]，推荐）：按钮打开 [GdutBrowserLoginScreen]，
 *   用户在学校页面自己登录；成功后回跳回调本页，直接用共享 Cookie 拉课表。
 * - **账号密码登录**（[LoginMethod.PASSWORD]）：本页输入学号 + 密码，[GdutAuthClient.loginWithPassword]
 *   走 CAS 表单提交。密码仅用于本次请求，不落盘、不进日志。
 *
 * 两种方式登录后都进入同一条"取学期 → 拉取 → 解析 → 存档 → 刷新"链路，UI 不区分来源。
 *
 * ## 状态
 *
 * 全部用本 composable 的 `remember` 状态（面板是临时交互，不需要跨进程保存）。
 * 拉取在 `rememberCoroutineScope` 里跑，异常按类型给用户可读提示。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GdutSyncSheet(
    jwRepository: JwRepository,
    authClient: GdutAuthClient,
    isImported: Boolean,
    currentSemesterName: String?,
    /** 浏览器登录成功的信号（父组件在 WebView 回跳后置 true）。 */
    browserLoginSucceeded: Boolean,
    /** 消费掉成功信号，避免重复触发。 */
    onBrowserLoginConsumed: () -> Unit,
    onDismiss: () -> Unit,
    onOpenBrowser: () -> Unit,
    onFetched: (
        rawJson: String,
        weekOneMonday: String?,
        semesterCode: String,
        semesterName: String,
        parse: GdutTimetableParser.ParseResult
    ) -> Unit,
    onUseBuiltIn: () -> Unit,
    onMessage: (String) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    var method by remember { mutableStateOf(LoginMethod.BROWSER) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    var semesters by remember { mutableStateOf<List<GdutTimetableParser.Semester>>(emptyList()) }
    var selected by remember { mutableStateOf<GdutTimetableParser.Semester?>(null) }
    var semesterExpanded by remember { mutableStateOf(false) }

    var busy by remember { mutableStateOf(false) }
    var step by remember { mutableStateOf("") }
    var resultText by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }

    // "浏览器登录成功回调"由外部把标志位置 true 传进来（见 TimetableScreen 的组合）。
    // 这里用一个可空标志：null = 没等浏览器；true = 刚登录成功，可拉学期。
    // 实际拉取统一走 fetch() 函数，浏览器登录成功后由父组件触发 loadSemesters。

    /** 拉取学期列表（登录成功后调用）。 */
    suspend fun loadSemestersInternal() {
        busy = true
        errorText = null
        step = "正在读取学期列表…"
        try {
            val (list, currentSemester) = jwRepository.semesters()
            semesters = list
            selected = currentSemester
            if (list.isEmpty()) {
                errorText = "没有读取到学期，请确认已登录广工统一认证"
            } else {
                onMessage("登录成功，已读取 ${list.size} 个学期")
            }
        } catch (e: GdutAuthClient.GdutAuthRequired) {
            errorText = e.message
        } catch (e: Exception) {
            errorText = "读取学期失败：${e.message ?: "网络错误"}"
        } finally {
            busy = false
            step = ""
        }
    }

    /** 按当前选中学期拉取课表。 */
    suspend fun fetchInternal() {
        val semester = selected
        if (semester == null) { errorText = "请先选择学期"; return }
        busy = true
        errorText = null
        resultText = null
        try {
            step = "正在拉取课表…"
            val json = jwRepository.timetableJson(semester.code)
            step = "正在校准开学周次…"
            val monday = runCatching { jwRepository.weekOneMonday(semester.code) }.getOrNull()
            val parse = GdutTimetableParser.parse(json)
            if (parse.courses.isEmpty()) {
                errorText = "课表解析为空，可能是该学期暂无数据或教务返回异常"
            } else {
                onFetched(json, monday, semester.code, semester.name, parse)
                val warn = if (monday == null) "（未获取到开学周次，日期可能不准）" else ""
                resultText = "导入成功：${parse.courses.size} 门课，${parse.records} 条记录$warn"
                onMessage("课表已导入：${semester.name}")
            }
        } catch (e: GdutAuthClient.GdutAuthRequired) {
            errorText = e.message
        } catch (e: Exception) {
            errorText = "拉取失败：${e.message ?: "网络错误"}"
        } finally {
            busy = false
            step = ""
        }
    }

    // 账号密码登录：提交后取学期。
    suspend fun loginWithPasswordInternal() {
        if (username.isBlank() || password.isBlank()) {
            errorText = "请输入学号和密码"; return
        }
        busy = true
        errorText = null
        step = "正在登录广工统一认证…"
        try {
            authClient.loginWithPassword(username.trim(), password)
            password = "" // 登录成功立即从内存清除
            step = "正在读取学期列表…"
            val (list, currentSemester) = jwRepository.semesters()
            semesters = list
            selected = currentSemester
            onMessage("登录成功")
        } catch (e: GdutAuthClient.GdutAuthRequired) {
            errorText = e.message
        } catch (e: Exception) {
            errorText = "登录失败：${e.message ?: "网络错误"}"
        } finally {
            busy = false
            step = ""
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
        ) {
            Text("同步广工课表", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                "登录学校统一认证后，直接拉取教务系统的课表。数据仅保存在本机。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(16.dp))

            // 当前来源
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.CloudDownload, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("当前课表来源", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            if (isImported) "广工教务 · ${currentSemesterName ?: "已导入"}" else "内置课表",
                            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium
                        )
                    }
                    if (isImported) {
                        TextButton(onClick = {
                            onUseBuiltIn()
                            onMessage("已切回内置课表")
                        }) { Text("切回内置") }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))

            // 登录方式切换
            Text("选择登录方式", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(8.dp))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = method == LoginMethod.BROWSER,
                    onClick = { method = LoginMethod.BROWSER; errorText = null },
                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                    icon = { Icon(Icons.Filled.Language, contentDescription = null, modifier = Modifier.size(18.dp)) }
                ) { Text("官方网址登录") }
                SegmentedButton(
                    selected = method == LoginMethod.PASSWORD,
                    onClick = { method = LoginMethod.PASSWORD; errorText = null },
                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                    icon = { Icon(Icons.Filled.Person, contentDescription = null, modifier = Modifier.size(18.dp)) }
                ) { Text("账号密码登录") }
            }
            Spacer(Modifier.height(12.dp))

            when (method) {
                LoginMethod.BROWSER -> {
                    Text(
                        "打开学校官方登录页，由你自己输入账号密码。密码不经过本应用，更安全。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = onOpenBrowser,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy
                    ) {
                        Icon(Icons.Filled.Language, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("打开学校登录页")
                    }
                }
                LoginMethod.PASSWORD -> {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("学号") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("密码") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = { scope.launch { loginWithPasswordInternal() } },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy
                    ) { Text("登录并读取学期") }
                }
            }

            // 学期选择 + 拉取（登录成功后出现）
            if (semesters.isNotEmpty()) {
                Spacer(Modifier.height(20.dp))
                HorizontalDividerLocal()
                Spacer(Modifier.height(12.dp))
                Text("选择学期", style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.height(8.dp))
                SemesterDropdown(
                    semesters = semesters,
                    selected = selected,
                    expanded = semesterExpanded,
                    onExpandChange = { semesterExpanded = it },
                    onSelect = { selected = it; semesterExpanded = false }
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = { scope.launch { fetchInternal() } },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy && selected != null
                ) {
                    Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("拉取并导入课表")
                }
            }

            // 状态区
            if (busy) {
                Spacer(Modifier.height(16.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(step.ifEmpty { "处理中…" }, style = MaterialTheme.typography.bodySmall)
                }
            }
            errorText?.let {
                Spacer(Modifier.height(12.dp))
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            resultText?.let {
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    // 浏览器登录成功 → 回到面板后自动读学期。用 LaunchedEffect 监听标志。
    LaunchedEffect(browserLoginSucceeded) {
        if (browserLoginSucceeded) {
            onBrowserLoginConsumed()
            loadSemestersInternal()
        }
    }
}

private enum class LoginMethod { BROWSER, PASSWORD }

/** 轻量分隔线，避免为一条线引额外 remember。 */
@Composable
private fun HorizontalDividerLocal() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
}

/** 学期下拉选择。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SemesterDropdown(
    semesters: List<GdutTimetableParser.Semester>,
    selected: GdutTimetableParser.Semester?,
    expanded: Boolean,
    onExpandChange: (Boolean) -> Unit,
    onSelect: (GdutTimetableParser.Semester) -> Unit
) {
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = onExpandChange) {
        OutlinedTextField(
            value = selected?.let { "${it.name}（${it.code}）" } ?: "请选择学期",
            onValueChange = {},
            readOnly = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable, enabled = true),
            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { onExpandChange(false) }) {
            semesters.forEach { s ->
                DropdownMenuItem(
                    text = { Text("${s.name}（${s.code}）") },
                    onClick = { onSelect(s) }
                )
            }
        }
    }
}
