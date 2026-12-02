package com.tamson.omsauto

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

class MainActivity : ComponentActivity() {

    private lateinit var engine: OmsEngine
    private var webViewRef: WebView? = null
    private var pageLoadedDeferred: CompletableDeferred<Unit>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = OmsEngine(this)

        setContent {
            OmsAutoApp(
                engine = engine,
                onCreateWebView = { wv -> setupWebView(wv) },
                onExecuteCycle = { scope -> runAutomationCycle(scope) },
                onScanReports = { scope -> collectReportsFromWeb(scope) }
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(wv: WebView) {
        webViewRef = wv
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, true)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString = userAgentString.replace("; wv", "")
        }
        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoadedDeferred?.complete(Unit)
                val s = engine.state.value.settings
                if (url?.contains("/login") == true && s.autoLogin && s.username.isNotBlank() && s.password.isNotBlank()) {
                    view?.evaluateJavascript(OmsJsBridge.buildAutoLoginScript(s.username, s.password), null)
                }
            }
        }
        if (wv.url == null) {
            wv.loadUrl("https://oms.tamsonfashion.com/reports")
        }
    }

    private suspend fun navigateAndWait(url: String, timeoutMs: Long = 15000L): Boolean {
        val wv = webViewRef ?: return false
        pageLoadedDeferred = CompletableDeferred()
        withContext(Dispatchers.Main) { wv.loadUrl(url) }
        return withContext(Dispatchers.Main) {
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                pageLoadedDeferred?.await()
                true
            } ?: false
        }
    }

    private suspend fun evalJs(js: String, timeoutMs: Long = 25000L): String? {
        val wv = webViewRef ?: return null
        val deferred = CompletableDeferred<String>()
        withContext(Dispatchers.Main) {
            wv.evaluateJavascript(js) { res ->
                if (!deferred.isCompleted) deferred.complete(res ?: "")
            }
        }
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { deferred.await() }
    }

    private fun collectReportsFromWeb(scope: kotlinx.coroutines.CoroutineScope) {
        scope.launch {
            engine.log("Đang thu thập dữ liệu OMS Reports...")
            navigateAndWait("https://oms.tamsonfashion.com/reports")
            delay(2000)
            val raw = evalJs(OmsJsBridge.buildCollectReportsScript(engine.cancelKeywordsJsonArray()))
            if (!raw.isNullOrBlank()) engine.applyReportsJson(raw)
            else engine.log("Không lấy được dữ liệu Reports.", "error")
        }
    }

    private fun runAutomationCycle(scope: kotlinx.coroutines.CoroutineScope) {
        scope.launch {
            if (engine.state.value.runState == "running") return@launch
            engine.setRunState("running")
            engine.log("Bắt đầu chu kỳ tự động...")

            while (engine.state.value.runState == "running") {
                val okReports = navigateAndWait("https://oms.tamsonfashion.com/reports")
                if (okReports) {
                    delay(2000)
                    val repRaw = evalJs(OmsJsBridge.buildCollectReportsScript(engine.cancelKeywordsJsonArray()))
                    if (!repRaw.isNullOrBlank()) engine.applyReportsJson(repRaw)
                }

                withContext(Dispatchers.IO) { engine.fetchCsvSync() }

                val st = engine.state.value
                val eodKeys = st.eodItems.map { OmsEngine.canonKey(it.code) }.toSet()
                val pending = st.queue.filter { o ->
                    val baseOk = o.eligible && !o.manualBlock && !o.cancelled
                    if (st.eodMode) baseOk && eodKeys.contains(OmsEngine.canonKey(o.tamson)) else baseOk
                }

                if (pending.isEmpty()) {
                    engine.log("Không có đơn đủ điều kiện xử lý ở chu kỳ này.")
                } else {
                    engine.log("Xử lý ${pending.size} đơn...")
                    for ((idx, order) in pending.withIndex()) {
                        if (engine.state.value.runState != "running") break
                        while (engine.state.value.runState == "paused") delay(500)
                        if (engine.state.value.runState == "stopped") break

                        engine.log("[${idx + 1}/${pending.size}] ${order.tamson} -> ${order.dvvc}")
                        navigateAndWait("https://oms.tamsonfashion.com/pack?order_number=${order.tamson}")
                        delay(1200)

                        val js = OmsJsBridge.buildPackAndDvvcScript(
                            orderCode = order.tamson,
                            dvvcCode = order.dvvc,
                            cancelKeywordsJson = engine.cancelKeywordsJsonArray(),
                            packRetries = engine.state.value.settings.packRetries,
                            dvvcRetries = engine.state.value.settings.dvvcRetries
                        )
                        val status = parseResultStatus(evalJs(js, 30000L))
                        when (status) {
                            "SUCCESS", "ALREADY_DONE" -> {
                                engine.markOrderResult(order.tamson, true, "Hoàn thành")
                                engine.log("Hoàn tất ${order.tamson}")
                            }
                            "CANCELLED_PACK" -> {
                                engine.markOrderResult(order.tamson, false, "ĐƠN HỦY")
                                engine.log("Đơn ${order.tamson} đã hủy — chặn đóng gói!", "error")
                            }
                            "CANCELLED_PACKED" -> {
                                engine.markOrderResult(order.tamson, false, "ĐƠN HỦY (đã đóng gói)")
                                engine.log("Đơn ${order.tamson} ĐÃ ĐÓNG GÓI nhưng bị hủy!", "error")
                            }
                            "LOGIN_REQUIRED" -> {
                                engine.log("Phiên đăng nhập hết hạn — tạm dừng.", "error")
                                engine.setRunState("paused")
                                break
                            }
                            else -> {
                                engine.markOrderResult(order.tamson, false, status)
                                engine.log("Lỗi ${order.tamson}: $status", "error")
                            }
                        }

                        val delayMs = (engine.state.value.settings.orderDelaySec * 1000.0).toLong().coerceAtLeast(0L)
                        if (delayMs > 0 && idx < pending.lastIndex) delay(delayMs)
                    }
                }

                if (engine.state.value.runState != "running") break

                val s = engine.state.value.settings
                val isEvening = java.time.LocalTime.now().hour >= s.eveningHour
                val intervalMin = if (isEvening) s.eveningIntervalMin else s.dayIntervalMin
                val waitMs = (intervalMin * 60_000.0).toLong().coerceAtLeast(30_000L)
                engine.log("Chờ $intervalMin phút cho chu kỳ tiếp theo...")
                var elapsed = 0L
                while (elapsed < waitMs && engine.state.value.runState == "running") {
                    delay(1000L)
                    elapsed += 1000L
                }
            }
            if (engine.state.value.runState == "stopped") engine.log("Đã dừng hẳn tự động hóa.", "warn")
        }
    }

    private fun parseResultStatus(raw: String?): String {
        if (raw.isNullOrBlank()) return "NO_RESPONSE"
        return try {
            val outer = raw.trim().removeSurrounding("\"").replace("\\\"", "\"").replace("\\\\", "\\")
            JSONObject(outer).optString("status", "ERROR")
        } catch (_: Exception) {
            "PARSE_ERROR"
        }
    }
}

