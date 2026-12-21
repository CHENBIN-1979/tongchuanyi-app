package id.co.tongchuanyi

/*
 * PureSim.kt — 同传译纯逻辑层（零 Android API，JVM 可单测，compile_core 同纪律）。
 *
 * 移植自 wa-translate Core.kt（用户拍板：参考其工艺）：
 *   Term/Dict（按需匹配、输出纠正）
 *   LocalPrompt（few-shot 示例块 + 词典块 + 官方指令布局 + 复读检测）——逐字节保留
 *     v0.3.4/v0.3.7 电池实锤布局与 7 条例句；半句同传新增「部分输入→部分译文」示例
 *     待真机日志定量后再补（避免无据加戏）。
 *   LangGate / Echo / InstructionEcho（译文闸门，同传=每段都过）
 *   VadSplit（同传新增：Silero 概率流 → 分段状态机，纯函数可单测 S 系列断言）
 *   SimulGate（段质量闸门：最短时长/最短文本/重复段抑制——whisper 幻觉复读防线）
 *
 * F5 证伪结论沿用（wa-translate skill 档案）：抽象语法条款/Delimiters/Personalization
 * 三条路线实测无效，修法永远是给例子。
 */

data class Term(val key: String, val val_: String)

object Dict {
    /** "印尼文 = 中文" 每行一个（=/:/：均可）→ 归一表（键小写），保序 */
    fun parse(text: String): List<Term> {
        val seen = LinkedHashMap<String, String>()
        for (line in text.split('\n')) {
            val i = line.indexOfFirst { it == '=' || it == ':' || it == '：' }
            if (i < 0) continue
            val k = line.substring(0, i).trim()
            val v = line.substring(i + 1).trimStart('=', ':', '：', ' ').trim()
            if (k.isNotEmpty() && v.isNotEmpty()) seen[k.lowercase()] = v
        }
        return seen.map { Term(it.key, it.value) }
    }

    fun hasTerm(term: String, text: String): Boolean {
        val t = term.lowercase()
        return if (Regex("[a-z0-9]").containsMatchIn(term)) {
            Regex("(?<![a-z0-9])" + Regex.escape(t) + "(?![a-z0-9])", RegexOption.IGNORE_CASE).containsMatchIn(text)
        } else {
            text.contains(term)
        }
    }

    /** 等长滑窗恰 1 处不同且唯一 → 返回该窗口（同 WA fuzzyTermVal） */
    fun fuzzyWindow(out: String, value: String): String? {
        if (value.length < 2) return null
        var hit: String? = null
        var count = 0
        for (i in 0..out.length - value.length) {
            val win = out.substring(i, i + value.length)
            if (win == value) continue
            var diff = 0
            for (j in value.indices) if (win[j] != value[j]) diff++
            if (diff == 1) { hit = win; count++ }
        }
        return if (count == 1) hit else null
    }

    /** 输出强制纠正（同 WA enforceDictOut）；srcZh=true 表示源为中文（反向不纠正） */
    fun enforce(out: String, dict: List<Term>, sourceText: String, srcZh: Boolean): String {
        if (srcZh || out.isEmpty() || dict.isEmpty() || sourceText.isEmpty()) return out
        fun enforceOne(t: String, source: String): String {
            var cur = t
            val srcTerms = dict.filter { hasTerm(it.key, source) }
            val outTerms = srcTerms.map { it.val_ }.filter { cur.contains(it) }.toMutableSet()
            for ((term, value) in srcTerms) {
                if (outTerms.contains(value)) continue
                val intruders = dict.filter {
                    it.key != term && !hasTerm(it.key, source) && it.val_ != value &&
                        !outTerms.contains(it.val_) && cur.contains(it.val_)
                }
                if (intruders.size == 1) {
                    cur = cur.replace(intruders[0].val_, value)
                    outTerms.add(value)
                } else if (intruders.isEmpty()) {
                    val near = fuzzyWindow(cur, value)
                    if (near != null && dict.none { it.val_ == near }) {
                        cur = cur.replace(near, value)
                        outTerms.add(value)
                    }
                }
            }
            return cur
        }
        val srcLines = sourceText.split('\n')
        val outLines = out.split('\n')
        return if (srcLines.size == outLines.size && srcLines.size > 1)
            outLines.mapIndexed { i, ln -> enforceOne(ln, srcLines[i]) }.joinToString("\n")
        else enforceOne(out, sourceText)
    }
}

// ---------------- 回显防护（同 WA Echo：归一化全等才算回显） ----------------
object Echo {
    private fun norm(s: String): String = s.filter { !it.isWhitespace() }.lowercase()
    fun isEcho(src: String, out: String): Boolean = norm(src) == norm(out) && src.isNotBlank()
}

/*
 * LocalPrompt — 与 wa-translate v0.3.7+ 生产版逐字节一致（few-shot 7 条例句、
 * 词典块位置、官方指令原文）。同传与聊翻共用同一套电池结论。
 */
object LocalPrompt {
    val FEWSHOT_ID2ZH: String =
        "Contoh: \"Minggu depan tim maintenance akan merapat\" -> \"下周维修班组将到场\"\n" +
        "Contoh: \"Suhu roller A003 normal\" -> \"A003辊温正常\"\n" +
        "Contoh: \"Bak limbah penuh\" -> \"废料池满了\"\n" +
        "Contoh: \"Laporan shift malam sudah dikumpulkan\" -> \"夜班报告已经交上去了\"\n" +
        "Contoh: \"Suara bising dari ruang genset mengganggu\" -> \"发电机房传来的噪音很扰人\"\n" +
        "Contoh: \"Cat tembok warna biru sudah dibeli\" -> \"蓝色墙面漆已经买好了\"\n" +
        "Contoh: \"Jadwal lembur minggu ini sudah keluar\" -> \"本周加班安排已经公布了\""

