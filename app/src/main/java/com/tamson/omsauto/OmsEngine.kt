package com.tamson.omsauto

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class AppSettings(
    val sheetCsvUrl: String = "https://docs.google.com/spreadsheets/d/1xQByLibVp2AJd_wBpOVevjD-7rkk1u8FOU1j4GiYP4c/export?format=csv&gid=1313568501",
    val eveningHour: Int = 16,
    val eveningIntervalMin: Double = 5.0,
    val dayIntervalMin: Double = 15.0,
    val autoLogin: Boolean = false,
    val username: String = "",
    val password: String = "",
    val orderDelaySec: Double = 4.0,
    val packRetries: Int = 3,
    val dvvcRetries: Int = 5,
    val holdList: String = "",
    val vippostList: String = "",
    val v60List: String = "",
    val cancelKeywords: String = "Cancelled\nCanceled\nĐã hủy\nHủy"
)

data class OrderItem(
    val tamson: String,
    val dvvc: String,
    val status: String = "",
    val manualBlock: Boolean = false,
    val eligible: Boolean = false,
    val cancelled: Boolean = false
)

data class EodScanItem(
    val code: String,
    val at: String,
    val dvvc: String,
    val sev: Int,
    val label: String,
    val problem: Boolean
)

data class LogEntry(
    val time: String,
    val text: String,
    val level: String = "info"
)

data class EngineUiState(
    val runState: String = "idle",
    val settings: AppSettings = AppSettings(),
    val queue: List<OrderItem> = emptyList(),
    val totalDone: Int = 0,
    val totalError: Int = 0,
    val eodMode: Boolean = false,
    val eodItems: List<EodScanItem> = emptyList(),
    val cancelAlerts: List<String> = emptyList(),
    val logs: List<LogEntry> = emptyList()
)

class OmsEngine(context: Context) {
    private val prefs = context.getSharedPreferences("oms_auto_prefs", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<EngineUiState> = _state.asStateFlow()

    private val eligibleSet = mutableSetOf<String>()
    private val cancelledSet = mutableSetOf<String>()
    private val packedSet = mutableSetOf<String>()
    private val eodCodes = linkedMapOf<String, String>()
    private var eodDate: String = todayStr()

    companion object {
        val SUPPORTED_DVVC = setOf("dvvc.vippost", "dvvc.grab", "dvvc.hoatoc", "dvvc.tructiep", "dvvc.v60")
        private val TAMSON_PREFIX_REGEX = Regex("^\\s*TAMSON[\\s:#_-]*", RegexOption.IGNORE_CASE)

        fun todayStr(): String = LocalDate.now().toString()
        fun nowTimeStr(): String = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))

        fun canonKey(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            return Normalizer.normalize(raw, Normalizer.Form.NFD)
                .replace(Regex("[\\u0300-\\u036f]"), "")
                .uppercase(Locale.ROOT)
                .replace(TAMSON_PREFIX_REGEX, "")
                .replace(Regex("\\s+"), "")
                .trim()
        }

        fun normalizeCode(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            val stripped = raw.trim().replace(TAMSON_PREFIX_REGEX, "").trim()
            val norm = Normalizer.normalize(stripped, Normalizer.Form.NFD)
                .replace(Regex("[\\u0300-\\u036f]"), "")
            val m = Regex("\\d.*$", RegexOption.DOT_MATCHES_ALL).find(norm)
            return (m?.value ?: norm).trim()
        }