@Composable
private fun OmsAutoApp(
    engine: OmsEngine,
    onCreateWebView: (WebView) -> Unit,
    onExecuteCycle: (kotlinx.coroutines.CoroutineScope) -> Unit,
    onScanReports: (kotlinx.coroutines.CoroutineScope) -> Unit
) {
    val state by engine.state.collectAsState()
    val scope = rememberCoroutineScope()
    var selectedTab by remember { mutableIntStateOf(0) }

    val cpnTotal = remember(state.queue) {
        state.queue.count {
            val d = it.dvvc.lowercase(Locale.ROOT).trim()
            d == "dvvc.vippost" || d == "dvvc.v60"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0F1115))
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("OMS Auto Đẩy ĐVVC", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Surface(
                color = when (state.runState) {
                    "running" -> Color(0xFF16401F)
                    "paused" -> Color(0xFF47380F)
                    "stopped" -> Color(0xFF401616)
                    else -> Color(0xFF2A2E38)
                },
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(state.runState.uppercase(Locale.ROOT), color = Color.White, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
            }
        }

        if (state.cancelAlerts.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF7F1D1D), RoundedCornerShape(8.dp))
                    .border(1.dp, Color(0xFFEF4444), RoundedCornerShape(8.dp))
                    .padding(10.dp)
            ) {
                Text("CẢNH BÁO ĐƠN HỦY (${state.cancelAlerts.size})", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                state.cancelAlerts.take(5).forEach { Text("• $it", color = Color(0xFFFECACA), fontSize = 12.sp) }
            }
        }

        Spacer(Modifier.height(8.dp))
        TabRow(selectedTabIndex = selectedTab, containerColor = Color(0xFF1A1D24), contentColor = Color.White) {
            Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Điều khiển") })
            Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Bắn cuối ngày") })
            Tab(selected = selectedTab == 2, onClick = { selectedTab = 2 }, text = { Text("Cài đặt") })
        }

        Spacer(Modifier.height(8.dp))
        Box(modifier = Modifier.weight(1f)) {
            when (selectedTab) {
                0 -> ControlTab(state, cpnTotal, { onExecuteCycle(scope) }, { engine.setRunState("paused") }, { engine.setRunState("running") }, { engine.setRunState("stopped") }, { onScanReports(scope) })
                1 -> EodTab(state, { engine.setEodMode(it) }, { engine.addEodScan(it) }, { engine.removeEodCode(it) }, { engine.clearEodCodes() }, {
                    scope.launch {
                        withContext(Dispatchers.IO) { engine.fetchCsvSync() }
                        onScanReports(scope)
                    }
                })
                2 -> SettingsTab(state.settings) { engine.updateSettings(it) }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text("Phiên OMS (WebView)", color = Color(0xFF9CA3AF), fontSize = 11.sp)
        AndroidView(
            factory = { ctx -> WebView(ctx).apply { onCreateWebView(this) } },
            modifier = Modifier.fillMaxWidth().height(180.dp).border(1.dp, Color(0xFF2A2E38), RoundedCornerShape(8.dp))
        )
    }
}

