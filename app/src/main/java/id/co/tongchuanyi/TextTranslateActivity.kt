package id.co.tongchuanyi

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * TextTranslateActivity — v0.5.5.23 打字翻译（中↔印尼手工输入互译）。
 *
 * 复用同传全套已验证资产，零新模型/零联网：
 *   - MtEngine（Index-Translate-2B）+ LocalPrompt.withDict（与同传逐字节一致，
 *     含设置页词典 dictText/dictFull 同款注入）；
 *   - 流式 piece 上屏（native hold 状态机已剥 think 前缀，Kotlin 侧只攒+节流）；
 *   - 方向自动判别 TextTrans.autoTarget（≥1 汉字→印尼语；可手动覆盖）。
 *
 * 引擎生命周期：
 *   - 首次翻译时后台装载（~6-9s，状态行提示）；MtEngine.load 幂等，同传会话
 *     已装载则微秒级返回，共用引擎（native mutex + Kotlin Semaphore 串行）。
 *   - onDestroy：仅当本页装载且同传无会话/装载中才 unload（tryAcquire 语义，
 *     推理进行中自动跳过）；同传在跑绝不动引擎。
 *   - 翻译进行中窗口 KEEP_SCREEN_ON（同 v0.5.5.22 纪律），完成即清。
 */
class TextTranslateActivity : Activity() {

    private val h = Handler(Looper.getMainLooper())
    private lateinit var sp: android.content.SharedPreferences

    private lateinit var input: EditText
    private lateinit var dirLabel: TextView
    private lateinit var dirGroup: RadioGroup
    private lateinit var statusTv: TextView
    private lateinit var outTv: TextView
    private lateinit var transBtn: Button
    private lateinit var copyBtn: Button

    @Volatile private var busy = false
    @Volatile private var destroyed = false
    // 本页是否触发过装载（决定退出时是否有权卸载）
    @Volatile private var loadedHere = false
    // 代际：退出后在途翻译的 UI 推送全部作废
    @Volatile private var gen = 0