        fun parseCodeSet(text: String): Set<String> =
            text.split(Regex("[\\n,;\\t]+"))
                .map { normalizeCode(it) }
                .filter { it.isNotEmpty() }
                .toSet()
    }

    private fun loadInitialState(): EngineUiState {
        val def = AppSettings()
        val s = AppSettings(
            sheetCsvUrl = prefs.getString("sheetCsvUrl", def.sheetCsvUrl) ?: def.sheetCsvUrl,
            eveningHour = prefs.getInt("eveningHour", 16),
            eveningIntervalMin = prefs.getFloat("eveningIntervalMin", 5f).toDouble(),
            dayIntervalMin = prefs.getFloat("dayIntervalMin", 15f).toDouble(),
            autoLogin = prefs.getBoolean("autoLogin", false),
            username = prefs.getString("username", "") ?: "",
            password = prefs.getString("password", "") ?: "",
            orderDelaySec = prefs.getFloat("orderDelaySec", 4f).toDouble(),
            packRetries = prefs.getInt("packRetries", 3),
            dvvcRetries = prefs.getInt("dvvcRetries", 5),
            holdList = prefs.getString("holdList", "") ?: "",
            vippostList = prefs.getString("vippostList", "") ?: "",
            v60List = prefs.getString("v60List", "") ?: "",
            cancelKeywords = prefs.getString("cancelKeywords", def.cancelKeywords) ?: def.cancelKeywords
        )
        return EngineUiState(
            settings = s,
            eodMode = prefs.getBoolean("eodMode", false),
            totalDone = prefs.getInt("totalDone", 0),
            totalError = prefs.getInt("totalError", 0),
            logs = listOf(LogEntry(nowTimeStr(), "Ứng dụng Android OMS Auto đã sẵn sàng."))
        )
    }

    fun log(text: String, level: String = "info") {
        val cur = _state.value
        _state.value = cur.copy(logs = (cur.logs + LogEntry(nowTimeStr(), text, level)).takeLast(200))
    }

    fun updateSettings(newSettings: AppSettings) {
        prefs.edit()
            .putString("sheetCsvUrl", newSettings.sheetCsvUrl.trim())
            .putInt("eveningHour", newSettings.eveningHour.coerceIn(0, 23))
            .putFloat("eveningIntervalMin", newSettings.eveningIntervalMin.coerceAtLeast(0.5).toFloat())
            .putFloat("dayIntervalMin", newSettings.dayIntervalMin.coerceAtLeast(0.5).toFloat())
            .putBoolean("autoLogin", newSettings.autoLogin)
            .putString("username", newSettings.username)
            .putString("password", newSettings.password)
            .putFloat("orderDelaySec", newSettings.orderDelaySec.coerceAtLeast(0.0).toFloat())
            .putInt("packRetries", newSettings.packRetries.coerceAtLeast(1))
            .putInt("dvvcRetries", newSettings.dvvcRetries.coerceAtLeast(1))
            .putString("holdList", newSettings.holdList)
            .putString("vippostList", newSettings.vippostList)
            .putString("v60List", newSettings.v60List)
            .putString("cancelKeywords", newSettings.cancelKeywords)
            .apply()
        _state.value = _state.value.copy(settings = newSettings)
        reclassifyEod()
        log("Đã lưu cài đặt.")
    }

    fun setRunState(nextState: String) {
        _state.value = _state.value.copy(runState = nextState)
    }

    fun setEodMode(enabled: Boolean) {
        checkDailyReset()
        prefs.edit().putBoolean("eodMode", enabled).apply()
        _state.value = _state.value.copy(eodMode = enabled)
        log(if (enabled) "BẬT chế độ cuối ngày." else "TẮT chế độ cuối ngày.", if (enabled) "warn" else "info")
    }

    fun addEodScan(rawText: String) {
        checkDailyReset()
        val codes = rawText.split(Regex("[\\n\\r,;\\t ]+")).map { normalizeCode(it) }.filter { it.isNotEmpty() }
        if (codes.isEmpty()) return
        for (c in codes) if (!eodCodes.containsKey(c)) eodCodes[c] = nowTimeStr()
        reclassifyEod()
    }

    fun removeEodCode(code: String) {
        eodCodes.remove(code)
        reclassifyEod()
    }

    fun clearEodCodes() {
        eodCodes.clear()
        reclassifyEod()
        log("Đã xóa danh sách đơn bắn cuối ngày.", "warn")
    }

    private fun checkDailyReset() {
        val today = todayStr()
        if (eodDate != today) {
            eodDate = today
            eodCodes.clear()
            prefs.edit().putBoolean("eodMode", false).apply()
            _state.value = _state.value.copy(eodMode = false, eodItems = emptyList())
        }
    }

    fun reclassifyEod() {
        val cur = _state.value
        val holdKeys = parseCodeSet(cur.settings.holdList).map { canonKey(it) }.toSet()
        val byKey = cur.queue.associateBy { canonKey(it.tamson) }
        val alerts = mutableListOf<String>()

        val items = eodCodes.map { (code, at) ->
            val k = canonKey(code)
            val order = byKey[k]
            val wasPacked = packedSet.contains(k) || order?.status == "Hoàn thành"

            val (sev, label) = when {
                cancelledSet.contains(k) || order?.cancelled == true -> {
                    val txt = if (wasPacked) "ĐƠN HỦY — ĐÃ ĐÓNG GÓI, RÚT KIỆN NGAY!" else "ĐƠN HỦY — rút khỏi kiện hàng!"
                    alerts.add("$code: $txt")
                    0 to txt
                }
                wasPacked -> 9 to "Đã hoàn thành"
                order?.status == "Lỗi Đóng Gói" || order?.status == "Lỗi ĐVVC" -> 1 to "Lỗi xử lý: ${order.status}"
                order?.manualBlock == true || holdKeys.contains(k) -> 2 to "Đang HOLD — không được gửi"
                order == null -> 2 to "Không thấy trong Sheet / danh sách ĐVVC"
                !SUPPORTED_DVVC.contains(order.dvvc.lowercase(Locale.ROOT).trim()) -> 2 to "Mã ĐVVC không hỗ trợ: ${order.dvvc}"
                eligibleSet.contains(k) -> 8 to "Sẵn sàng đẩy (${order.dvvc})"
                else -> 3 to "Chưa có trên Reports hoặc sai Destination"
            }

            EodScanItem(code, at, order?.dvvc ?: "", sev, label, sev < 8)
        }.sortedBy { it.sev }

        _state.value = _state.value.copy(eodItems = items, cancelAlerts = alerts.distinct())
    }

    fun fetchCsvSync(): Boolean {
        val urlStr = _state.value.settings.sheetCsvUrl.trim()
        if (urlStr.isEmpty()) return false
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 15000
                requestMethod = "GET"
                setRequestProperty("Cache-Control", "no-cache")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            if (body.trimStart().startsWith("<!doctype", true) || body.trimStart().startsWith("<html", true)) {
                log("Sheet trả về HTML thay vì CSV — hãy bật chia sẻ công khai.", "error")
                return false
            }
            val pairs = extractPairsFromCsv(body)
            val s = _state.value.settings
            val holdSet = parseCodeSet(s.holdList).map { canonKey(it) }.toSet()
            val vipSet = parseCodeSet(s.vippostList)
            val v60Set = parseCodeSet(s.v60List)

            val merged = linkedMapOf<String, String>()
            for ((tamson, dvvc) in pairs) merged[tamson] = dvvc
            for (code in vipSet) merged[code] = "dvvc.vippost"
            for (code in v60Set) merged[code] = "dvvc.v60"

            val existingStatus = _state.value.queue.associate { canonKey(it.tamson) to it.status }
            val nextQueue = merged.map { (tamson, dvvc) ->
                val k = canonKey(tamson)
                OrderItem(
                    tamson = tamson,
                    dvvc = dvvc,
                    status = existingStatus[k] ?: "",
                    manualBlock = holdSet.contains(k),
                    eligible = !cancelledSet.contains(k) && eligibleSet.contains(k),
                    cancelled = cancelledSet.contains(k)
                )
            }
            _state.value = _state.value.copy(queue = nextQueue)
            reclassifyEod()
            log("Đồng bộ ${nextQueue.size} đơn thành công.")
            true
        } catch (e: Exception) {
            log("Lỗi tải Google Sheets: ${e.message}", "error")
            false
        }
    }

    fun applyReportsJson(jsonStr: String) {
        try {
            val clean = jsonStr.trim().removeSurrounding("\"").replace("\\\"", "\"").replace("\\\\", "\\")
            val obj = JSONObject(clean)
            eligibleSet.clear()
            cancelledSet.clear()

            val cancelArr = obj.optJSONArray("cancelled") ?: JSONArray()
            for (i in 0 until cancelArr.length()) {
                val id = cancelArr.optJSONObject(i)?.optString("orderId") ?: ""
                val k = canonKey(id)
                if (k.isNotEmpty()) cancelledSet.add(k)
            }

            val readyArr = obj.optJSONArray("ready") ?: JSONArray()
            for (i in 0 until readyArr.length()) {
                val item = readyArr.optJSONObject(i) ?: continue
                val id = item.optString("orderId")
                val ecom = item.optBoolean("ecom", false)
                val k = canonKey(id)
                if (k.isNotEmpty() && !cancelledSet.contains(k) && ecom) eligibleSet.add(k)
            }

            val updated = _state.value.queue.map { o ->
                val k = canonKey(o.tamson)
                val isCancel = cancelledSet.contains(k)
                o.copy(cancelled = isCancel, eligible = !isCancel && eligibleSet.contains(k))
            }
            _state.value = _state.value.copy(queue = updated)
            reclassifyEod()
            log("Reports: ${eligibleSet.size} đơn Ready ECOM, ${cancelledSet.size} đơn hủy.")
        } catch (e: Exception) {
            log("Lỗi phân tích Reports: ${e.message}", "error")
        }
    }

    fun markOrderResult(tamson: String, ok: Boolean, newStatus: String) {
        val k = canonKey(tamson)
        if (ok) packedSet.add(k)
        val nextQueue = _state.value.queue.map { if (canonKey(it.tamson) == k) it.copy(status = newStatus) else it }
        val nextDone = _state.value.totalDone + if (ok) 1 else 0
        val nextErr = _state.value.totalError + if (ok) 0 else 1
        prefs.edit().putInt("totalDone", nextDone).putInt("totalError", nextErr).apply()
        _state.value = _state.value.copy(queue = nextQueue, totalDone = nextDone, totalError = nextErr)
        reclassifyEod()
    }

    fun cancelKeywordsJsonArray(): String {
        val list = _state.value.settings.cancelKeywords.split(Regex("[\\n,;]+")).map { it.trim() }.filter { it.isNotEmpty() }
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        return arr.toString()
    }

    private fun extractPairsFromCsv(csv: String): List<Pair<String, String>> {
        val rows = parseCsvRows(csv)
        val colA = rows.mapNotNull { it.firstOrNull()?.trim()?.takeIf { v -> v.isNotEmpty() } }
        val pairs = mutableListOf<Pair<String, String>>()
        var curTamson: String? = null
        for (cell in colA) {
            if (TAMSON_PREFIX_REGEX.containsMatchIn(cell)) {
                curTamson = cell.replace(TAMSON_PREFIX_REGEX, "").trim()
            } else if (curTamson != null && Regex("^dvvc\\.", RegexOption.IGNORE_CASE).containsMatchIn(cell)) {
                pairs.add(curTamson to cell.trim().lowercase(Locale.ROOT))
                curTamson = null
            }
        }
        return pairs
    }

    private fun parseCsvRows(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val curRow = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                inQuotes -> {
                    if (c == '"') {
                        if (i + 1 < text.length && text[i + 1] == '"') { sb.append('"'); i++ }
                        else inQuotes = false
                    } else sb.append(c)
                }
                c == '"' -> inQuotes = true
                c == ',' -> { curRow.add(sb.toString()); sb.clear() }
                c == '\n' -> { curRow.add(sb.toString()); sb.clear(); rows.add(curRow.toList()); curRow.clear() }
                c == '\r' -> Unit
                else -> sb.append(c)
            }
            i++
        }
        if (sb.isNotEmpty() || curRow.isNotEmpty()) { curRow.add(sb.toString()); rows.add(curRow.toList()) }
        return rows
    }
}