    // v0.5.5.17：指令补简洁约束——真机 v0.5.5.16 演讲长句（120+字符）译出解释性
    // 扩写（"疑似与酸雾有关，这是否真的标志着…"），decode 是 CPU 上最贵环节，
    // 译文膨胀直接翻倍墙钟时间。few-shot 例句全为短句直译=行为示范，指令条款
    // 与之同向，不引入新失败模式。
    private const val INSTR_ID2ZH = "将以下文本翻译为中文，注意只需要输出翻译后的结果，不要额外解释，译文简洁、与原文等长，不扩写："

    /** id→zh 布局实锤：示例在前+指令紧邻原文；词典块放示例与指令之间（复读率=0）。
     *  zh→id 无 few-shot（WA 同结论：方向指令直出即可）。 */
    fun withDict(src: String, target: String, dict: List<Term>): String {
        if (target == "id") {
            val base = "将以下文本翻译为印度尼西亚语，注意只需要输出翻译后的结果，不要额外解释：\n\n$src"
            if (dict.isEmpty()) return base
            val refLines = dict.map { "${it.val_} 翻译成 ${it.key}" }
            return "参考下面的翻译：\n" + refLines.joinToString("\n") + "\n\n" + base
        }
        if (dict.isEmpty()) return FEWSHOT_ID2ZH + "\n\n" + INSTR_ID2ZH + "\n\n" + src
        val refLines = dict.map { "${it.key} 翻译成 ${it.val_}" }
        return FEWSHOT_ID2ZH + "\n\n参考下面的翻译：\n" + refLines.joinToString("\n") + "\n\n" + INSTR_ID2ZH + "\n\n" + src
    }

    fun base(src: String, target: String): String = withDict(src, target, emptyList())

    /** v0.5.5.17：终稿 decode 预算封顶——CPU decode 每 token ~80-100ms，256 无上限
     *  时扩写/复读环直接吃满 20s+。按输入字符数与方向给：
     *  id→zh：印尼语 2 字符≈1 汉字≈1 token，src/2+32；
     *  zh→id：1 汉字≈5 印尼字符≈2 token，src*2+32。
     *  下限保短句，上限 192（192×90ms≈17s 已是忍耐极限）。 */
    fun mtTokenBudget(srcLen: Int, toId: Boolean): Int =
        (if (toId) srcLen * 2 else srcLen / 2) .let { it + 32 }.coerceIn(48, 192)

    /** v0.5.5.15：例句改为 (印尼文源句 → 中文译文) 配对，闸门能判断"源文本是否
     *  真的对应这条例句"。旧版只数中文例句命中条数（≥2），实录音模拟（2026-10-15）
     *  暴露漏洞：ASR 垃圾段 "bakar-bakar" 让 MT 单句回显 "废料池满了" 漏网上屏。 */
    private val EXAMPLE_PAIRS = listOf(
        "minggu depan tim maintenance akan merapat" to "下周维修班组将到场",
        "suhu roller a003 normal" to "A003辊温正常",
        "bak limbah penuh" to "废料池满了",
        "laporan shift malam sudah dikumpulkan" to "夜班报告已经交上去了",
        "suara bising dari ruang genset mengganggu" to "发电机房传来的噪音很扰人",
        "cat tembok warna biru sudah dibeli" to "蓝色墙面漆已经买好了",
        "jadwal lembur minggu ini sudah keluar" to "本周加班安排已经公布了")

    fun parrotExamples(out: String): Boolean = parrotExamples("", out)

    fun parrotExamples(src: String, out: String): Boolean {
        val echoLine = out.lineSequence().any {
            (it.contains("->") || it.contains("→")) &&
                (it.contains("\"") || it.contains("“") || it.contains("「") ||
                 it.contains("Contoh") || it.contains("示例") || it.contains("例如"))
        }
        if (echoLine) return true
        val srcL = src.lowercase()
        val outT = out.trim()
        // 命中例句 且 输出长度 ≈ 例句长度（+2，即输出基本就是例句本身）
        // 且 源文本并不对应这条例句 → 判复读。源文本对应时是合法译文，放行。
        if (EXAMPLE_PAIRS.any { (id, zh) ->
                outT.contains(zh) && outT.length <= zh.length + 2 &&
                    !srcMatchesExample(srcL, id)
            }) return true
        // v0.5.5.20 ①换序复读：输出=例句换序（真机 v0.5.5.18 实证："ma"→
        // "维修班组下周将到场。"——contains 判据被词序变化绕过）。去标点后
        // 字符多重集相同即判复读。
        val sig = { s: String ->
            s.replace(Regex("[\\p{Z}\\p{P}\\p{S}]"), "").toCharArray().sorted()
        }
        if (EXAMPLE_PAIRS.any { (id, zh) ->
                kotlin.math.abs(outT.length - zh.length) <= 3 &&
                    sig(outT) == sig(zh) && !srcMatchesExample(srcL, id)
            }) return true
        // v0.5.5.20 ②拼接复读：输出由 ≥2 条例句译文拼成（长度判据对拼接失效）。
        // 命中 ≥2 条例句且其中无源文支撑的例句覆盖输出主体 → 判复读。
        val matched = EXAMPLE_PAIRS.filter { (_, zh) -> outT.contains(zh) }
        if (matched.size >= 2) {
            val unbacked = matched.count { (id, _) -> !srcMatchesExample(srcL, id) }
            val covered = matched.sumOf { (_, zh) -> zh.length }
            if (unbacked >= 2 || (unbacked >= 1 && covered >= outT.length - 4)) return true
        }
        return false
    }

    /** 源文本有 ≥2 个例句实词 → 认为用户真的说了这句，译文合法。 */
    private fun srcMatchesExample(srcLower: String, idPhrase: String): Boolean {
        val words = idPhrase.split(' ').filter { it.length >= 3 }
        return words.count { containsTerm(srcLower, it) } >= 2
    }