    private val PAGE_BG = 0xFF0B0E13.toInt()
    private val CARD_BG = 0xFF171C24.toInt()
    private val SRC_COLOR = 0xFFF3F4F6.toInt()
    private val TR_COLOR = 0xFFB6BDC8.toInt()
    private val DIM_COLOR = 0xFF8A93A0.toInt()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sp = getSharedPreferences("tcy", Context.MODE_PRIVATE)
        buildUi()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(PAGE_BG)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }

        // ── 顶栏：标题 | 返回 ──
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@TextTranslateActivity).apply {
                text = "打字翻译"; textSize = 18f; setTextColor(SRC_COLOR)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            addView(Button(this@TextTranslateActivity).apply {
                text = "返回"; isAllCaps = false
                setOnClickListener { finish() }
            })
        })

        // ── 方向：自动 / 中→印尼 / 印尼→中 ──
        dirGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(2))
        }
        val rbAuto = RadioButton(this).apply { text = "自动"; id = 1; setTextColor(TR_COLOR) }
        val rbZh = RadioButton(this).apply { text = "中→印尼"; id = 2; setTextColor(TR_COLOR) }
        val rbId = RadioButton(this).apply { text = "印尼→中"; id = 3; setTextColor(TR_COLOR) }
        dirGroup.addView(rbAuto); dirGroup.addView(rbZh); dirGroup.addView(rbId)
        dirGroup.check(1)
        root.addView(dirGroup)
        dirLabel = TextView(this).apply {
            textSize = 12f; setTextColor(DIM_COLOR); gravity = Gravity.CENTER
            text = "输入后自动判断方向"
        }
        root.addView(dirLabel, LinearLayout.LayoutParams(-1, -2))
        dirGroup.setOnCheckedChangeListener { _, _ -> refreshDirLabel() }

        // ── 输入框（多行，可粘贴）──
        input = EditText(this).apply {
            hint = "输入或粘贴中文 / 印尼语…"
            setHintTextColor(DIM_COLOR)
            setTextColor(SRC_COLOR); textSize = 16f
            minLines = 3; maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            setBackgroundColor(CARD_BG)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { refreshDirLabel() }
        })
        root.addView(input, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // ── 操作行：翻译 | 复制译文 ──
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
            transBtn = Button(this@TextTranslateActivity).apply {
                text = "翻译"; textSize = 16f; isAllCaps = false
                minWidth = dp(120); minHeight = dp(44)
                setOnClickListener { translate() }
            }
            addView(transBtn)
            copyBtn = Button(this@TextTranslateActivity).apply {
                text = "复制译文"; isAllCaps = false; isEnabled = false
                setOnClickListener { copyOut() }
            }
            addView(copyBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
        })

        statusTv = TextView(this).apply { textSize = 12f; setTextColor(DIM_COLOR); text = "" }
        root.addView(statusTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })

        // ── 译文区（可滚动，长文不撑爆）──
        outTv = TextView(this).apply {
            setTextColor(SRC_COLOR); textSize = 17f
            setTextIsSelectable(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val outCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CARD_BG)
            addView(TextView(this@TextTranslateActivity).apply {
                text = "译文"; textSize = 12f; setTextColor(DIM_COLOR)
                setPadding(dp(12), dp(8), dp(12), 0)
            })
            addView(outTv)
        }
        root.addView(ScrollView(this).apply {
            addView(outCard); isVerticalScrollBarEnabled = false
        }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })

        setContentView(root, android.view.ViewGroup.LayoutParams(-1, -1))
    }

    private fun chosenTarget(): String = when (dirGroup.checkedRadioButtonId) {
        2 -> "id"; 3 -> "zh-CN"
        else -> TextTrans.autoTarget(input.text.toString())
    }

    private fun refreshDirLabel() {
        val t = input.text.toString()
        dirLabel.text = when (dirGroup.checkedRadioButtonId) {
            2 -> "中文 → 印尼语（手动）"
            3 -> "印尼语 → 中文（手动）"
            else -> if (t.isBlank()) "输入后自动判断方向"
                    else if (TextTrans.autoTarget(t) == "id") "自动：中文 → 印尼语"
                    else "自动：印尼语 → 中文"
        }
    }

    private fun setBusyUi(on: Boolean) {
        busy = on
        transBtn.isEnabled = !on
        transBtn.text = if (on) "翻译中…" else "翻译"
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun translate() {
        if (busy) return
        val src = input.text.toString().trim()
        if (src.isEmpty()) { toast("请先输入要翻译的文字"); return }
        if (!ModelManager.isReady(this, ModelManager.IDXQ4)) {
            toast("翻译模型未就绪：请到设置页下载 Index-Translate 2B")
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        val tgt = chosenTarget()
        val myGen = gen
        setBusyUi(true)
        outTv.text = ""
        copyBtn.isEnabled = false
        statusTv.text = if (MtEngine.isLoaded()) "翻译中…" else "引擎装载中（首次约 6–9 秒）…"

        Thread {
            val okLoad = runCatching {
                MtEngine.load(this, ModelManager.modelFile(this, ModelManager.IDXQ4).path)
            }.getOrDefault(false)
            if (!okLoad) {
                h.post { if (!destroyed && gen == myGen) { setBusyUi(false); statusTv.text = "引擎装载失败，请重试" } }
                return@Thread
            }
            loadedHere = true
            h.post { if (!destroyed && gen == myGen) statusTv.text = "翻译中…" }

            // 词典注入与同传同款（dictFull=全量，否则按需匹配）
            val dict = Dict.parse(sp.getString("dictText", "") ?: "")
            val useDict = if (sp.getBoolean("dictFull", false)) dict
                          else LocalPrompt.matchedDict(src, tgt, dict)
            val prompt = LocalPrompt.withDict(src, tgt, useDict)

            // 流式 piece：native 已剥 think 前缀；攒全文 + 80ms 节流上屏（同传同款）
            val sb = StringBuilder()
            var lastPush = 0L
            val listener = MtEngine.PieceListener { piece, _ ->
                if (piece.isEmpty()) return@PieceListener
                synchronized(sb) { sb.append(piece) }
                val now = System.currentTimeMillis()
                if (now - lastPush >= 80) {
                    lastPush = now
                    val snap = synchronized(sb) { TextTrans.cleanStream(sb.toString()) }
                    h.post { if (!destroyed && gen == myGen) outTv.text = snap }
                }
            }
            val t0 = System.currentTimeMillis()
            val out = runCatching {
                MtEngine.translatePrompt(prompt,
                    maxTokens = TextTrans.tokenBudget(src.length, tgt == "id"),
                    piece = listener)
            }.getOrDefault("")
            val ms = System.currentTimeMillis() - t0
            val finalText = out.trim().ifEmpty { synchronized(sb) { sb.toString().trim() } }

            h.post {
                if (destroyed || gen != myGen) return@post
                setBusyUi(false)
                if (finalText.isEmpty()) {
                    statusTv.text = "未译出结果，请重试"
                } else {
                    outTv.text = finalText
                    copyBtn.isEnabled = true
                    val st = MtEngine.lastStats
                    statusTv.text = "完成 · ${(ms / 1000.0).let { "%.1f".format(it) }}s" +
                        if (st.size >= 5 && st[0] >= 0) "（prefill ${st[0]}ms / decode ${st[1]}ms / skip ${st[3]}/${st[4]}）" else ""
                }
            }
        }.apply { name = "tcy-textmt"; start() }
    }

    private fun copyOut() {
        val t = outTv.text.toString()
        if (t.isBlank()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("译文", t))
        toast("译文已复制")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        destroyed = true
        gen++
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 只有本页装载的引擎才考虑释放；同传会话/装载中绝不动（引擎归服务管）。
        // MtEngine.unload 内部 tryAcquire：在途推理自动跳过，不会打断。
        val svc = SimulService.running
        val svcBusy = svc != null && (svc.sessionActive || svc.booting)
        if (loadedHere && !svcBusy) {
            Thread { runCatching { MtEngine.unload() } }.apply { name = "tcy-textmt-unload"; start() }
        }
        super.onDestroy()
    }
}
