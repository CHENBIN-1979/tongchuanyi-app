package id.co.tongchuanyi

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * MainActivity — 同传字幕台（v0.5.4：单列卡片流，深色主题）：
 *   每段一张卡片：卡内上=原文（白大字）、下=译文（浅色小一号），
 *   最新卡在底部出现，自动滚到底（对齐参考截图的观看方式）。
 *   流式草稿保留：partial 实时刷新 live 卡，定段后 live 卡撤掉、终稿卡原位追加。
 *   顶栏：同传译+版本 | 开始同传 | 设置；方向选择保留在顶栏下方。
 *   模型/线程/词典/导出日志全部移入 SettingsActivity（右上「设置」）。
 *   引擎与 SimulService.Ui 回调协议一行未动（onDraft/onSegment/segId/LIVE_SEG）。
 */
class MainActivity : Activity(), SimulService.Ui {

    private val mainH = Handler(Looper.getMainLooper())
    private lateinit var sp: android.content.SharedPreferences
    private lateinit var startBtn: Button
    private var flowScroller: ScrollView? = null
    private lateinit var flowBox: LinearLayout      // 卡片流（最新在底部）
    private val rows = LinkedHashMap<Long, Card>()  // segId → 卡片
    private var liveCard: Card? = null              // v0.5.0 live 草稿卡