    // ---------------- 词典按需注入（同 WA v0.3.1 ②） ----------------
    fun matchedDict(src: String, target: String, dict: List<Term>): List<Term> {
        if (dict.isEmpty() || src.isEmpty()) return emptyList()
        val lower = src.lowercase()
        return dict.filter { containsTerm(lower, srcTermOf(it, target).lowercase()) }
    }

    private fun srcTermOf(t: Term, target: String): String = if (target == "id") t.val_ else t.key

    private fun isAsciiWord(c: Char) = c in 'a'..'z' || c in '0'..'9'

    fun containsTerm(hayLower: String, termLower: String): Boolean {
        if (termLower.isEmpty()) return false
        val hasAscii = termLower.any { isAsciiWord(it) }
        if (!hasAscii) return termLower.length >= 2 && hayLower.contains(termLower)
        var from = 0
        while (true) {
            val i = hayLower.indexOf(termLower, from)
            if (i < 0) break
            val beforeOk = i == 0 || !isAsciiWord(hayLower[i - 1])
            val j = i + termLower.length
            val afterOk = j >= hayLower.length || !isAsciiWord(hayLower[j])
            if (beforeOk && afterOk) return true
            from = i + 1
        }
        if (termLower.length >= 5) {
            for (len in (termLower.length - 1) downTo maxOf(4, termLower.length - 2)) {
                if (len < 4) continue
                val stem = termLower.substring(0, len)
                from = 0
                while (true) {
                    val i = hayLower.indexOf(stem, from)
                    if (i < 0) break
                    val beforeOk = i == 0 || !isAsciiWord(hayLower[i - 1])
                    val j = i + stem.length
                    val afterOk = j >= hayLower.length || !isAsciiWord(hayLower[j])
                    if (beforeOk && afterOk) return true
                    from = i + 1
                }
            }
        }
        return false
    }
}

// ---------------- 提示词回显检测（同 WA v0.3.7 F6；短语集裁到同传生产提示词实际存在的） ----------------
object InstructionEcho {
    val PHRASES = listOf(
        "将以下文本翻译", "注意只需要输出", "不要额外解释", "参考下面的翻译",
        "翻译成印度尼西亚语", "示例", "Contoh:",
    )
    fun hit(out: String): String? {
        val t = out.trim()
        if (t.isEmpty() || t.length > 120) return null
        return PHRASES.firstOrNull { t.contains(it) }
    }
}

/*
 * v0.5.5 新增四件（D 系列单测）：
 *  AudioNorm   — ASR 前逐段峰值归一化（真机 2026-10-18 日志 rms=0.003~0.009 远场工况，
 *                whisper 在低电平下转写崩+复读环加重；纯增益不改波形内容）。
 *  GarbageGate — 复读折叠后的残段闸门（"。"/"那。"/raw=207→"ini," 这类垃圾不再出卡片）。
 *  CpuPin      — big.LITTLE 核簇规划（按 cpuinfo_max_freq 分簇；MT=最高频簇，ASR=其余）。
 *  AutoDir     — 双向自动识别的按文字路由（转写含 CJK→目标 id，否则→目标 zh-CN）。
 */
object AudioNorm {
    const val TARGET_PEAK = 0.25f   // 归一化目标峰值
    const val THRESHOLD   = 0.10f   // 峰值高于此不动（正常近场讲话峰值 0.1~0.6）
    const val MAX_GAIN    = 8f      // 增益上限：防底噪段被放大 100× 把噪声喂进 whisper

    fun peak(pcm: FloatArray): Float {
        var p = 0f
        for (v in pcm) { val a = if (v < 0) -v else v; if (a > p) p = a }
        return p
    }

    /** 峰值 → 线性增益。1.0=不动。 */
    fun gainFor(p: Float): Float {
        if (p <= 0f || p >= THRESHOLD) return 1f
        val g = TARGET_PEAK / p
        return if (g > MAX_GAIN) MAX_GAIN else g
    }
}

/*
 * SlowAgc — 采集级慢速预增益（v0.5.5.5）。真机 v0.5.5.4 取证：视频外放台词 rms
 * 0.009~0.024 / peak 0.05~0.10，Silero VAD 在原始轻音频上概率压不过 0.5 →
 * 整段台词被当非语音丢弃（18s 空窗，视频台词没停）。事后逐段增益救不了：
 * VAD 已经漏检，段根本没闭合。
 * 方案：按最近窗口的「峰值百分位」慢速调增益（时间常数 ~秒级，一句内不跳变），
 * 目标 peak≈0.3；上限 MAX_GAIN 防底噪放大。VAD 与 ASR 都用增益后信号。
 * 纯函数状态机（JVM 可测）：每窗喂 peak，输出该窗应使用的 gain。
 */
object SlowAgc {
    class State(val maxGain: Float = 6f, val targetPeak: Float = 0.30f,
                val silencePeak: Float = 0.010f) {
        var gain: Float = 1f; var floor: Float = 0f   // floor=近期噪声底（滑窗最小 peak）
        internal val win = FloatArray(64)             // 最近 64 窗 peak（64*32ms≈2s）
        internal var idx = 0; internal var filled = 0
    }

    /** 喂一窗 peak，返回该窗输出应乘的 gain（含更新后的平滑增益）。 */
    fun feed(st: State, peak: Float): Float {
        // 噪声底：滑窗内最小的 peak（静音窗会把 floor 拉下来）
        if (peak < st.floor || st.filled < 64) st.floor = if (st.filled == 0) peak else minOf(st.floor, peak)
        st.win[st.idx] = peak; st.idx = (st.idx + 1) % 64
        if (st.filled < 64) st.filled++
        // floor 缓慢回升（防一次极小窗永久钉死）：每窗向滑窗中位数方向爬
        if (st.floor > 0f && st.filled >= 16) {
            val sorted = st.win.copyOfRange(0, st.filled).also { java.util.Arrays.sort(it) }
            val med = sorted[sorted.size / 2]
            if (st.floor < med) st.floor = st.floor * 0.999f + med * 0.001f
        }
        // 静音窗不参与目标计算（peak<silencePeak 时保持现增益，防把噪声底当语音拉高）
        if (peak >= st.silencePeak) {
            val want = (st.targetPeak / peak).coerceIn(1f, st.maxGain)
            // 平滑：新增益 = 0.98*旧 + 0.02*want（~50 窗≈1.6s 时间常数）
            st.gain = st.gain * 0.98f + want * 0.02f
        }
        return st.gain
    }
}