@Composable
private fun ControlTab(
    state: EngineUiState, cpnTotal: Int,
    onStart: () -> Unit, onPause: () -> Unit, onResume: () -> Unit, onStop: () -> Unit, onScanReports: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().background(Color(0xFF16401F), RoundedCornerShape(8.dp)).padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("CPN hôm nay (Vippost + V60)", color = Color(0xFFA3E6B0), fontSize = 12.sp)
                Text("$cpnTotal đơn", color = Color(0xFF4ADE80), fontSize = 22.sp, fontWeight = FontWeight.Bold)
            }
            Text("Xong: ${state.totalDone} | Lỗi: ${state.totalError}", color = Color.White, fontSize = 12.sp)
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onStart, modifier = Modifier.weight(1f)) { Text("Bắt đầu") }
            Button(onClick = if (state.runState == "paused") onResume else onPause, modifier = Modifier.weight(1f)) {
                Text(if (state.runState == "paused") "Tiếp tục" else "Tạm dừng")
            }
            Button(onClick = onStop, modifier = Modifier.weight(1f)) { Text("Dừng") }
        }
        Spacer(Modifier.height(6.dp))
        OutlinedButton(onClick = onScanReports, modifier = Modifier.fillMaxWidth()) { Text("Thu thập dữ liệu Reports ngay") }
        Spacer(Modifier.height(8.dp))
        Text("Nhật ký", color = Color(0xFF9CA3AF), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        LazyColumn(modifier = Modifier.fillMaxSize().background(Color(0xFF1A1D24), RoundedCornerShape(8.dp)).padding(8.dp)) {
            items(state.logs.reversed()) { entry ->
                val color = when (entry.level) { "error" -> Color(0xFFF87171); "warn" -> Color(0xFFFACC15); else -> Color(0xFFE5E7EB) }
                Text("[${entry.time}] ${entry.text}", color = color, fontSize = 11.sp, modifier = Modifier.padding(vertical = 2.dp))
            }
        }
    }
}

