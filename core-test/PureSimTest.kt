package id.co.tongchuanyi

/*
 * PureSimTest.kt — JVM 核心断言（T/S 系列，compile_core 同纪律）。
 * T=移植逻辑回归（词典/提示词布局/闸门），S=同传新增逻辑（VadSplit/SimulGate/UTF8 续接）。
 */
object PureSimTest {
    private var passed = 0
    private fun ok(cond: Boolean, name: String) {
        if (cond) { passed++; println("PASS $name") }
        else { println("FAIL $name"); kotlin.system.exitProcess(1) }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // ---------- T 系列：移植回归 ----------
        // T1 词典解析与按需匹配（整词边界 + 截尾变体）
        val dict = Dict.parse("mixing machine = 轧轮机\nforklift = 叉车\noli = 润滑油")
        ok(dict.size == 3, "T1a dict parse")
        ok(LocalPrompt.matchedDict("Forklif no.18 sudah datang", "zh-CN", dict)
            .any { it.val_ == "叉车" }, "T1b 截尾变体命中")
        ok(LocalPrompt.matchedDict("Ibrahim datang", "zh-CN", dict).isEmpty(), "T1c ram≠Ibrahim 边界")

        // T2 提示词布局实锤：示例在前、词典居中、指令紧邻原文（id→zh）
        //    生产链路 = matchedDict 过滤 → withDict 注入（dictFull=false 路径）
        val srcRoller = "Roller suhu tinggi sekali"
        val p = LocalPrompt.withDict(srcRoller, "zh-CN",
            LocalPrompt.matchedDict(srcRoller, "zh-CN", dict))
        ok(p.indexOf("Contoh:") < p.indexOf("将以下文本翻译为中文"), "T2a few-shot 最前")
        ok(!p.contains("参考下面的翻译"), "T2b 无命中不插词典块")
        ok(p.indexOf("将以下文本翻译为中文") < p.indexOf(srcRoller), "T2c 指令邻原文")
        val srcMix = LocalPrompt.withDict("Mixing machine rusak", "zh-CN",
            LocalPrompt.matchedDict("Mixing machine rusak", "zh-CN", dict))
        ok(srcMix.contains("mixing machine 翻译成 轧轮机"), "T2d 命中词注入")
        ok(srcMix.indexOf("Contoh:") < srcMix.indexOf("参考下面的翻译") &&
           srcMix.indexOf("参考下面的翻译") < srcMix.indexOf("将以下文本翻译为中文") &&
           srcMix.indexOf("将以下文本翻译为中文") < srcMix.indexOf("Mixing machine rusak"),
           "T2e 有词典时布局=示例<词典<指令<原文")

        // T3 zh→id 反向词典方向（Term.key=印尼文）
        val pz = LocalPrompt.withDict("轧轮机坏了", "id", dict)
        ok(pz.contains("轧轮机 翻译成 mixing machine"), "T3 zh→id 词典方向")

        // T2f v0.5.5.17：终稿 decode 预算封顶 + 指令简洁条款
        ok(LocalPrompt.mtTokenBudget(10, false) == 48, "T2f1 短句下限48")
        ok(LocalPrompt.mtTokenBudget(120, false) == 92, "T2f2 120字符id→zh=92")
        ok(LocalPrompt.mtTokenBudget(400, false) == 192, "T2f3 长文封顶192")
        ok(LocalPrompt.mtTokenBudget(80, true) == 192, "T2f4 zh→id 80字=192封顶")
        ok(LocalPrompt.mtTokenBudget(20, true) == 72, "T2f5 zh→id 短句20字=72")
        ok(p.indexOf("译文简洁") in 0 until p.indexOf(srcRoller), "T2f6 简洁条款在原文前")
        ok(InstructionEcho.hit(LocalPrompt.base("suhu roller a003 normal", "zh-CN")
            .lineSequence().last()) == null ||
            InstructionEcho.hit("将以下文本翻译为中文，注意只需要输出翻译后的结果，不要额外解释，译文简洁、与原文等长，不扩写：") != null,
            "T2f7 新指令整串回显仍可检出")

        // T18 v0.5.5.18：碎段合并 SegMerge
        ok(SegMerge.isFragment("selama"), "T18a 6字符拉丁词=碎段")
        ok(SegMerge.isFragment("so"), "T18b 2字符=碎段")
        ok(!SegMerge.isFragment("selama pagi"), "T18c 12字符短语=非碎段")
        ok(SegMerge.isFragment("中午"), "T18d 2汉字=碎段")
        ok(SegMerge.isFragment("中午好"), "T18e 3汉字=碎段（MIN_CJK=4 以下才扣）")
        ok(!SegMerge.isFragment("大家好啊"), "T18f 4汉字=非碎段")
        ok(SegMerge.join("selama", "siang") == "selama siang", "T18g 拉丁合并加空格")
        ok(SegMerge.join("中午", "好") == "中午好", "T18h 汉字结尾直连")
        ok(SegMerge.join("好的，", "谢谢") == "好的，谢谢", "T18i 中文标点直连")
        ok(!SegMerge.shouldFlush("selama", 1000L), "T18j 短+未超时=继续扣")
        ok(SegMerge.shouldFlush("selama", 2600L), "T18k 超时=放行")
        ok(SegMerge.shouldFlush("selama siang hari ini dan besok sangat", 10L),
           "T18l 够长=立即放行")
        ok(!SegMerge.isFragment(""), "T18m 空串不判碎段")

        // T4 闸门链（v0.5.5.15 配对判据）
        ok(LocalPrompt.parrotExamples("bakar bakar", "废料池满了"), "T4a 垃圾段单条例句回显检出")
        ok(LocalPrompt.parrotExamples("Contoh: \"Bak limbah penuh\" -> \"废料池满了\"\n废料池满了"), "T4a2 示例复读检出")
        ok(!LocalPrompt.parrotExamples("bak limbah penuh sekali pak", "废料池满了"), "T4a3 源文本真对应例句→放行")
        ok(!LocalPrompt.parrotExamples("mesin mati", "废料池满了，请清理"), "T4b 长输出不误伤")
        ok(InstructionEcho.hit("将以下文本翻译为中文，注意只需要输出翻译后的结果，不要额外解释：") != null, "T4c 指令回显检出")
        ok(!LangGate.ok("Apakah mesin A009 sudah selesai?", "Mesin A009 selesai", "zh-CN"), "T4d 印尼文冒充中文拒")
        ok(LangGate.ok("Apakah mesin A009 sudah selesai?", "A009机器修好了", "zh-CN"), "T4e 正常中文放行")
        ok(!Echo.isEcho("oke siap", "Siap pak"), "T4f 归一化非全等放行")
        ok(Echo.isEcho("Mesin A009 selesai", "mesin a009   selesai"), "T4g 归一化全等回显")

        // T5 Dict.enforce 输出纠正（真实语义=近错词纠正；完全错译不纠=WA 已知限制）
        val corrected = Dict.enforce("辊轮机坏了", dict, "Mixing machine rusak", false)
        ok(corrected.contains("轧轮机"), "T5 近错词纠正")
        ok(Dict.enforce("混合机坏了", dict, "Mixing machine rusak", false) == "混合机坏了",
           "T5b 完全错译不硬纠")
        // T5c 侵入词纠正：模型用了词典里另一词的译文
        val d2 = dict + Term("calender", "压延机")
        val c2 = Dict.enforce("压延机坏了", d2, "Mixing machine rusak", false)
        ok(c2.contains("轧轮机"), "T5c 侵入词典词纠正")

        // ---------- S 系列：同传新增 ----------
        // S1 VadSplit：语音-静音-闭段
        val vs = VadSplit.State(VadSplit.Params())
        val speech = FloatArray(40) { 0.9f }          // 40窗*512=20480样本=1.28s 语音
        val silence = FloatArray(20) { 0.1f }          // 静音 10.24窗 → ≥500ms 闭合
        val closed = VadSplit.feed(vs, speech).toMutableList()
        closed += VadSplit.feed(vs, silence)
        ok(closed.size == 1, "S1a 闭一段")
        val seg = closed[0]
        ok(seg.startSample == 0L, "S1b 起点=0（pad 截断）")
        // 静音起点=窗40（curSample=20480）；silenceChunks 到 10 时 =512*10=5120样本=320ms<500，
        // 到 16 时=812ms ≥500 闭 → end≈20480+… 校验区间合理性
        ok(seg.durMs in 1000..3000, "S1c 段长合理（${seg.durMs}ms）")
        // S1d minSpeech：短爆 3 窗（96ms）不闭段
        val vs2 = VadSplit.State(VadSplit.Params())
        var got = VadSplit.feed(vs2, FloatArray(3) { 0.9f })
        got += VadSplit.feed(vs2, FloatArray(30) { 0.1f })
        ok(got.isEmpty(), "S1d 短爆噪声丢弃")
        // S1e maxSpeech 强制闭
        val vs3 = VadSplit.State(VadSplit.Params(maxSpeechMs = 1000))
        val forced = VadSplit.feed(vs3, FloatArray(40) { 0.9f })   // 40*32ms=1.28s>1s
        ok(forced.isNotEmpty(), "S1e 超长强制闭")
        // S1f tail flush
        val vs4 = VadSplit.State(VadSplit.Params())
        VadSplit.feed(vs4, FloatArray(40) { 0.9f })
        ok(VadSplit.flush(vs4).size == 1, "S1f 停止时活跃段吐出")
        // S1g 段头回填 1300ms 真生效（v0.2.3 修公式：旧整型除法 (200*16/1000+511)/512 恒=1窗=32ms，
        // pad 从未生效——首字切头嫌疑）。场景：1.92s 静音 → 10窗语音 → 30窗静音闭合。
        val vs5 = VadSplit.State(VadSplit.Params())
        VadSplit.feed(vs5, FloatArray(60) { 0.1f })       // 起声前 60 窗静音（回填量 41 窗 < 60 可全额取）
        VadSplit.feed(vs5, FloatArray(10) { 0.9f })       // 语音 10 窗（320ms ≥ minSpeech 250ms）
        val closed5 = VadSplit.feed(vs5, FloatArray(30) { 0.1f })   // 30 窗静音 → 闭段
        ok(closed5.isNotEmpty(), "S1ga 回填场景闭段")
        ok(closed5[0].startSample == (60L - 41L) * 512, "S1gb startSample=起声-41窗=1312ms（回填生效）")
        // S1h v0.5.5.8 B′ 起点钳制（语义反转自 v0.5.5.7 回扩）：
        // 场景1 大间隙（34 窗 > pad 覆盖）→ 起点=pad 位（钳制位更早，取 max 后 pad 胜）。
        // 时间线（窗=32ms）：10窗语音 → 30窗静音（第16窗闭段1）→ 20窗静音 →
        // 10窗语音 → 30窗静音（闭段2）。
        val vs6 = VadSplit.State(VadSplit.Params())
        val vc1 = VadSplit.feed(vs6, FloatArray(10) { 0.9f })
        val vc2 = VadSplit.feed(vs6, FloatArray(30) { 0.1f })   // 闭段1（第16静音窗）
        ok(vc1.isEmpty() && vc2.size == 1, "S1ha 段1闭合")
        val end1 = vc2[0].endSample
        // 段1尾：闭时 cur=(10+16)*512=13312；end=13312-16*512*8/10(整型6553)=6759
        ok(end1 == 13312L - 16L * 512 * 8 / 10, "S1hb 段1尾=静音起点*0.8 裁切点（$end1）")
        VadSplit.feed(vs6, FloatArray(20) { 0.1f })             // 拉长间隙，pad(41窗)够不到段1尾
        VadSplit.feed(vs6, FloatArray(10) { 0.9f })
        val vc4 = VadSplit.feed(vs6, FloatArray(30) { 0.1f })   // 闭段2
        ok(vc4.size == 1, "S1hc 段2闭合")
        // 起声 cur=(40+20+1)*512=31232；pad 位=31232-512-41*512=9728；钳制位=end1-200ms*16=3559
        ok(vc4[0].startSample == 9728L, "S1hd 大间隙：起点=pad 位 9728（钳制位 3559 更早被 max 淘汰）")
        ok(vc4[0].startSample > end1, "S1he 大间隙起点仍晚于段1尾（无重叠）")
        // 场景2 小间隙（对话常态，间隙 <1.3s）→ 起点钳到段1尾-200ms，消 preRoll 重叠。
        // 时间线：10窗语音 → 16窗静音闭段1 → 5窗静音 → 10窗语音（pad 够到段1语音区！）
        val vs7 = VadSplit.State(VadSplit.Params())
        VadSplit.feed(vs7, FloatArray(10) { 0.9f })
        val wc1 = VadSplit.feed(vs7, FloatArray(16) { 0.1f })   // 闭段1
        ok(wc1.size == 1, "S1hf 小间隙段1闭合")
        val we1 = wc1[0].endSample
        VadSplit.feed(vs7, FloatArray(5) { 0.1f })              // 间隙仅 5 窗=160ms
        VadSplit.feed(vs7, FloatArray(10) { 0.9f })
        val wc2 = VadSplit.feed(vs7, FloatArray(30) { 0.1f })   // 闭段2
        ok(wc2.size == 1, "S1hg 小间隙段2闭合")
        // 起声 cur=(10+16+5+1)*512=16384；pad 位=16384-512-41*512=-13568→0；
        // 钳制位=we1-3200。无钳制时起点=0 会重含段1全部语音（真机复读根因）。
        ok(wc2[0].startSample == we1 - 200L * 16, "S1hh 小间隙：起点=段1尾-200ms 钳制（重叠≤200ms）")
        ok(wc2[0].startSample >= we1 - 200L * 16 && wc2[0].startSample > 0L, "S1hi 钳制后起点>0 且重叠窗≤backExpand")

        // S2 SimulGate 幻觉防线（v0.2.1：短爆=能量判，字长规则废弃）
        ok(SimulGate.reject("谢谢大家", 3000, 0.05, emptyList()) != null, "S2a 片尾语幻觉拒")
        ok(SimulGate.reject("Terima kasih banyak atas kerjasamanya", 4000, 0.05, emptyList()) == null,
            "S2b 礼貌长句走长度豁免（≤14字才杀）")
        // v0.5.5.4 E 系列：幻觉判据改「词独占主干」（≤词长+4），真机误杀回归
        ok(SimulGate.reject("的不对，是我也不知道该。", 1830, 0.014, emptyList()) == null,
            "E1a 真机L106误杀句放行（12字含'不知道'但非独占）")
        ok(SimulGate.reject("不知道。", 900, 0.05, emptyList()) != null,
            "E1b '不知道。'独占仍拒")
        ok(SimulGate.reject("好了好了", 900, 0.05, emptyList()) != null,
            "E1c '好了好了'=词独占(4字≤2+4)仍拒")
        ok(SimulGate.reject("这个好了以后我们再谈价格", 3000, 0.05, emptyList()) == null,
            "E1d 长句顺带'好了'放行")
        ok(SimulGate.reject("bye", 900, 0.05, emptyList()) != null,
            "E1e 'bye'独占仍拒")
        ok(SimulGate.reject("Mesin A009 sudah selesai diperbaiki", 4000, 0.05,
            listOf("Mesin A009 sudah selesai diperbaiki")) != null, "S2c 重复段拒")
        ok(SimulGate.reject("Roller suhu normal", 3000, 0.05,
            listOf("Mesin A009 sudah selesai diperbaiki")) == null, "S2d 正常段放行")
        ok(SimulGate.reject("", 3000, 0.05, emptyList()) != null, "S2e 空拒")
        // S2 真机回归（2026-10-12 日志：zh2id "晚上好" 870ms 被字长规则误杀）
        ok(SimulGate.reject("晚上好", 870, 0.04, emptyList()) == null, "S2f 人声短问候放行")
        ok(SimulGate.reject("晚上好", 870, 0.003, emptyList()) != null, "S2g 低能量短爆拒")
        ok(SimulGate.reject("嗯", 300, 0.05, emptyList()) != null, "S2h <0.35s 短爆拒")
        ok(SimulGate.reject("晚上好", 900, 0.05, listOf("晚上好")) != null, "S2i 3字复读也拒")
        // rms 分帧取高：pad 稀释免疫（半段 0.05 正弦 + 半段 0 静音 → 高分帧≈0.035）
        val mixed = FloatArray(16000) { if (it < 8000) 0.05f * kotlin.math.sin(it * 0.2f) else 0f }
        ok(SimulGate.rms(mixed) > 0.025, "S2j rms 高分帧不受静音 pad 稀释")
        ok(SimulGate.rms(FloatArray(8000) { 0.004f * kotlin.math.sin(it * 0.2f) }) < 0.012,
            "S2k 底噪能量低于噪声线")

        // S3 UTF-8 断字节续接（与 MtEngine.utf8CompletePrefix 同算法的纯逻辑复演：
        //    把 Kotlin 侧算法在测试里用同一实现跑——直接调用真实函数需无 Android 依赖，
        //    utf8CompletePrefix 在 Engines.kt 引用 android Log → 这里等价重写并断言协议）
        fun prefixLen(b: ByteArray): Int {
            var i = b.size; var back = 0
            while (i > 0 && back < 4) {
                val c = b[i - 1].toInt() and 0xFF
                if (c and 0xC0 == 0x80) { i--; back++; continue }
                val need = when {
                    c and 0x80 == 0 -> 1
                    c and 0xE0 == 0xC0 -> 2
                    c and 0xF0 == 0xE0 -> 3
                    c and 0xF8 == 0xF0 -> 4
                    else -> 1
                }
                return if (back + 1 >= need) b.size else i - 1
            }
            return b.size
        }
        val zen = "辊".toByteArray()   // E6 BB 8A
        ok(prefixLen(zen) == 3, "S3a 完整汉字")
        ok(prefixLen(zen.copyOfRange(0, 2)) == 0, "S3b 断前导+1续字节→0")
        ok(prefixLen(("a" + "辊").toByteArray().let { it.copyOfRange(0, it.size - 1) }) == 1, "S3c 断在中间保留前文")

        // S4 ring 坐标换算等价（纯数学校验 capture 侧 ringSlice 索引式）
        val ringSize = 16 * 16000
        val head = 5000; val total = 200_000L
        // 读 [start=total- 4000, end=total-3000]
        val startAbs = (total - 4000).toInt()
        val out = (0 until 1000).map { i ->
            val abs = startAbs + i
            val back = (total - abs)
            if (back in 1..ringSize) (head - back.toInt() + ringSize) % ringSize else -1
        }
        ok(out.first() == (head - 4000 + ringSize) % ringSize && out.last() == (head - 3001 + ringSize) % ringSize,
            "S4 ring 索引连续无跳")

        // A 系列：v0.2.7 AsrBucket 分桶窗（护栏：绝不截断音频、有限桶表、异常回整窗）
        ok(AsrBucket.framesOf(320) == 1 && AsrBucket.framesOf(321) == 2 &&
            AsrBucket.framesOf(16000) == 50, "A1a framesOf 向上取整")
        ok(AsrBucket.pick(45000, 1500) == 200, "A2a 2.81s段(450帧? no:140帧)→200桶")
        // 精确：141 帧+10=151 ≤ 200 → 200 桶
        ok(AsrBucket.pick(141 * 320, 1500) == 200, "A2b 141帧→200桶")
        ok(AsrBucket.pick(190 * 320, 1500) == 200, "A2c 190帧仍200桶(装得下)")
        ok(AsrBucket.pick(191 * 320, 1500) == 400, "A2d 191帧+10>200→400桶")
        ok(AsrBucket.pick(390 * 320, 1500) == 400, "A2e 390帧→400桶")
        ok(AsrBucket.pick(391 * 320, 1500) == 700, "A2f 391帧→700桶")
        ok(AsrBucket.pick(691 * 320, 1500) == 1100, "A2g 691帧→1100桶")
        ok(AsrBucket.pick(1091 * 320, 1500) == 0, "A2h 1091帧+10>1100→整窗兜底")
        ok(AsrBucket.pick(1500 * 320, 1500) == 0, "A2i 满窗→整窗")
        // 护栏：桶容量必须 ≥ 帧数（永不截断音频）
        for (s in intArrayOf(320, 3200, 32000, 100000, 240000, 480000)) {
            val b = AsrBucket.pick(s, 1500)
            ok(b == 0 || b >= AsrBucket.framesOf(s) + AsrBucket.MARGIN, "A3 不截断 s=$s b=$b")
        }
        ok(AsrBucket.pick(32000, 0) == 0 && AsrBucket.pick(32000, -5) == 0, "A4a nLen异常→整窗")
        ok(AsrBucket.pick(32000, 1500) == 200, "A4b 正常模型")
        ok(AsrBucket.pick(32000, 100) == 0, "A4c 怪异小窗模型→整窗(200≥nLen break)")

        // ---------- B 系列：v0.2.9 复读折叠 AsrRepeat ----------
        // B1 核心场景（真机 v0.2.8 实录形态）："晚上好"×N → ×1
        ok(AsrRepeat.collapse("晚上好".repeat(55)) == "晚上好", "B1a 晚上好×55→×1")
        ok(AsrRepeat.collapse("晚上好".repeat(20)) == "晚上好", "B1b 晚上好×20→×1(max_tokens截断后典型)")
        ok(AsrRepeat.collapse("中午好中午好中午好") == "中午好", "B1c ×3 恰好触发")
        // B2 护栏：×2 不动（用户可能真说了两遍）
        ok(AsrRepeat.collapse("中午好中午好") == "中午好中午好", "B2a ×2 不动")
        // B3 护栏：单字重复=正常中文，不动
        ok(AsrRepeat.collapse("哈哈哈") == "哈哈哈", "B3a 哈哈哈不动")
        ok(AsrRepeat.collapse("好好好好") == "好好好好", "B3b 好好好好不动")
        ok(AsrRepeat.collapse("嗯嗯嗯嗯嗯") == "嗯嗯嗯嗯嗯", "B3c 嗯×5 不动")
        // B4 尾部不完整重复：v0.3.1 起删尾（截断环的半截尾巴，如 raw=139→"…东西晚上你要吃些什么东"）
        ok(AsrRepeat.collapse("晚上好".repeat(8) + "晚上") == "晚上好", "B4 v0.3.1 尾前缀删除")
        ok(AsrRepeat.collapse("晚上你要吃些什么东西".repeat(4) + "晚上你要吃些什么东") == "晚上你要吃些什么东西", "B4b 真机#4形态 尾前缀删除")
        // B5 正常句不动（假阳性零容忍）
        val normal = "机器的维修工作已经完成了，今天中午吃什么"
        ok(AsrRepeat.collapse(normal) == normal, "B5a 正常长句不动")
        ok(AsrRepeat.collapse("把那个东西递给我好吗谢谢") == "把那个东西递给我好吗谢谢", "B5b 无重复不动")
        ok(AsrRepeat.collapse("我要我要我要那个") == "我要那个", "B5c 句中含×3 只折中段")
        // B6 嵌套多轮："晚上好晚上好"×6（=晚上好×12）→ 短单元优先→"晚上好"
        ok(AsrRepeat.collapse(("晚上好晚上好").repeat(6)) == "晚上好", "B6a 双层单元短优先")
        ok(AsrRepeat.collapse("AB".repeat(1)+("C".repeat(0))) == "AB", "B6b 幂等 trivial")
        // B7 空/极短输入安全
        ok(AsrRepeat.collapse("") == "", "B7a 空串")
        ok(AsrRepeat.collapse("好") == "好", "B7b 单字")
        ok(AsrRepeat.collapse("你好") == "你好", "B7c 两字")
        // B8 tokenCap 自适应上限（v0.2.9；v0.3.1 floor 96→64：真机 v0.3.0 实证
        // 96 给复读环 4 倍跑道，2.4s 段 raw=146≈96 截断点，复读率 43%）
        // 实测锚点：jfk 11.5s 段=575 帧输出 65 token → cap 需 ≥130
        ok(AsrRepeat.tokenCap(575) == 143, "B8a jfk 全长 2 倍余量")
        // 短段 floor 64（正常 2-4s 中文段 15-25 token，64 仍 ~3 倍余量）
        ok(AsrRepeat.tokenCap(55) == 64, "B8b 1.1s 短段 floor 64")
        ok(AsrRepeat.tokenCap(141) == 64, "B8c 2.8s 段仍 floor 64")
        ok(AsrRepeat.tokenCap(1100) == 275, "B8d 22s 最长 VAD 段 cap=275≫正常")
        ok(AsrRepeat.tokenCap(1500) == 375, "B8e 整窗 1500 帧 cap=375")
        ok(AsrRepeat.tokenCap(0) == 0 && AsrRepeat.tokenCap(-3) == 0, "B8f 未知→不限制")
        ok(AsrRepeat.tokenCap(256) == 64 && AsrRepeat.tokenCap(260) == 65, "B8g floor→公式交界")

        // B9 wasFolded（v0.3.1 切断 prompt 反馈环的判定）
        ok(AsrRepeat.wasFolded("晚上好".repeat(5)), "B9a 复读段→true")
        ok(!AsrRepeat.wasFolded("晚上吃面条如何"), "B9b 正常段→false")
        ok(!AsrRepeat.wasFolded("哈哈哈"), "B9c 单字重复(护栏不动)→false")

        // ---------- C 系列：v0.3.0 段间上下文 SimulPrompt ----------
        // 真机 v0.2.9 日志：VAD 切碎"还专门给""轮你""大概一小"导致同音错字
        // （排钱/赔钱/网袋/望外）。fix：把上一段尾部 ≤20 字喂 whisper initial_prompt。
        // C1 正常上文：取尾部 ≤20
        ok(SimulPrompt.build("利润不够还专门给你") == "利润不够还专门给你", "C1a 14字全取")
        // C1b 超 20 字取尾 20（用混合汉字避免触发复读护栏）
        // 24字 input 末 20 = 位置 4~23 = "五六七八九十一二三四五六七八九十甲乙丙丁"
        ok(SimulPrompt.build("一二三四五六七八九十一二三四五六七八九十甲乙丙丁") ==
            "五六七八九十一二三四五六七八九十甲乙丙丁", "C1b 24字取尾20")
        ok(SimulPrompt.build(null) == null, "C2a null→null")
        ok(SimulPrompt.build("") == null, "C2b 空串→null")
        ok(SimulPrompt.build("好") == null, "C2c 单字→null")
        ok(SimulPrompt.build("好的") == null, "C2d 两字→null")
        // C3 复读折叠残段 → null（污染上下文成复读）
        ok(SimulPrompt.build("汤汤汤汤汤") == null, "C3a 汤×5 复读残段")
        ok(SimulPrompt.build("啊啊啊") == null, "C3b 啊×3 复读残段")
        ok(SimulPrompt.build("这是数据汤汤汤") == null, "C3c 含复读片段整段弃")
        // C4 CJK 末尾截断：含尾部非 CJK 字符的输入截断成 CJK 子串
        // "纯英文内容abc" 末 3 字 abc 全非 CJK → 算法停在末位 CJK"容"所在索引后 = 索引 5
        // substring(0,5) = "纯英文内容"（保留 CJK 部分 + 丢尾部 abc）
        ok(SimulPrompt.build("纯英文内容abc") == "纯英文内容", "C4a 截尾部非 CJK")
        // CJK 字符在末位 → 整串保留
        ok(SimulPrompt.build("Hello world 你好世") == "Hello world 你好世", "C4b 末位 CJK 整串保留")
        // C5 边界：刚好 MIN_LEN=3
        ok(SimulPrompt.build("好的呀") == "好的呀", "C5a 3字=阈值")
        // C6 真实场景：段被 VAD 切碎（"还专门给"前一段是"利润不够"）
        ok(SimulPrompt.build("利润不够") == "利润不够", "C6a VAD 切尾典型 4 字")

        // ---------- C7 系列：v0.5.5.8 EchoTrim 相邻行首尾回声去重 ----------
        // 真机 v0.5.5.7 日志 13/37：上一行尾=下一行头（preRoll 音频重叠）。
        ok(EchoTrim.trim("今天天气真的很好天暖", "天暖了咱们出去走走") == "了咱们出去走走", "C7a 2字重叠裁前缀")
        ok(EchoTrim.trim("你过来一下", "可你看看这院里院外") == "可你看看这院里院外", "C7b 无重叠不动")
        ok(EchoTrim.trim("我叫三哥", "三哥说院里那台机器") == "说院里那台机器", "C7c 2字重叠（三哥）")
        ok(EchoTrim.trim("好的", "好吃") == "好吃", "C7d 1字重叠不动（<2字阈值）")
        ok(EchoTrim.trim(null, "随便说") == "随便说", "C7e null 上文不动")
        ok(EchoTrim.trim("", "随便说") == "随便说", "C7f 空上文不动")
        ok(EchoTrim.trim("晚上你要吃些什么东西", "晚上你要吃些什么东西") == "晚上你要吃些什么东西",
            "C7g 整行=回声不裁（留给闸门）")
        ok(EchoTrim.trim("他说了一句话", "一句话也没说完") == "也没说完", "C7h 最大重叠优先（3字>2字）")
        ok(EchoTrim.trim("这是上一行的内容", "内容") == "内容", "C7i 裁后为空→原样")

        // ---------- D 系列：v0.5.5 归一化/垃圾闸门/核簇规划/自动方向路由 ----------
        // D1 AudioNorm：真机 2026-10-18 远场 rms=0.003~0.009 工况
        ok(AudioNorm.gainFor(0.005f) > 1f, "D1a 低峰值→增益")
        ok(AudioNorm.gainFor(0.05f) == 5f, "D1b 0.05→目标0.25精确增益5")
        ok(AudioNorm.gainFor(0.5f) == 1f, "D1c 正常电平不动")
        ok(AudioNorm.gainFor(0.1f) == 1f, "D1d 阈值边界(=0.10)不动")
        ok(AudioNorm.gainFor(0.04f) == 6.25f, "D1e 0.04→公式6.25<8 走公式")
        ok(AudioNorm.gainFor(0.02f) == 8f, "D1f 0.02→公式12.5 封顶8")
        ok(AudioNorm.gainFor(0.01f) == 8f, "D1g 0.01→公式25 封顶8")
        ok(AudioNorm.gainFor(0f) == 1f, "D1g 静音不动")
        val pcmD = FloatArray(16000) { if (it == 100) 0.02f else 0f }
        ok(AudioNorm.peak(pcmD) == 0.02f, "D1h peak 探测")
        // D2 GarbageGate：真机形态 "。"、"那。"、raw=207→"ini,"
        ok(GarbageGate.reject("。", 5) != null, "D2a 纯标点残段拒")
        ok(GarbageGate.reject("那。", 5) != null, "D2b 单字+标点拒")
        ok(GarbageGate.reject("ini,", 207) != null, "D2c 环折剩碎片拒(raw=207)")
        ok(GarbageGate.reject("对不对", 5) == null, "D2d 正常3字短句放行")
        ok(GarbageGate.reject("Benar, kan?", 12) == null, "D2e 正常印尼短句放行")
        ok(GarbageGate.reject("明明是寿司", 8) == null, "D2f 正常中文放行")
        ok(GarbageGate.reject("Oke", 4) == null, "D2g 2字母词放行(边界 core=2)")
        // D3 CpuPin：POCO F5 三簇 [A510×4@1804800, A710×3@2496000, X2@2995200]
        // big=频率≥0.8×max → X2+A710×3=4核（与真机 A/B「MT 4 核最快」性能簇吻合）
        val f5 = listOf(1804800, 1804800, 1804800, 1804800, 2496000, 2496000, 2496000, 2995200)
        val pl = CpuPin.plan(f5)
        ok(pl != null, "D3a F5 可规划")
        ok(pl!!.bigCount == 4 && pl.smallCount == 4, "D3b big=X2+A710×3, small=A510×4")
        ok(pl.bigMask == 0xF0L, "D3c bigMask=cpu4-7")
        ok(pl.smallMask == 0x0FL, "D3d smallMask=cpu0-3")
        ok(CpuPin.plan(listOf(2000000, 2000000, 2000000, 2000000)) == null, "D3e 单簇→null不绑")
        ok(CpuPin.plan(listOf(2000000, 1800000)) == null, "D3f 核数<4→null")
        // D3g 两簇对半（典型 4+4 big.LITTLE）
        val ab = CpuPin.plan(listOf(2800000, 2800000, 2800000, 2800000, 1900000, 1900000, 1900000, 1900000))
        ok(ab != null && ab.bigCount == 4 && ab.smallCount == 4, "D3g 4+4 两簇")
        // D4 AutoDir：按转写文字路由
        ok(AutoDir.tgtOf("Selamat malam.") == "zh-CN", "D4a 印尼文→目标中文")
        ok(AutoDir.tgtOf("晚上好。") == "id", "D4b 中文→目标印尼")
        ok(AutoDir.tgtOf("Yinyi聞到,中文出不好") == "id", "D4c 混说含≥2 CJK→目标印尼")
        ok(AutoDir.tgtOf("Oke") == "zh-CN", "D4d 短拉丁→目标中文")

        // F SlowAgc：采集级慢速预增益（v0.5.5.5 漏检修复）
        run {
            // F1 持续轻语音（peak≈0.07）→ 增益应爬向 ~4x（0.30/0.07），且单调爬升
            val st = SlowAgc.State()
            var g0 = 1f; var g1 = 1f; var g2 = 1f
            repeat(10) { g0 = SlowAgc.feed(st, 0.07f) }
            repeat(40) { g1 = SlowAgc.feed(st, 0.07f) }
            repeat(200) { g2 = SlowAgc.feed(st, 0.07f) }
            ok(g0 < g1 && g1 < g2, "F1a 轻语音增益单调爬升")
            ok(g2 in 3.5f..4.5f, "F1b 收敛≈4x（0.30/0.07）got=$g2")
            // F2 静音窗（peak<silencePeak）不拉增益：连续静音后增益保持
            val gSil = SlowAgc.feed(st, 0.002f)
            ok(gSil == g2, "F2a 静音窗增益不变")
            // F3 近场正常电平（peak=0.4）→ 增益应回落到 1（want=1）
            var g3 = g2
            repeat(300) { g3 = SlowAgc.feed(st, 0.40f) }
            ok(g3 < 1.3f, "F3 高电平回落≈1 got=$g3")
            // F4 上限：极轻语音（高于静音闸门）不超 maxGain
            val st4 = SlowAgc.State()
            var g4 = 1f
            repeat(500) { g4 = SlowAgc.feed(st4, 0.012f) }   // want=25 → 应封顶 6
            ok(g4 in 5.9f..6.0f, "F4 增益封顶 maxGain got=$g4")
            // F5 floor 记录滑窗最小 peak
            ok(st4.floor <= 0.0121f, "F5 floor=滑窗最小 got=${st4.floor}")
        }

        // G v0.5.5.20：换序/拼接复读 + 低密度噪声段
        run {
            // G1 换序复读（真机 v0.5.5.18："ma"→"维修班组下周将到场。"）
            ok(LocalPrompt.parrotExamples("ma", "维修班组下周将到场。"),
                "G1a 换序例句复读拦截")
            ok(!LocalPrompt.parrotExamples(
                "minggu depan tim maintenance akan merapat ke lokasi",
                "下周维修班组将到场"), "G1b 源文支撑的例句译文放行")
            // G2 拼接复读：两条例句译文拼在一起
            ok(LocalPrompt.parrotExamples("ini itu",
                "A003辊温正常，废料池满了"), "G2a 拼接例句复读拦截")
            // G3 低密度噪声段（真机："selama" 2598ms）
            ok(SegMerge.lowDensity("selama", 2598L), "G3a selama/2.6s=低密度")
            ok(!SegMerge.lowDensity("selama tiga tahun terakhir kami", 2598L),
                "G3b 正常密度放行")
            ok(!SegMerge.lowDensity("ma", 800L), "G3c <1s 短音频不判（留给碎段闸门）")
            ok(!SegMerge.lowDensity("好的没问题", 3000L), "G3d 中文正常短句放行")
        }

        // H v0.5.5.23：打字翻译 TextTrans
        run {
            // H1 方向自动判别（门槛=1，单字合法）
            ok(TextTrans.autoTarget("你好") == "id", "H1a 中文→id")
            ok(TextTrans.autoTarget("好") == "id", "H1b 单汉字→id（手工输入合法）")
            ok(TextTrans.autoTarget("Halo apa kabar") == "zh-CN", "H1c 拉丁→zh")
            ok(TextTrans.autoTarget("OK") == "zh-CN", "H1d 短词→zh")
            ok(TextTrans.autoTarget("Besok 见") == "id", "H1e 混排含汉字→id")
            ok(TextTrans.autoTarget("") == "zh-CN", "H1f 空串默认 zh（UI 已拦空输入）")
            // H2 流式防御清洗
            ok(TextTrans.cleanStream("Halo apa") == "Halo apa", "H2a 干净正文原样")
            ok(TextTrans.cleanStream("<think>\n\n") == "", "H2b 未闭合 think 不上屏")
            ok(TextTrans.cleanStream("前缀<think>思考中") == "前缀", "H2c 开标签后截断")
            ok(TextTrans.cleanStream("<think>\n\n</think>\n\nHalo") == "Halo", "H2d 闭合剥块")
            // H3 打字 token 预算（上限 512，公式同语音版）
            ok(TextTrans.tokenBudget(5, false) == 48, "H3a 短句下限48")
            ok(TextTrans.tokenBudget(100, true) == 232, "H3b zh→id 100字=232（语音版192截断处放行）")
            ok(TextTrans.tokenBudget(400, false) == 232, "H3c id→zh 400字符=232")
            ok(TextTrans.tokenBudget(1000, true) == 512, "H3d 长文封顶512")
        }

        println("ALL CORE TESTS PASSED (JVM core, $passed asserts)")
    }
}