object GarbageGate {
    /** 复读折叠后的残段判拒。rawLen=折叠前长度（环燃料证据）。
     *  真机形态："。"、"那。"（单字+标点）、raw=207→"ini,"（环折剩的碎片）。 */
    fun reject(trimmed: String, rawLen: Int): String? {
        val core = trimmed.count { it.isLetterOrDigit() }
        if (core < 2) return "残段(${core}实词字符)"
        if (rawLen >= 80 && core <= 6) return "复读残段(raw=$rawLen→$core)"
        return null
    }
}

object CpuPin {
    class Clusters(val bigMask: Long, val smallMask: Long,
                   val bigCount: Int, val smallCount: Int)

    /** freqs[i]=cpu i 的 cpuinfo_max_freq（kHz）。单簇/核数<4 → null（不绑，行为同旧版）。
     *  big = 频率 ≥ 0.8×max 的全部簇；small = 其余。
     *  POCO F5: [1804800×4, 2496000×3, 2995200] → big={4,5,6,7}(X2+A710×3) small={0..3}(A510×4)
     *  ——与 v0.2.3 真机 A/B「MT 4 核最快」的性能簇 4 核吻合（纯最高频簇只有 X2 1 核，
     *  会把 MT 绑死在 1 核上，故用 0.8×max 相对阈值而非"最高频簇"）。 */
    fun plan(freqs: List<Int>): Clusters? {
        if (freqs.size < 4) return null
        val maxF = freqs.maxOrNull() ?: return null
        if (freqs.all { it == maxF }) return null   // 单簇不绑
        val big = freqs.withIndex().filter { it.value.toLong() * 5 >= maxF.toLong() * 4 }
            .map { it.index }
        val small = freqs.withIndex().filter { it.value.toLong() * 5 < maxF.toLong() * 4 }
            .map { it.index }
        if (big.isEmpty() || small.isEmpty()) return null
        fun mask(cores: List<Int>): Long {
            var m = 0L
            for (c in cores) if (c in 0..63) m = m or (1L shl c)
            return m
        }
        return Clusters(mask(big), mask(small), big.size, small.size)
    }
}

object AutoDir {
    /** 双向自动模式的路由：转写含 ≥2 个 CJK 字 → 目标是印尼语，否则 → 目标中文。
     *  按转写文字路由而非 whisper 语言检测——检测错语言时输出文字仍暴露真实语种，
     *  文字判据是最后一道防线（whisper 把印尼语听出中文字符时也能正确路由）。 */
    fun tgtOf(text: String): String =
        if (LangGate.cjkCount(text) >= 2) "id" else "zh-CN"
}

/*
 * TextTrans — v0.5.5.23 打字翻译纯函数（零 Android 依赖，JVM 直测）。
 * 方向判别与 auto 同款 CJK 判据，但门槛=1：手工输入「好」「OK」这类单字/短词
 * 是合法请求（ASR 碎段才有 ≥2 门槛防垃圾）。用户可手动覆盖方向。
 */
object TextTrans {
    /** 自动方向：含 ≥1 汉字 → 译印尼语；纯拉丁/其他 → 译中文。 */
    fun autoTarget(text: String): String =
        if (LangGate.cjkCount(text) >= 1) "id" else "zh-CN"

    /** 流式预览防御清洗：native hold 状态机（local_engine.cpp L294-314）已在
     *  fire_stream 前剥掉空 think 块前缀，piece 正常是干净正文；此函数是双保险
     *  （万一前缀状态机漏网/未来模型变体带非空 think，未闭合块不上屏，闭合后剥块）。 */
    fun cleanStream(raw: String): String {
        val close = raw.indexOf("</think>")
        if (close >= 0) return raw.substring(close + "</think>".length).trimStart()
        val open = raw.indexOf("<think>")
        return if (open >= 0) raw.substring(0, open) else raw
    }

    /** 打字输入可达数百字符，语音段预算上限 192 会截断长文——放宽到 512，
     *  公式同 mtTokenBudget（防扩写条款仍在指令里）。 */
    fun tokenBudget(srcLen: Int, toId: Boolean): Int =
        (if (toId) srcLen * 2 else srcLen / 2).let { it + 32 }.coerceIn(48, 512)
}

// ---------------- 本地输出语言闸门（同 WA v0.3.1 ④） ----------------
object LangGate {
    fun cjkCount(s: String): Int = s.count { it.code in 0x4E00..0x9FFF }
    fun latinCount(s: String): Int = s.count { it in 'a'..'z' || it in 'A'..'Z' }

    fun ok(src: String, out: String, target: String): Boolean {
        if (out.isBlank()) return false
        val s = src.trim()
        if (s.length < 6) return true
        return if (target == "zh-CN") cjkCount(out) >= 1 else latinCount(out) >= 2
    }
}

/*
 * VadSplit — 同传分段状态机（纯函数；Silero 概率流 → 语音段）。
 * 工艺对齐 RTranslator（VAD 说完一句才提交）+ whisper.cpp 内置 vad_params 默认值：
 *   threshold=0.5  minSpeech=250ms  minSilence=500ms  maxSpeech=8s（v0.5.5.4，原15s）
 * 输入为按窗（512 样本=32ms）的语音概率列表；输出「已闭段」的样本区间。
 * 概率低于 threshold 连续 ≥ minSilence → 段闭合（前缘 pad speechPad 一起给）；
 *   段长超 maxSpeech → 强制闭（讲话人不停顿时保 ASR 延迟上限）。
 * 状态机设计成 feed(probs)→closedSegments 增量式，便于单测重放。
 */
