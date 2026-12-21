package id.co.tongchuanyi

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * SettingsActivity — 设置页（v0.2.0 从首页拆出）：
 *   ① 模型三件套：状态 + 下载 + sideload 自动接管
 *   ② MT 线程（自动/2/4/6/8/10，同 WA localThreads 逻辑）+ ASR 线程（自动/2/4/6）
 *   ③ 术语词典编辑（每行：印尼文 = 中文）
 *   ④ 导出运行日志（Download/ 落文件——真机取证回传通道）
 */
class SettingsActivity : Activity() {

    private lateinit var sp: android.content.SharedPreferences
    private lateinit var modelStatus: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sp = getSharedPreferences("tcy", Context.MODE_PRIVATE)
        ModelManager.setListener { p -> runOnUiThread { onModelProgress(p) } }
        setContentView(buildUi())
        refreshModelStatus()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi(): View {
        val root = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        root.addView(col)

        col.addView(TextView(this).apply {
            text = "设置"; textSize = 22f; setTextColor(0xFF16A34A.toInt())
            setPadding(0, dp(4), 0, dp(4))
        })

        // ① 模型
        modelStatus = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(wrap("模型（点缺失项「下载」；也可 PC 下载后放进 " +
            "Android/data/id.co.tongchuanyi/files/models/ 再回来点「重新检测」自动接管）", modelStatus))
        col.addView(Button(this).apply {
            text = "重新检测模型"; isAllCaps = false
            setOnClickListener { refreshModelStatus(); toast("已重新检测") }
        })

        // ②.a v0.5.5.12：ASR 引擎/挡位选择取消——中印互译固定最优配置：
        // 中文源=SenseVoice（+Zipformer 流式草稿），印尼语源=Whisper small-id，
        // auto=small-id 主链路+SenseVoice 中文重转写。引擎链路代码保留
        // （legacy 回退：存量用户已装的 Paraformer/generic small 仍可用）。
        col.addView(TextView(this).apply {
            text = "语音识别（固定最优）：中文=SenseVoice ｜ 印尼语=Whisper small-id ｜ " +
                "自动=small-id+SenseVoice。下载下方对应模型即可。"
            textSize = 13f; setTextColor(0xFF6B7280.toInt())
        })

        // ②.a.bis 采集输入源（v0.3.0 新增）
        // 远场/外放场景（平板外放给手机听）= MIC 避免 AGC/NS/AEC 误处理；
        // 真人近场说话= VOICE_RECOGNITION 让系统预处理帮一把（更安静）。
        val srcBtns = LinkedHashMap<Int, Button>()
        val srcGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val srcVals = listOf("MIC", "VOICE_RECOGNITION")
        val srcLabels = listOf("MIC(原始,远场)", "VOICE_RECOG(近场)")
        srcVals.forEachIndexed { i, v ->
            val btn = Button(this).apply {
                id = 400 + i; text = srcLabels[i]; isAllCaps = false
                minWidth = 0; minimumWidth = 0
                setPadding(dp(14), dp(8), dp(14), dp(8))
                textSize = 14f; layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) }
                setOnClickListener {
                    ModelManager.writeAudioSourcePref(this@SettingsActivity, v)
                    refreshSrcLabels(); toast("采集源=${srcLabels[i]}（重启会话生效）")
                }
            }
            srcBtns[400 + i] = btn
            srcGroup.addView(btn)
        }
        col.addView(wrap("采集输入源（MIC=系统不处理 / VOICE_RECOG=AGC+NS+AEC，远场选 MIC）", hScroll(srcGroup)))
        srcLabelTv = TextView(this).apply { textSize = 13f; setTextColor(0xFF6B7280.toInt()) }
        col.addView(srcLabelTv)
        this.srcBtns = srcBtns
        refreshSrcLabels()

        // ②.a.ter 核簇绑定（v0.5.5）：MT 绑高频核簇、ASR 绑低频核簇，两模型不互抢。
        // 单簇机/规划失败自动不绑；怀疑绑簇反而慢（调度器更优）时这里关掉。
        val pinBtn = Button(this).apply {
            isAllCaps = false; minWidth = 0; minimumWidth = 0
            setPadding(dp(14), dp(8), dp(14), dp(8)); textSize = 14f
            setOnClickListener {
                val nv = !sp.getBoolean("cpuPin", true)
                sp.edit().putBoolean("cpuPin", nv).apply()
                refreshPinLabel(); toast(if (nv) "核簇绑定已开（重启会话生效）" else "核簇绑定已关（重启会话生效）")
            }
        }
        col.addView(wrap("CPU 核簇绑定（识别=大核簇，翻译=全部核簇；单核簇机型自动不绑）", pinBtn))
        pinLabelTv = TextView(this).apply { textSize = 13f; setTextColor(0xFF6B7280.toInt()) }
        col.addView(pinLabelTv)
        this.pinBtn = pinBtn
        refreshPinLabel()

        // ②.a.quater 局域网模式（v0.5.6.0）：终稿识别+翻译走 PC(RTX3060) 上的
        // tcy-asr(whisper large-v3)/tcy-mt(Index-Translate-2B Q8)，同网段/Tailscale 可达即可。
        // 断网/超时自动回落本地引擎（30s 熔断半开重试），本地模型照常装载不受影响。
        lanBtn = Button(this).apply {
            isAllCaps = false; minWidth = 0; minimumWidth = 0
            setPadding(dp(14), dp(8), dp(14), dp(8)); textSize = 14f
            setOnClickListener {
                val nv = !sp.getBoolean("lanMode", false)
                sp.edit().putBoolean("lanMode", nv).apply()
                refreshLanLabels(); toast(if (nv) "局域网模式已开（重启会话生效）" else "局域网模式已关（重启会话生效）")
            }
        }
        col.addView(wrap("局域网模式（PC 加速：识别=Whisper large-v3，翻译=Index-Translate Q8；不可达自动回落本地）", lanBtn))
        // v0.5.6.6 LAN 实时草稿开关：关（默认）=说话中途屏幕不滚字，句子停顿后一次
        // 出干净终稿，手机最省电；开=说话中途滚动草稿，草稿翻译走服务器（~0.3s）。
        lanDraftBtn = Button(this).apply {
            isAllCaps = false; minWidth = 0; minimumWidth = 0
            setPadding(dp(14), dp(8), dp(14), dp(8)); textSize = 14f
            setOnClickListener {
                val nv = !sp.getBoolean("lanDraft", false)
                sp.edit().putBoolean("lanDraft", nv).apply()
                refreshLanLabels(); toast(if (nv) "LAN 实时草稿已开（重启会话生效）" else "LAN 实时草稿已关（重启会话生效）")
            }
        }
        col.addView(wrap("LAN 实时草稿（开=说话中途滚动临时译文，由服务器翻译；关=只出定稿，更省电省屏）", lanDraftBtn))
        val lanHostRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        lanHostRow.addView(Button(this).apply {
            text = "服务器地址"; isAllCaps = false
            setOnClickListener {
                val et = android.widget.EditText(this@SettingsActivity)
                val d = sp.getString("lanHost", "100.124.116.38") ?: "100.124.116.38"
                et.setText(d); et.setSelection(d.length)
                et.inputType = android.text.InputType.TYPE_CLASS_TEXT
                android.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("局域网服务器（Tailscale/LAN IP，端口固定 8092/8093）")
                    .setView(et)
                    .setPositiveButton("保存") { _, _ ->
                        sp.edit().putString("lanHost", et.text.toString().trim()).apply()
                        refreshLanLabels(); toast("服务器=${et.text}（重启会话生效）")
                    }.setNegativeButton("取消", null).show()
            }
        })
        lanHostRow.addView(Button(this).apply {
            text = "测试连接"; isAllCaps = false
            setOnClickListener {
                val h = (sp.getString("lanHost", "") ?: "").trim()
                if (h.isEmpty()) { toast("先填服务器地址"); return@setOnClickListener }
                toast("测试中…")
                Thread {
                    val asr = LanEngine.probe(LanEngine.ASR_PORT.let { LanEngine.configure(h); it })
                    val mt = LanEngine.probe(LanEngine.MT_PORT)
                    runOnUiThread {
                        toast(if (asr && mt) "✔ 识别+翻译服务在线 ($h)"
                             else if (asr) "⚠ 仅识别在线 ($h)"
                             else if (mt) "⚠ 仅翻译在线 ($h)"
                             else "✘ 都连不上——检查 PC 服务(tcy-asr/tcy-mt)与 Tailscale")
                    }
                }.start()
            }
        })
        col.addView(wrap("服务器（手机与 PC 需在同一个 Tailscale 网或同一 WiFi）", lanHostRow))
        lanLabelTv = TextView(this).apply { textSize = 13f; setTextColor(0xFF6B7280.toInt()) }
        col.addView(lanLabelTv)
        refreshLanLabels()

        // ② 线程（按钮行横向可滚动，防 6 挡溢出屏幕）
        // v0.2.2：存 id→Button 映射，refreshThreadLabels 刷背景色——选中的绿底白字，未选中灰底深字
        val mtBtns = LinkedHashMap<Int, Button>()
        val mtGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val mtVals = listOf(0, 2, 4, 6, 8, 10)
        val mtLabels = listOf("自动", "2", "4", "6", "8", "10")
        mtVals.forEachIndexed { i, v ->
            val btn = Button(this).apply {
                id = 100 + i; text = mtLabels[i]; isAllCaps = false
                minWidth = 0; minimumWidth = 0
                setPadding(dp(14), dp(8), dp(14), dp(8))
                textSize = 14f; layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) }
                setOnClickListener {
                    sp.edit().putInt("mtThreads", v).apply()
                    refreshThreadLabels(); toast("MT 线程=${mtLabels[i]}（重启会话生效）")
                }
            }
            mtBtns[100 + i] = btn
            mtGroup.addView(btn)
        }
        col.addView(wrap("MT 翻译线程（Hy-MT 引擎，同 WhatsApp 翻译的 CPU 核数选择）", hScroll(mtGroup)))
        mtLabelTv = TextView(this).apply { textSize = 13f; setTextColor(0xFF6B7280.toInt()) }
        col.addView(mtLabelTv)

        val asrBtns = LinkedHashMap<Int, Button>()
        val asrGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val asrVals = listOf(0, 2, 4, 6)
        val asrLabels = listOf("自动", "2", "4", "6")
        asrVals.forEachIndexed { i, v ->
            val btn = Button(this).apply {
                id = 200 + i; text = asrLabels[i]; isAllCaps = false
                minWidth = 0; minimumWidth = 0
                setPadding(dp(14), dp(8), dp(14), dp(8))
                textSize = 14f; layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) }
                setOnClickListener {
                    sp.edit().putInt("asrThreads", v).apply()
                    refreshThreadLabels(); toast("ASR 线程=${asrLabels[i]}（重启会话生效）")
                }
            }
            asrBtns[200 + i] = btn
            asrGroup.addView(btn)
        }
        col.addView(wrap("ASR 语音识别线程（Whisper）", hScroll(asrGroup)))
        asrLabelTv = TextView(this).apply { textSize = 13f; setTextColor(0xFF6B7280.toInt()) }
        col.addView(asrLabelTv)
        this.mtBtns = mtBtns; this.asrBtns = asrBtns
        refreshThreadLabels()

        // ③ 词典
        col.addView(Button(this).apply {
            text = "编辑术语词典（每行：印尼文 = 中文）"; isAllCaps = false
            setOnClickListener {
                val et = android.widget.EditText(this@SettingsActivity)
                val d = sp.getString("dictText", "") ?: ""
                val dlg = android.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("术语词典").setView(et)
                    .setPositiveButton("保存") { _, _ ->
                        sp.edit().putString("dictText", et.text.toString()).apply()
                        toast("词典已保存（${et.text.lines().count { it.contains('=') }}条）")
                    }.setNegativeButton("取消", null).create()
                et.setText(d); et.setSelection(d.length)
                et.gravity = Gravity.TOP or Gravity.START
                et.minLines = 8
                dlg.show()
            }
        })

        // ④ 导出日志
        col.addView(Button(this).apply {
            text = "导出运行日志+录音"; isAllCaps = false
            setOnClickListener {
                val name = "tongchuanyi-log-v${BuildConfig.APP_VERSION}-" +
                    java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                        .format(java.util.Date()) + ".txt"
                val content = LogBuf.dump(this@SettingsActivity, BuildConfig.APP_VERSION)
                val path = saveToDownloads(name, content)
                toast("日志：$path")
                // v0.5.6.3 取证录音同通道回传（measure 行 wav=<秒> 与之对齐）
                val wav = AudioRec.latest(this@SettingsActivity)
                if (wav != null) toast("录音：" + saveToDownloadsBin(wav.name, wav))
                else toast("录音：无")
            }
        })

        return root
    }

    private lateinit var mtLabelTv: TextView
    private lateinit var asrLabelTv: TextView
    private lateinit var mtBtns: Map<Int, Button>
    private lateinit var asrBtns: Map<Int, Button>
    private lateinit var srcLabelTv: TextView
    private lateinit var srcBtns: Map<Int, Button>
    private lateinit var pinBtn: Button
    private lateinit var pinLabelTv: TextView
    private lateinit var lanBtn: Button
    private lateinit var lanDraftBtn: Button
    private lateinit var lanLabelTv: TextView

    private fun refreshLanLabels() {
        val on = sp.getBoolean("lanMode", false)
        applyBtnSelected(lanBtn, on)
        lanBtn.text = if (on) "局域网模式：开" else "局域网模式：关"
        val dft = sp.getBoolean("lanDraft", false)
        applyBtnSelected(lanDraftBtn, dft)
        lanDraftBtn.text = if (dft) "LAN 实时草稿：开" else "LAN 实时草稿：关（默认）"
        val h = sp.getString("lanHost", "100.124.116.38") ?: "100.124.116.38"
        lanLabelTv.text = "当前：模式=${if (on) "开" else "关"} 草稿=${if (dft) "开" else "关"} 服务器=$h（改后重启会话生效；连不上自动本地）"
    }

    /** v0.2.2：选中态 = 绿底白字 16A34A；未选中 = 灰底深字 F3F4F6/374151（Material 浅蓝按 Android 原生不参与，全自定义）。 */
    private fun applyBtnSelected(btn: Button, selected: Boolean) {
        if (selected) {
            btn.setBackgroundColor(0xFF16A34A.toInt())
            btn.setTextColor(0xFFFFFFFF.toInt())
        } else {
            btn.setBackgroundColor(0xFFF3F4F6.toInt())
            btn.setTextColor(0xFF374151.toInt())
        }
    }

    private fun hScroll(v: View): View =
        android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; addView(v)
        }

    private fun refreshThreadLabels() {
        val mt = sp.getInt("mtThreads", 8)
        val asr = sp.getInt("asrThreads", 0)
        // 选中态：mt=0(自动)→id=100, mt=2→101, mt=4→102, mt=6→103, mt=8→104, mt=10→105
        val mtSelectedId = 100 + listOf(0, 2, 4, 6, 8, 10).indexOf(mt).coerceAtLeast(0)
        val asrSelectedId = 200 + listOf(0, 2, 4, 6).indexOf(asr).coerceAtLeast(0)
        mtBtns.forEach { (id, btn) -> applyBtnSelected(btn, id == mtSelectedId) }
        asrBtns.forEach { (id, btn) -> applyBtnSelected(btn, id == asrSelectedId) }
        mtLabelTv.text = "当前：MT=${if (mt == 0) "自动" else mt}核"
        asrLabelTv.text = "当前：ASR=${if (asr == 0) "自动(4)" else asr}核（改后重启会话生效）"
    }

    private fun refreshSrcLabels() {
        val cur = ModelManager.readAudioSourcePref(this)
        val sel = 400 + if (cur == "VOICE_RECOGNITION") 1 else 0
        srcBtns.forEach { (id, btn) -> applyBtnSelected(btn, id == sel) }
        srcLabelTv.text = "当前：采集源=$cur（改后重启会话生效）"
    }

    private fun refreshPinLabel() {
        val on = sp.getBoolean("cpuPin", true)
        applyBtnSelected(pinBtn, on)
        pinBtn.text = if (on) "核簇绑定：开" else "核簇绑定：关"
        pinLabelTv.text = if (on) "当前：核簇绑定=开（识别=大核簇，翻译=全部核簇）" else "当前：核簇绑定=关（交给系统调度）"
    }

    private fun wrap(label: String, v: View): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, 0)
        }
        box.addView(TextView(this).apply {
            text = label; textSize = 13f; setTextColor(0xFF6B7280.toInt())
        })
        box.addView(v)
        return box
    }

    private fun refreshModelStatus() {
        modelStatus.removeAllViews()
        // v0.5.5.12：下载列表=固定最优配置所需——必装 idxq4+silero（SPECS），
        // 可选 small-id（id 源）/ SenseVoice（zh 源+auto）/ Zipformer 流式四件套。
        // 下架：WSP_BASE（试验挡位）、PF_SPECS（Paraformer，被 SenseVoice 取代）、
        // WSP_SMALL（从必装降级）——已装存量用户走下方 legacy「已停用可删除」行。
        // v0.5.5.16：+zid 印尼语流式四件套（id 源首选，71MB）；small-id 降备选。
        for (s in ModelManager.SPECS + ModelManager.ZID_SPECS +
                ModelManager.WSP_SMALL_ID +
                ModelManager.SV_SPECS + ModelManager.STREAM_SPECS) {
            val ready = ModelManager.isReady(this, s)
            val adopted = if (!ready) { ModelManager.adoptSideload(this, s) } else false
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val tv = TextView(this).apply {
                text = s.title
                textSize = 13f; layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                setTextColor(if (ready || adopted) 0xFF16A34A.toInt() else 0xFFB45309.toInt())
            }
            row.addView(tv)
            if (!(ready || adopted)) {
                row.addView(Button(this).apply {
                    text = "下载"; isAllCaps = false
                    setOnClickListener {
                        if (!ModelManager.download(this@SettingsActivity, s))
                            toast("已有任务在跑或存储不足（看状态栏）")
                    }
                })
            } else {
                row.addView(TextView(this).apply { text = " ✔ 已就绪"; textSize = 13f })
                // v0.5.1：删除按钮——试完不用的模型腾空间（silero VAD 0.8MB 必装不给删，
                // 误删后会话直接哑；v0.5.2 起必装 MT 是 idxq4，同理不给删）。
                if (s.id != "silero" && s.id != "idxq4") {
                    row.addView(Button(this).apply {
                        text = "删除"; isAllCaps = false
                        setOnClickListener {
                            val mb = s.sizeBytes / (1024 * 1024)
                            android.app.AlertDialog.Builder(this@SettingsActivity)
                                .setTitle("删除模型")
                                .setMessage("删除「${s.title}」？将释放约 ${mb}MB。\n删除后若该引擎被选中，需重新下载。")
                                .setPositiveButton("删除") { _, _ ->
                                    ModelManager.delete(this@SettingsActivity, s)
                                    refreshModelStatus()
                                    toast("已删除，释放约 ${mb}MB")
                                }
                                .setNegativeButton("取消", null)
                                .show()
                        }
                    })
                }
            }
            modelStatus.addView(row)
        }
        // v0.5.5.12：v0.5.5.12 下架件（通用 Whisper small / base / Paraformer 两件套）
        // 降为 legacy——不给下载，仅已装用户显示「已停用可删除」行（作 legacy
        // 回退链仍可用：small-id/SenseVoice 未装时兜底；手动删，不静默删）。
        for (legacy in listOf(ModelManager.WSP_SMALL, ModelManager.WSP_BASE) + ModelManager.PF_SPECS) {
            if (!ModelManager.isReady(this, legacy)) continue
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this).apply {
                text = legacy.title + "（已停用）"
                textSize = 13f; layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                setTextColor(0xFF6B7280.toInt())
            })
            row.addView(Button(this).apply {
                text = "删除"; isAllCaps = false
                setOnClickListener {
                    val mb = legacy.sizeBytes / (1024 * 1024)
                    android.app.AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("删除已停用模型")
                        .setMessage("「${legacy.title}」已停用（现用固定最优配置）。删除将释放约 ${mb}MB。")
                        .setPositiveButton("删除") { _, _ ->
                            ModelManager.delete(this@SettingsActivity, legacy)
                            refreshModelStatus()
                            toast("已删除，释放约 ${mb}MB")
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            })
            modelStatus.addView(row)
        }
        // v0.5.2：Hy 降为 legacy——不进下载列表（不再必装/不给下载），
        // 仅已装用户显示此行，给删除按钮腾 1080MB（用户拍板：手动删，不静默删）。
        val hyLegacy = ModelManager.HYQ4
        if (ModelManager.isReady(this, hyLegacy)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this).apply {
                text = hyLegacy.title
                textSize = 13f; layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                setTextColor(0xFF6B7280.toInt())
            })
            row.addView(Button(this).apply {
                text = "删除"; isAllCaps = false
                setOnClickListener {
                    val mb = hyLegacy.sizeBytes / (1024 * 1024)
                    android.app.AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("删除旧翻译模型")
                        .setMessage("Hy-MT2 已停用（现用 Index-Translate 2B）。删除将释放约 ${mb}MB。")
                        .setPositiveButton("删除") { _, _ ->
                            ModelManager.delete(this@SettingsActivity, hyLegacy)
                            refreshModelStatus()
                            toast("已删除，释放约 ${mb}MB")
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            })
            modelStatus.addView(row)
        }
    }

    private fun onModelProgress(p: ModelManager.Progress) {
        when (p.state) {
            ModelManager.State.RUNNING -> toast("下载 ${p.specId} ${"%.1f".format(p.done * 100.0 / p.total)}%")
            ModelManager.State.READY, ModelManager.State.FAILED, ModelManager.State.VERIFYING -> {
                refreshModelStatus()
                // v0.4.0：Paraformer 两件套自动链——任一就绪后自动排队另一件（词表 74KB
                // 秒下，模型 78MB 随后；用户只点一次"下载"）。
                if (p.state == ModelManager.State.READY &&
                    (p.specId == "pfmodel" || p.specId == "pftokens")) {
                    val other = if (p.specId == "pfmodel") ModelManager.PF_TOKENS else ModelManager.PF_MODEL
                    if (!ModelManager.isReady(this, other) && !ModelManager.busy())
                        ModelManager.download(this, other)
                }
                // v0.5.0：流式 zipformer 四件套自动链——任一件就绪后排队其余未就绪件
                // （stenc 41MB 是头，用户只点一次下载）。
                if (p.state == ModelManager.State.READY && p.specId.startsWith("st")) {
                    for (s in ModelManager.STREAM_SPECS) {
                        if (!ModelManager.isReady(this, s) && !ModelManager.busy()) {
                            ModelManager.download(this, s)
                            break
                        }
                    }
                }
                // v0.5.5.16：zid 印尼语流式四件套自动链（同 st 纪律：点一次下全）。
                if (p.state == ModelManager.State.READY && p.specId.startsWith("zid")) {
                    for (s in ModelManager.ZID_SPECS) {
                        if (!ModelManager.isReady(this, s) && !ModelManager.busy()) {
                            ModelManager.download(this, s)
                            break
                        }
                    }
                }
                // v0.5.1：SenseVoice 两件套自动链（同 pf 纪律：tokens 316KB 秒下）。
                if (p.state == ModelManager.State.READY &&
                    (p.specId == "svmodel" || p.specId == "svtokens")) {
                    val other = if (p.specId == "svmodel") ModelManager.SV_TOKENS else ModelManager.SV_MODEL
                    if (!ModelManager.isReady(this, other) && !ModelManager.busy())
                        ModelManager.download(this, other)
                }
            }
            else -> {}
        }
    }

    private fun saveToDownloadsBin(name: String, src: java.io.File): String {
        return try {
            val base = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val resolver = contentResolver
            runCatching { resolver.delete(base,
                android.provider.MediaStore.MediaColumns.DISPLAY_NAME + "=?", arrayOf(name)) }
            val vals = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "audio/wav")
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/")
            }
            val uri = resolver.insert(base, vals) ?: error("insert 失败")
            resolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { it.copyTo(out) } }
            "Download/$name"
        } catch (t: Throwable) {
            val f = java.io.File(getExternalFilesDir(null), "dl-" + name)
            runCatching { src.copyTo(f, overwrite = true) }
            f.absolutePath
        }
    }

    private fun saveToDownloads(name: String, content: String): String {
        return try {
            val base = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val resolver = contentResolver
            runCatching { resolver.delete(base,
                android.provider.MediaStore.MediaColumns.DISPLAY_NAME + "=?", arrayOf(name)) }
            val vals = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/")
            }
            val uri = resolver.insert(base, vals) ?: error("insert 失败")
            resolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) }
            "Download/$name"
        } catch (t: Throwable) {
            val f = java.io.File(getExternalFilesDir(null), name)
            f.writeText(content)
            f.absolutePath
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