    /** 一张字幕卡片：圆角深色底，内嵌 原文 TextView + 译文 TextView。 */
    private inner class Card(val srcTv: TextView, val transTv: TextView) {
        val view: LinearLayout = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                setCornerRadius(14f * resources.displayMetrics.density)
                setColor(CARD_BG)
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(8); bottomMargin = 0
            }
            addView(srcTv)    // v0.5.4 修复：漏了这两行 = 卡片空壳无文字
            addView(transTv)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sp = getSharedPreferences("tcy", Context.MODE_PRIVATE)
        buildUi()
        applyDirectionLabels()
        SimulService.running?.ui = this
        LogBuf.attach(this)
        TcySmoke.maybeRun(this)
        LanSmoke.maybeRun(this)
        uiCardSmoke()   // AVD-only: intent extra 触发假字幕卡，真机正常启动永不跑
    }

    /** AVD 验收用：am start --ez tcy_uicard true 时注入 3 张假卡验证卡片流渲染。 */
    private fun uiCardSmoke() {
        if (intent?.getBooleanExtra("tcy_uicard", false) != true) return
        mainH.postDelayed({
            for (i in 1..3) {
                val id = -100L - i
                onDraft(id, "这是第 $i 句中文原文测试", "draft $i")
                onSegment(id, "这是第 $i 句中文原文测试", "Ini adalah kartu uji coba $i", false)
            }
        }, 1500)
    }

    override fun onResume() {
        super.onResume()
        SimulService.running?.ui = this
        syncSessionUi()
    }

    private fun syncSessionUi() {
        val s = SimulService.running
        startBtn.text = when {
            s != null && s.sessionActive -> "停止会话"
            s != null && s.booting && !s.bootCancelPending -> "停止会话"   // 装载中，点击=取消装载
            s != null && s.booting && s.bootCancelPending -> "停止中"      // 已点停止，等装载出口
            else -> "开始同传"
        }
        // v0.5.5.22：会话（含装载）期间屏幕常亮，停止/取消即恢复系统熄屏。
        // 窗口 flag 非 WakeLock：无需权限，Activity 不可见时系统自动失效。
        val keepOn = s != null && (s.sessionActive || (s.booting && !s.bootCancelPending))
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ---------------- UI ----------------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // v0.5.4 深色主题色板（对齐参考截图：黑底、深灰卡、白原文、浅灰译文）
    private val PAGE_BG: Int   = 0xFF0B0E13.toInt()
    private val CARD_BG: Int   = 0xFF171C24.toInt()
    private val SRC_COLOR: Int = 0xFFF3F4F6.toInt()
    private val TR_COLOR: Int  = 0xFFB6BDC8.toInt()
    private val DRAFT_COLOR: Int = 0xFF8A93A0.toInt()
    private val FAIL_COLOR: Int  = 0xFFF87171.toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(PAGE_BG)
            setPadding(dp(14), dp(4), dp(14), dp(10))
        }

        // ── 单行顶栏：左「同传译 + 小版本号」 | 中「开始同传」 | 右「设置」 ──
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
        }
        topBar.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(TextView(this@MainActivity).apply {
                text = "同传译"; textSize = 18f; setTextColor(SRC_COLOR)
            })
            addView(TextView(this@MainActivity).apply {
                text = "v${BuildConfig.APP_VERSION}"; textSize = 10f; setTextColor(DRAFT_COLOR)
            })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        startBtn = Button(this).apply {
            text = "开始同传"; textSize = 16f; isAllCaps = false
            minWidth = dp(110); minHeight = dp(44)
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener { toggleSession() }
        }
        topBar.addView(startBtn, LinearLayout.LayoutParams(-2, -2))
        // v0.5.5.23：打字翻译入口（不开同传也能手工互译）
        topBar.addView(Button(this).apply {
            text = "打字"; isAllCaps = false
            minWidth = dp(64); minHeight = dp(44)
            setOnClickListener { startActivity(Intent(this@MainActivity, TextTranslateActivity::class.java)) }
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        topBar.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL or Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(Button(this@MainActivity).apply {
                text = "设置"; isAllCaps = false
                setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
            })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(topBar)

        // ── 方向选择（深色底上给 RadioButton 补浅色文字） ──
        val dirGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(6))
        }
        val rbId = RadioButton(this).apply {
            text = "印尼语 → 中文"; id = 1; setTextColor(TR_COLOR)
        }
        val rbZh = RadioButton(this).apply {
            text = "中文 → 印尼语"; id = 2; setTextColor(TR_COLOR)
        }
        // v0.5.5 双向自动：whisper 按段检测 + 转写文字路由 MT 方向（中午 zh↔id 混谈场景）。
        val rbAuto = RadioButton(this).apply {
            text = "双向自动"; id = 3; setTextColor(TR_COLOR)
        }
        dirGroup.addView(rbId); dirGroup.addView(rbZh); dirGroup.addView(rbAuto)
        when (sp.getString("direction", "id2zh")) {
            "zh2id" -> dirGroup.check(2)
            "auto" -> dirGroup.check(3)
            else -> dirGroup.check(1)
        }
        dirGroup.setOnCheckedChangeListener { _, id ->
            sp.edit().putString("direction", when (id) { 2 -> "zh2id"; 3 -> "auto"; else -> "id2zh" }).apply()
            applyDirectionLabels()
            if (SimulService.running?.sessionActive == true)
                toast("方向已改，重启会话生效")
        }
        root.addView(dirGroup)

        // ── 卡片流：一屏一路，最新卡在底部，自动跟底 ──
        flowBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroller = ScrollView(this).apply {
            addView(flowBox); isVerticalScrollBarEnabled = false
            setPadding(0, dp(2), 0, dp(4))
        }
        root.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))
        flowScroller = scroller

        setContentView(root, android.view.ViewGroup.LayoutParams(-1, -1))  // v0.5.4: root 必须 MATCH_PARENT，否则 weight 分不到高度
    }

    private fun applyDirectionLabels() {
        // v0.5.4 卡片流：原文/译文在卡内上下排列，方向标签并入卡片注释行（保留
        // 语义供无障碍与将来调试；不再占用屏幕顶部两行标签）。
        val dir = sp.getString("direction", "id2zh")
        flowBox.contentDescription = when (dir) {
            "zh2id" -> "中文原文 + 印尼语译文"
            "auto" -> "双向自动：原文+译文（中↔印尼）"
            else -> "印尼语原文 + 中文译文"
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ---------------- 会话控制 ----------------
    private fun sendSvc(action: String) {
        val i = Intent(this, SimulService::class.java).setAction(action)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    private fun toggleSession() {
        val svc = SimulService.running
        if (svc != null && (svc.sessionActive || svc.booting)) { svc.stopSession(); syncSessionUi(); return }
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 41)
            toast("请允许麦克风权限，再点一次开始")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 42)
        }
        if (!ModelManager.sessionGateReady(this)) {
            // v0.5.3：闸门按当前方向+ASR 偏好判定，不再硬编码 Whisper small。
            toast("模型未就绪：请进「设置」下载当前方向所需的翻译/识别模型"); return
        }
        svc?.ui = this
        sendSvc(SimulService.ACTION_START)
        startBtn.text = "停止会话"
        mainH.postDelayed({
            SimulService.running?.ui = this
            syncSessionUi()
        }, 500)
        mainH.postDelayed({ syncSessionUi() }, 4000)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>,
                                            grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 41 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
            toast("麦克风已授权，点「开始同传」")
    }

    // ---------------- SimulService.Ui（主线程回调） ----------------
    // v0.5.4：卡片流。onDraft(LIVE_SEG) → live 草稿卡（灰字，partial 原文 + 草稿译文
    // 实时刷新，永远在流底部）；onDraft(segId) → 终稿卡建立（原文到位、译文行先出光标）；
    // onSegment → 撤 live 卡、终稿卡译文行替换（失败红色），长按复制保留在译文行。
    // 超过 30 卡裁顶部最老。
    private fun newCard(srcText: String, srcColor: Int, transText: String, transColor: Int): Card {
        val srcTv = TextView(this).apply {
            text = srcText; textSize = 20f; setTextColor(srcColor)
        }
        val transTv = TextView(this).apply {
            text = transText; textSize = 17f; setTextColor(transColor)
        }
        val c = Card(srcTv, transTv)
        flowBox.addView(c.view)
        cropTop(flowBox, 30)
        return c
    }

    override fun onDraft(segId: Long, src: String, draft: String) {
        if (segId == SimulService.LIVE_SEG) {
            mainH.post {
                val card = liveCard ?: newCard("…", DRAFT_COLOR, "", DRAFT_COLOR).also { liveCard = it }
                if (src.isNotEmpty()) card.srcTv.text = src + " …"
                if (draft.isNotEmpty()) card.transTv.text = draft + " ▍"
                scrollToBottom(flowScroller)
            }
            return
        }
        mainH.post {
            val card = rows.getOrPut(segId) {
                newCard(if (src.isNotEmpty()) src else "…", SRC_COLOR, "▍", TR_COLOR)
            }
            if (src.isNotEmpty()) card.srcTv.text = src
            if (draft.isNotEmpty()) card.transTv.text = draft + " ▍"
            scrollToBottom(flowScroller)
        }
    }

    override fun onSegment(segId: Long, src: String, trans: String, failed: Boolean) {
        mainH.post {
            // 终稿到达 → 先撤 live 草稿卡（下一句 partial 会在其后重建）。
            liveCard?.let { runCatching { flowBox.removeView(it.view) } }
            liveCard = null
            val card = rows.remove(segId)
                ?: newCard(src, SRC_COLOR, "", TR_COLOR)   // 兜底：Activity 重建后草稿卡丢失
            if (card != null) {
                card.srcTv.text = src
                card.transTv.text = trans
                card.transTv.setTextColor(if (failed) FAIL_COLOR else TR_COLOR)
                card.transTv.setOnLongClickListener {
                    runCatching {
                        (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                            .setPrimaryClip(android.content.ClipData.newPlainText("译", trans))
                        toast("译文已复制")
                    }
                    true
                }
                scrollToBottom(flowScroller)
            }
        }
    }

    /** 裁掉顶部最老的卡片（追加到底部后用）。 */
    private fun cropTop(box: LinearLayout, max: Int) {
        while (box.childCount > max) box.removeViewAt(0)
    }

    private fun scrollToBottom(sv: ScrollView?) {
        sv?.post { sv.fullScroll(View.FOCUS_DOWN) }
    }

    // v0.5.6.5 非源语言段被忽略 → 撤 live 草稿卡（乱码草稿不留屏）。
    override fun onLiveClear() {
        mainH.post {
            liveCard?.let { runCatching { flowBox.removeView(it.view) } }
            liveCard = null
        }
    }

    override fun onEngineState(state: String) {
        mainH.post {
            syncSessionUi()
            if (state.contains("失败") || state.contains("未就绪") || state.contains("不可用"))
                toast(state)
        }
    }
}