object VadSplit {
    class Params(
        val winSamples: Int = 512,           // silero@16k
        val threshold: Float = 0.5f,
        val minSpeechMs: Int = 250,
        val minSilenceMs: Int = 500,
        // v0.5.5.4：15s→8s。真机 v0.5.5.3 日志 06:55:30 段闭合 dur=15008ms——讲话人
        // 连续 15s 不停顿时，这 15s 屏幕上一个字不出（auto 挡无 live 草稿），用户
        // 感知「卡住」。8s 硬切把无输出窗口砍半；段间上下文 prompt 已把前文带给
        // ASR/MT，切点译文能接上。
        // v0.5.6.6：8s→5s。LAN 模式默认关草稿后，长句中途屏幕完全静止，8s 的
        // 无输出窗太长；5s 让终稿出得更勤（用户方案「断句 8s→5s」）。
        val maxSpeechMs: Int = 5_000,
        // RTranslator 稳定版口径（Recorder.java:63 DEFAULT_PREV_VOICE_DURATION=1300）：
        // 语音起点往前多保 1.3s，防首字被切（真机"早上好"→"总部好"嫌疑之一=切头）。
        val speechPadMs: Int = 1300,
        val preRollChunks: Int = 41,         // 回填缓冲窗数：41×512样本@16k=1.312s ≥ speechPadMs
        // v0.5.5.7：闭合段尾回扩锚点（tail trim 0.8 的镜像补偿）。尾按静音起点*0.8
        // 裁掉 20% 静音，词尾/词头擦边音被切（真机「表弟」→「弟我帮你量」、
        // 「大这10亩」切头案例）。
        // v0.5.5.8 语义反转：从「往前拉」变「钳制上限」——新段起点
        // = max(pad 位, lastEndSample - backExpandMs)。间隙大时 pad 位在后取 pad；
        // 间隙 <1.3s（对话常态）时钳到上段尾-200ms，消掉 preRoll 重叠导致的
        // 相邻行首尾复读（真机 v0.5.5.7 13/37）。200ms 落在上段裁掉的静音区，
        // 擦边音回收保留。仅对"上一段已闭合"的段生效；会话首段/flush 段不钳。
        val backExpandMs: Int = 200,
    )

    data class Seg(val startSample: Long, val endSample: Long) {
        val durMs: Long get() = (endSample - startSample) * 1000 / 16000
    }

    class State(val p: Params = Params()) {
        var inSpeech = false
        var startSample = 0L        // 语音起点（含 pad，样本坐标）
        var curSample = 0L          // 已消费样本数
        var silenceChunks = 0
        var speechChunks = 0
        val preRoll = ArrayDeque<Float>()
        var closed = false          // 本帧内有闭段
        // v0.5.5.7：上一闭合段的 endSample（-1=会话内尚无闭合段）。新段起点
        // 从它往前回扩 backExpandMs（见 Params.backExpandMs 注释）。
        var lastEndSample = -1L
    }

    /** 喂一批概率（每概率=winSamples 样本），返回本批闭合并可提交的段列表。 */
    fun feed(st: State, probs: FloatArray): List<Seg> {
        val p = st.p
        val out = ArrayList<Seg>()
        for (prob in probs) {
            st.curSample += p.winSamples
            if (!st.inSpeech) {
                st.preRoll.addLast(prob)
                while (st.preRoll.size > p.preRollChunks) st.preRoll.removeFirst()
                if (prob >= p.threshold) {
                    st.inSpeech = true
                    st.speechChunks = 1
                    st.silenceChunks = 0
                    val padChunks = (p.speechPadMs.toLong() * 16 + p.winSamples - 1) / p.winSamples  // ms×16=样本数，按窗口向上取整（v0.2.3 修：旧整型式 200ms*16/1000=3 再 /512 → 恒 1 窗=32ms，pad 从未生效）
                    var s0 = st.curSample - p.winSamples - padChunks.toLong() * p.winSamples
                    // v0.5.5.8 B′：起点钳制。真机 v0.5.5.7 日志实证 13/37 相邻行
                    // 「上一行尾=下一行头」复读（sv-direct 段也复——SV 无 prompt，
                    // 排除 prompt 带读）：preRoll 固定回填 1.312s，对话间隙 <1.3s
                    // 时下一段音频必然重新包含上一段刚说完的词 → ASR 再转写一遍。
                    // 起点不早于上一段尾回扩锚点 lastEndSample - backExpandMs：
                    // 间隙大时 pad 位在后，取 pad 位；间隙 <1.3s 时钳到上段尾
                    // -200ms（这 200ms 落在上段裁掉的静音区，保留 v0.5.5.7 想回收
                    // 的擦边音，重叠从最多 1.3s 降到 200ms）。
                    if (st.lastEndSample >= 0L) {
                        val back = st.lastEndSample - p.backExpandMs.toLong() * 16
                        if (back > s0) s0 = back
                    }
                    st.startSample = s0.coerceAtLeast(0L)
                }
            } else {
                st.speechChunks++
                if (prob < p.threshold) st.silenceChunks++ else st.silenceChunks = 0
                val durSamples = st.curSample - st.startSample
                val silenceLong = st.silenceChunks.toLong() * p.winSamples * 1000 / 16000 >= p.minSilenceMs
                val tooLong = durSamples * 1000 / 16000 >= p.maxSpeechMs
                if (silenceLong || tooLong) {
                    val end = st.curSample -
                        (if (silenceLong) (st.silenceChunks.toLong() * p.winSamples * 8 / 10) else 0L) // pad 尾=静音起点*0.8
                    val endSafe = end.coerceAtLeast(st.startSample + p.winSamples.toLong())
                    val speechMs = (endSafe - st.startSample) * 1000 / 16000
                    if (speechMs >= p.minSpeechMs) {
                        out.add(Seg(st.startSample, endSafe))
                        st.lastEndSample = endSafe   // v0.5.5.7：供下一段起点回扩锚点
                    }
                    st.inSpeech = false
                    st.silenceChunks = 0
                    st.speechChunks = 0
                    st.preRoll.clear()
                }
            }
        }
        return out
    }