@Composable
private fun EodTab(
    state: EngineUiState, onToggleMode: (Boolean) -> Unit, onAddCodes: (String) -> Unit,
    onRemoveCode: (String) -> Unit, onClearAll: () -> Unit, onRefreshData: () -> Unit
) {
    var inputText by remember { mutableStateOf("") }
    Column(modifier = Modifier.fillMaxSize()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Chỉ xử lý đơn đã bắn", color = Color.White, fontWeight = FontWeight.SemiBold)
            Switch(checked = state.eodMode, onCheckedChange = onToggleMode)
        }
        OutlinedTextField(value = inputText, onValueChange = { inputText = it }, label = { Text("Quét hoặc nhập mã đơn") }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onAddCodes(inputText); inputText = "" }, modifier = Modifier.weight(1f)) { Text("Thêm mã") }
            OutlinedButton(onClick = onRefreshData, modifier = Modifier.weight(1f)) { Text("Làm mới") }
            OutlinedButton(onClick = onClearAll) { Text("Xóa hết") }
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            items(state.eodItems, key = { it.code }) { item ->
                val bg = when { item.sev == 0 -> Color(0xFF7F1D1D); item.sev <= 2 -> Color(0xFF4A2511); item.sev < 8 -> Color(0xFF47380F); else -> Color(0xFF1A1D24) }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).background(bg, RoundedCornerShape(6.dp)).padding(8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("${item.code} (${item.at})", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Text(item.label, color = Color(0xFFE5E7EB), fontSize = 11.sp)
                    }
                    TextButton(onClick = { onRemoveCode(item.code) }) { Text("Xóa", color = Color.White, fontSize = 11.sp) }
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(initial: AppSettings, onSave: (AppSettings) -> Unit) {
    var sheetUrl by remember(initial) { mutableStateOf(initial.sheetCsvUrl) }
    var dayMin by remember(initial) { mutableStateOf(initial.dayIntervalMin.toString()) }
    var eveMin by remember(initial) { mutableStateOf(initial.eveningIntervalMin.toString()) }
    var holdList by remember(initial) { mutableStateOf(initial.holdList) }
    var vipList by remember(initial) { mutableStateOf(initial.vippostList) }
    var v60List by remember(initial) { mutableStateOf(initial.v60List) }
    var cancelKw by remember(initial) { mutableStateOf(initial.cancelKeywords) }
    var autoLogin by remember(initial) { mutableStateOf(initial.autoLogin) }
    var username by remember(initial) { mutableStateOf(initial.username) }
    var password by remember(initial) { mutableStateOf(initial.password) }

    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        OutlinedTextField(value = sheetUrl, onValueChange = { sheetUrl = it }, label = { Text("Link CSV Google Sheet") }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = dayMin, onValueChange = { dayMin = it }, label = { Text("Chu kỳ ngày (phút)") }, modifier = Modifier.weight(1f))
            OutlinedTextField(value = eveMin, onValueChange = { eveMin = it }, label = { Text("Chu kỳ tối (phút)") }, modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Tự động đăng nhập OMS", color = Color.White, modifier = Modifier.weight(1f))
            Switch(checked = autoLogin, onCheckedChange = { autoLogin = it })
        }
        if (autoLogin) {
            OutlinedTextField(value = username, onValueChange = { username = it }, label = { Text("Username") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = password, onValueChange = { password = it }, label = { Text("Password") }, modifier = Modifier.fillMaxWidth())
        }
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(value = holdList, onValueChange = { holdList = it }, label = { Text("Danh sách Hold") }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(value = vipList, onValueChange = { vipList = it }, label = { Text("Danh sách VIPPOST") }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(value = v60List, onValueChange = { v60List = it }, label = { Text("Danh sách V60") }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(value = cancelKw, onValueChange = { cancelKw = it }, label = { Text("Từ khóa đơn hủy") }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = {
                onSave(initial.copy(
                    sheetCsvUrl = sheetUrl,
                    dayIntervalMin = dayMin.toDoubleOrNull() ?: initial.dayIntervalMin,
                    eveningIntervalMin = eveMin.toDoubleOrNull() ?: initial.eveningIntervalMin,
                    autoLogin = autoLogin,
                    username = username,
                    password = password,
                    holdList = holdList,
                    vippostList = vipList,
                    v60List = v60List,
                    cancelKeywords = cancelKw
                ))
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Lưu cài đặt") }
    }
}