    /** 会话停止时把未闭合的活跃语音段强制输出（tail flush）。 */
    fun flush(st: State): List<Seg> {
        if (!st.inSpeech) return emptyList()
        val s = Seg(st.startSample, st.curSample)
        st.inSpeech = false
        st.preRoll.clear()
        return if (s.durMs >= st.p.minSpeechMs) listOf(s) else emptyList()
    }
}

/*
 * SimulGate — 段级质量闸门（whisper 幻觉防线，同传新增；S 系列单测）：
 *   ① 短爆判定用**音频能量**不用字长（v0.2.1 重写；真机教训：旧字长规则把
 *      zh2id 方向的正常中文问候"晚上好"(870ms/1词/3字) 三条全命中必拒，
 *      短问候被系统性吞掉。人声短句=高能量，产线底噪短爆=低能量，RMS 一刀分开）。
 *   ② 重复段抑制：与上一条**已提交**转写归一化相同 → 丢弃（whisper 静音幻觉
 *      典型形态=同一条"谢谢大家/字幕由XX提供"反复出现；v0.2.1 判据 6字→3字，
 *      "晚上好"连说两遍第二遍必须被判复读）。
 *   ③ 已知幻觉短语黑名单（中英印尼高频片尾语）
 * 纯函数，无状态列表注入，便于 JVM 断言。rms=段音频 RMS 能量（Float pcm，±1 标度）。
 */
/*
 * AsrBucket — v0.2.7 ASR 分桶窗决策（纯函数，单测 A 系列断言）：
 * 历史：v0.2.4 整窗 1500 帧恒定 2.4s（与音频长短无关——短段白算 3/4 encoder）；
 * v0.2.5 连续变长窗真机翻车（每段新图形状 + 小窗切尾→温度重试风暴 8908ms）。
 * 护栏：① 桶表最多 4 档（有限图形状，重建可预期）；② 桶容量 ≥ 帧数+margin 向上取整，
 * 绝不截断音频；③ 帧数超最大桶/模型异常 → 0（整窗兜底，=v0.2.6 行为）。
 * nLen=模型窗帧数（whisper small/base=1500）。margin=10 帧=200ms pad 防边界截断。
 */
object AsrBucket {
    const val MARGIN = 10

    /** pcm 样本数（16k）→ whisper mel 帧数（320 样本/帧，向上取整）。 */
    fun framesOf(samples: Int): Int = (samples + 319) / 320

    /** 返回 audio_ctx（帧数）；0 = 整窗。 */
    fun pick(samples: Int, nLen: Int): Int {
        if (nLen <= 0) return 0
        val f = framesOf(samples)
        // 升序候选桶：< nLen 才有意义（= nLen 等于整窗无收益）；+MARGIN 保证装得下
        for (b in intArrayOf(200, 400, 700, 1100)) {
            if (b >= nLen) break                      // 剩余落兜底整窗
            if (b >= f + MARGIN) return b
        }
        return 0                                      // 长段/异常：整窗
    }
}

/**
 * AsrRepeat — v0.2.9 复读折叠（纯函数，单测 B 系列断言）：
 * 真机取证 v0.2.8：whisper 对短音频+底噪陷入 decoder 复读环，"晚上好"×55=330 字
 * 喂 MT 陪翻 19.8s + 刷屏（RTranslator 2.1.2 更新日志承认同一 bug，修法同类截断）。
 * max_tokens=64 引擎侧封顶环长后，出文仍是"晚上好"×20——这里把连续 ≥3 次重复的
 * 短语单元折叠成 1 次，多轮扫描处理嵌套（A×3 B×3 AB×3 → A B AB）。
 * 扫描顺序=单元由短到长：先抓原始单元（晚上好×8 → ×1），避免长窗口把"晚上好晚上好"
 * 当单元只折到 ×2。护栏（宁可漏折不误伤）：①单元 ≥2 字且非全同字——"哈哈哈/好好好"
 * 单字重复是正常中文不动；②恰好 2 次不动（用户可能真说了两遍，如"中午好中午好"）；
 * ③尾部不完整重复保留（"…晚上好晚上好晚上"末尾"晚上"留着）。
 */
object AsrRepeat {
    const val MIN_UNIT = 2        // 单元最少字符数（1 字重复=正常中文，不动）
    const val MIN_RUN = 3         // 连续重复次数阈值（2 次不动）

    /**
     * v0.2.9 引擎侧复读环 token 上限（帧=whisper mel 帧，20ms/帧）：
     * v0.3.1 起 max(64, frames/4)。锚点：正常中文语速 ~2.5 token/s、英文朗读 jfk
     * 11.5s 段实测 65 token；frames/4 = 12.5 token/s 给长语音 2 倍余量绝不误伤。
     * v0.3.0 真机实证 floor 96 给复读环留了 4 倍跑道（2.4s 段 raw=146≈96 截断点，
     * 复读率 43%）；正常 2-4s 中文段只需 15-25 token，floor 降到 64 仍有 ~3 倍
     * 余量，jfk 全长 575 帧走公式 143 不受影响。0 = 未知长度不限制（整窗兜底同
     * 旧行为，交给 collapse）。
     */
    fun tokenCap(frames: Int): Int = if (frames <= 0) 0 else maxOf(64, frames / 4)

    fun collapse(s: String): String {
        var cur = s
        var guard = 0
        outer@ while (guard++ < 10) {
            var changed = false
            for (len in MIN_UNIT..(cur.length / MIN_RUN)) {   // 短单元优先=原始单元
                var i = 0
                while (i + len <= cur.length) {
                    val unit = cur.substring(i, i + len)
                    if (unit.all { it == unit[0] }) { i += len; continue }  // 全同字单元跳过
                    var k = i + len
                    while (k + len <= cur.length && cur.substring(k, k + len) == unit) k += len
                    val times = (k - i) / len
                    if (times >= MIN_RUN) {
                        cur = cur.substring(0, i) + unit + cur.substring(k)
                        changed = true
                        // v0.3.1：折叠后若串尾恰是该单元的真前缀（截断环的半截尾巴，
                        // 如 "晚上你要吃些什么东西"×N + "晚上你要吃些什么东"）→ 删尾。
                        // 只在本次确认 ≥3 连复读之后判定，正常句不会误伤。
                        for (t in len - 1 downTo 1) {
                            if (cur.length > len && cur.endsWith(unit.substring(0, t))) {
                                cur = cur.substring(0, cur.length - t)
                                break
                            }
                        }
                        continue@outer
                    }
                    i = k   // 已确认的非重复区直接跳过（k 至少 i+1，循环安全）
                }
            }
            if (!changed) break
        }
        return cur
    }

    /** v0.3.1：本段是否经过复读折叠（调用方据此切断段间 prompt 反馈环）。 */
    fun wasFolded(raw: String): Boolean = collapse(raw) != raw
}

/**
 * EchoTrim — v0.5.5.8 A：相邻行首尾回声去重（纯函数，单测 D 系列断言）。
 * 真机 v0.5.5.7 日志 13/37 相邻行「上一行尾=下一行头」（"…可你看看"→"可你看看这
 * 院里院外"、"…天暖"→"天暖了"）。根因=VAD preRoll 回填 1.3s 与上一段音频重叠
 * （B′ 已从源头钳制），此处为显示/译文侧兜底：新文开头与上一文结尾存在 ≥2 字
 * 重叠 → 裁掉新文的该重叠前缀。
 * 护栏：①重叠 <2 字不动（用户原话阈值"≥2 字"；1 字重叠如"…好"+"好吃"误伤正常
 * 续话）；②取最大重叠 k（"三哥"vs"三哥说"取 2 不取 1）；③裁后为空则不裁（整行
 * 复读归 SimulGate 同段闸门管，不归这里）；④只裁开头一处，不递归。
 */
object EchoTrim {
    const val MIN_OVERLAP = 2
    const val MAX_OVERLAP = 16      // 重叠窗上限：>16 字的"重叠"多半是整句复读，交给闸门

    /** prev=上一行（已上屏文本），cur=本行新文本。返回裁掉重叠前缀后的 cur。 */
    fun trim(prev: String?, cur: String): String {
        if (prev.isNullOrEmpty() || cur.length < MIN_OVERLAP) return cur
        val p = prev.trimEnd()
        val maxK = minOf(p.length, cur.length, MAX_OVERLAP)
        for (k in maxK downTo MIN_OVERLAP) {
            if (p.endsWith(cur.substring(0, k))) {
                val rest = cur.substring(k)
                if (rest.isBlank()) return cur   // 整行=回声：不裁（留给闸门/原样）
                return rest
            }
        }
        return cur
    }
}

/**
 * SegMerge — v0.5.5.18 碎段合并（真机 v0.5.5.17 实证：用户放慢语速时 VAD 切出
 * "selama"/"siang"/"so"/"si" 单词级碎段，每段都付 MT 一遍全量固定开销，90s 会话
 * MT 被调 19 次≈50s 纯翻译；且碎段喂 MT 出 "si→员工" 类幻觉译）。
 * 判据：词级碎段缓冲不立即送译，与后续段合并；合并超 MAX 字符或超时 FLUSH_MS
 * 无新段 → 放行。放行进 MT 的永远是接近完整的句子（同 RTranslator 轮替思路）。
 */
object SegMerge {
    const val MIN_LATIN = 8        // 拉丁碎段阈值：<8 字符（≈2-3 词）先扣住
    const val MIN_CJK = 4          // 汉字碎段阈值：<4 字（≈2 词）先扣住
    const val MAX_MERGED = 40      // 合并后达此长度直接放行（不再扣，防长句延迟）
    const val FLUSH_MS = 2500L     // 扣住后最长等待：超时放行（延迟上限=一次 MT 固定开销）

    fun isFragment(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val cjk = t.count { it.code in 0x4E00..0x9FFF }
        return if (cjk > 0) t.length < MIN_CJK else t.length < MIN_LATIN
    }

    /** 合并两截：双方都是拉丁词→加空格；任一以汉字结尾→直连（中文无词间空格）。 */
    fun join(a: String, b: String): String {
        if (a.isBlank()) return b
        if (b.isBlank()) return a
        val last = a.last().code
        return if (last in 0x4E00..0x9FFF || last in 0x3000..0x303F ||
                   last == '，'.code || last == '。'.code || last == '、'.code) a + b
               else a + " " + b
    }

    /** 放行判据：非碎段、或合并够长、或已等待超时。 */
    fun shouldFlush(merged: String, waitedMs: Long): Boolean =
        !isFragment(merged) || merged.trim().length >= MAX_MERGED || waitedMs >= FLUSH_MS

    /** v0.5.5.20 低密度噪声段：真机 v0.5.5.18 实证 2598ms 音频只转写出
     *  "selama"（2.3 字符/秒）——Zipformer 对环境噪声/远场轻响的幻听形态。
     *  密度按音节加权：1 汉字≈1 音节≈4.5 印尼字符（印尼语平均词长）。
     *  慢速讲话下限：印尼语 ≈6 加权字符/秒，中文 5 字/3s=7.5；判据取
     *  加权密度 <4/秒 且文本 <12 字符（长文本密度自然高，不误伤）。 */
    fun lowDensity(text: String, audioMs: Long): Boolean {
        if (audioMs < 1000 || text.length >= 12) return false
        val cjk = text.count { it.code in 0x4E00..0x9FFF }
        val weighted = (text.length - cjk) + cjk * 4.5
        return weighted * 1000.0 < audioMs * 4.0
    }
}

/**
 * SimulPrompt — v0.3.0 段间上下文拼装（纯函数，单测 C 系列断言）：
 * VAD 切段碎句（"还专门给""轮你""大概一小"），whisper 单段推理无上文，
 * 同音错字（排钱/赔钱、网袋/望外）无法消歧。fix：每段解码前喂上一段尾部 ≤20 字
 * 作 initial_prompt，whisper.cpp L7119 拼到 prompt_init 后作为条件。
 *
 * 护栏（与复读折叠不同向）：
 *  ① 上文若为复读折叠后的残段（"汤汤汤"）→ 不喂（上下文会被污染成复读）
 *  ② 上文过短（<3 字符）→ 不喂（信息量低、占 token 槽）
 *  ③ 上文含明显非中文字符（看视频场景中英混杂）→ 截断到最后一个汉字处
 *  ④ 上文超 20 字只取尾部
 *
 * 返回 null = 本段不传 prompt，走 whisper 默认（无上下文）。
 */
object SimulPrompt {
    const val MAX_TAIL = 20          // 喂给 whisper 的尾部字（与 token 预算 ≈ 1:1.5 对齐）
    const val MIN_LEN = 3            // 短于 3 字不上 prompt（信息量低）

    /** 是否为复读折叠残段：含 ≥3 连续同字（"汤汤汤"/"啊啊啊"）→ 视为复读污染。 */
    private fun isRepeatNoise(s: String): Boolean {
        if (s.length < 3) return false
        var i = 0
        while (i < s.length - 2) {
            if (s[i] == s[i + 1] && s[i] == s[i + 2]) return true
            i++
        }
        return false
    }

    /** 截到最后一个汉字（CJK）处：含尾部非 CJK 字符的输入截断成 CJK 子串。
     *  "纯英文内容abc" → "纯英文内"（从末位 c/b/a 反向找到第一个 CJK 字符"容"，end 落在其前）
     *  "Hello world 你好世" → "Hello world 你好世"（末位 CJK，整串保留） */
    private fun lastCjkCut(s: String): String {
        var end = s.length
        while (end > 0 && !(s[end - 1].code in 0x4E00..0x9FFF)) end--
        return s.substring(0, end)
    }

    /** 上文 → initial_prompt；null = 不传。 */
    fun build(prev: String?): String? {
        if (prev.isNullOrEmpty()) return null
        val trimmed = prev.trim()
        if (trimmed.length < MIN_LEN) return null
        if (isRepeatNoise(trimmed)) return null
        // 截 CJK 末尾 + 长度限
        val cjk = lastCjkCut(trimmed)
        if (cjk.isEmpty()) return null
        return if (cjk.length > MAX_TAIL) cjk.substring(cjk.length - MAX_TAIL) else cjk
    }
}

object SimulGate {
    val HALLUCINATION = listOf(
        "谢谢大家", "谢谢观看", "感谢观看", "字幕由", "字幕制作", "本期视频",
        "关注我的", "请点赞", "好了", "就这样", "不知道",
        "thank you", "thanks for watching", "please subscribe", "bye",
        "terima kasih", "sudah", "oke oke", "ya ya",
    )

    // 人声短段的能量底线：低于此值且 <1.5s → 判底噪短爆。
    // 正常讲话（手机贴近、语音清晰）活跃帧能量 0.02–0.15；底噪短爆 0.001–0.008。
    const val NOISE_RMS = 0.012

    /**
     * 语音能量 = 20ms 分帧 RMS 后取**最高 30% 帧的均值**。
     * 为什么不用整段 RMS：段带 0.5s preRoll pad + 尾静音，整段均值被稀释，
     * 响人声短句可能掉到噪声线以下（误杀）。取高分帧则 pad 免疫：
     * 噪声爆所有帧都低，人声必有高帧。
     */
    fun rms(pcm: FloatArray): Double {
        if (pcm.isEmpty()) return 0.0
        val frame = 320                                  // 20ms@16k
        val nf = pcm.size / frame
        if (nf == 0) {
            var s = 0.0; for (v in pcm) s += v.toDouble() * v
            return kotlin.math.sqrt(s / pcm.size)
        }
        val energies = DoubleArray(nf)
        for (f in 0 until nf) {
            var s = 0.0
            val base = f * frame
            for (i in 0 until frame) { val v = pcm[base + i]; s += v.toDouble() * v }
            energies[f] = kotlin.math.sqrt(s / frame)
        }
        energies.sort()
        val top = (nf * 3 + 9) / 10                      // ceil(nf*0.3)
        var sum = 0.0
        for (i in nf - top until nf) sum += energies[i]
        return sum / top
    }

    fun norm(s: String): String = s.lowercase().trim().replace(Regex("\\s+"), " ")

    /** 返回 null=放行；非 null=拒收原因（进日志） */
    fun reject(text: String, audioMs: Long, audioRms: Double, prevTexts: List<String>): String? {
        val t = text.trim()
        if (t.isEmpty()) return "空转写"
        if (audioMs < 350) return "短爆(<0.35s)"
        if (audioMs < 1500 && audioRms < NOISE_RMS) return "低能量短爆"
        val n = norm(t)
        // v0.5.5.4 收紧误杀：旧判据「≤14字且含黑名单词」把真实句「的不对，我也
        // 不知道该。」(12字含"不知道")当幻觉拒了（真机 v0.5.5.3 L106）。whisper
        // 静音幻觉的形态=片尾语**几乎独占整段**；真实长句里顺带出现这些词则必须
        // 放行。新判据：黑名单词命中且整段长度≤词长+4（词独占为主干才拒）。
        if (HALLUCINATION.any { val h = norm(it); n.contains(h) && n.length <= h.length + 4 })
            return "幻觉短语"
        // 与前两条之一完全相同（归一化）且 ≥3 字 → 复读段（同 WA parrot 判据 ≥2 命中思路）
        val dup = prevTexts.takeLast(2).count { norm(it) == n }
        if (dup >= 1 && n.length >= 3) return "重复段"
        return null
    }
}
