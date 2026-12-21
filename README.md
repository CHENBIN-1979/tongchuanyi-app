# 同传译 (tongchuanyi) — 离线同声传译 APK

Android 端侧「语音→文字」同声传译：麦克风采集 → Silero VAD 定段 → Whisper small
转写 → Hy-MT2-1.8B 流式翻译 → 双语字幕（App 内列表 + 悬浮层）+ 历史可复制。
**无 TTS、无云端、完全离线**（模型首次需下载或 sideload）。

## v0.1.0（2026-10-12 首版）

- 语言对：印尼语↔中文（方向会话内手动锁定）
- 引擎：
  - MT = Hy-MT2-1.8B-Q4_K_M（llama.cpp hymt-unified 预编译，真机实测 23.9 t/s，
    KV 前缀复用 few-shot/词典块）——移植 wa-translate local_engine.cpp + **流式回调**
  - ASR = whisper.cpp small-q8_0（vendored 静态编译，VAD 定段整段提交；
    **不用**滑动窗口流式——Android 上被证实 5× 慢/延迟无界，#3567）
  - VAD = whisper.cpp 内置 Silero v5（ggml 加载，单线程流式，512 样本/窗）
- 质量闸门链（同 wa-translate 电池实锤工艺）：SimulGate 幻觉/复读防线 →
  LocalPrompt few-shot+按需词典 → LangGate/parrot/InstructionEcho/Echo →
  拒收→官方采样重试一次 → 仍拒=标注未译出
- 术语词典：设置页编辑（`印尼文 = 中文` 每行一条），默认全量注入（KV 缓存兜底）
- 日志：App 内「导出运行日志」→ Download/tongchuanyi-log-*.txt（真机取证回传通道）
- 延迟预算：VAD 0.5s + ASR(RTF~0.2-0.4) + MT 流式 ≈ **1.5–2.5s 落后讲话人**

## v0.2.1（2026-10-12）— 真机日志驱动修复（闸门误杀 + 无法退出）

**① 闸门重写（治"晚上好"被吞、MT 0 次执行）**：真机日志 4 段闭合全被
`短爆噪声` 规则误杀——旧规则看字长（<1.2s 且 <2 词且 <4 字），zh2id 方向
正常中文问候恰好三条全命中。新规则看**音频能量**：20ms 分帧取最高 30% 帧
均值（静音 pad 稀释免疫），`<350ms` 直接拒、`<1.5s 且能量 <0.012` 判底噪
短爆；复读判据 6 字→3 字。单测 40 断言（新增 S2f–S2k 真机回归 6 条）。

**② 速度取证进导出日志**：`measure: asr audio=…ms rms=… asr=…ms` /
`measure: mt chars=… mt=…ms` 进 LogBuf——上份日志 measure 只在 logcat，
真机瓶颈无法定罪。RTF 数据到手后再决定 ASR 是否降 base 档（暂不换）。

**③ 修「无法完全退出」（三处根因）**：
- MainActivity 不再每次开 App 无条件 `startForegroundService`（通知常驻根因）
- `START_STICKY` → **`START_NOT_STICKY`**（划掉被系统复活根因）
- 会话制生命周期：点「开始」才 ACTION_START→转前台+装载；「停止会话」/
  通知栏「停止」按钮 → 解除前台+卸载引擎+`stopSelf`（通知消失、可真退出）；
  引擎装载失败即 stopSelf 不留幽灵前台；麦克风初始化失败同走完整停止。

回归：核心单测 40 断言全绿（含 S2f–S2k 真机案例）；模拟器 SMOKE-TCY PASS
（MT load 2772ms / stream_eq=true / VAD ok / jfk 逐字对）；生命周期 e2e：
空闲态 0 服务 0 通知 → 开会话转前台+通知 → 停止会话服务/通知归零 →
force-stop 后 32s 无复活。release：19.6MB，md5 `cf0b215a1cb04f1e7018724d58c440eb`。

## v0.2.9（2026-10-14）— 杀死复读环（真机 v0.2.8 日志 + RTranslator 调研互证）

**真机证据**（v0.2.8 日志两段+截图）：whisper 对短音频+底噪陷入 decoder 复读环——
说一遍"晚上好"输出 ×55（165 token/3793ms），330 字喂进 MT 陪翻 19.8 秒，双屏被
"Selamat malam."×30 刷屏（用户截图实录）。10:30 那份"MT完成=2"之谜同步解开：MT
没卡死，正在翻 330 字长文还没轮到后面段。重试链（v0.2.8）关掉后环变长——此前所有
版本环都在，只是被重试风暴掩盖成"×3 复读"。

**外部互证**（用户指定调研 niedev/RTranslator）：3.0 beta 翻译引擎=HY-MT1.5-1.8B
（=我们已用的同系模型）；稳定版印尼语官方明确不支持（Issue #70 开发者原话
"Indonesian is treated like english"）；无用户侧词典功能（内置 Wiktionary/FreeDict
资产）；RTF 与我们持平（官方数据 11s 音频 1.6~2.1s ≈ 我们分桶后水平）。最有意思：
2.1.2 更新日志自认同一 bug（"app kept generating a translation in a loop…
the translation will stop sooner"）——上游共识修法=截断+后处理，与本版一致。
结论：zh→id 场景直接换用 RTranslator 不可行，自研补上同类修复。

**修复双层**（引擎截断 + 出文折叠，whisper.cpp `max_tokens` 原生支持 L7563）：
- `AsrRepeat.tokenCap = max(96, frames/4)`：12.5 token/s 给正常语速（中文 ~2.5、
  英文朗读 jfk 实测 65 token/11.5s）≥2 倍余量，物理撞不到；165-token 环拦在 58%。
  ⚠ 首版拍固定 64 会误伤 22s 长句（100 汉字≈60+token），模拟器冒烟 SMOKE-C 前
  自审拦截改自适应——B8 系列断言锁死锚点。
- `AsrRepeat.collapse`：连续 ≥3 遍短语单元折叠成 1 遍（"晚上好"×20→"晚上好"）。
  护栏：×2 不动（可能真说了两遍）、单字重复不动（"哈哈哈/好好好"是正常中文）、
  尾部不完整重复保留、单元短→长扫描防双层单元漏折、guard=10 防死循环。
- measure 行后新增 `复读折叠 raw=N→M` 取证行，真机日志直接可见每段折了多少。

**回归证据**：83 断言全绿（61 原有 + B 系列 22）；debug+release BUILD SUCCESSFUL；
SMOKE-TCY PASS（S-C jfk 全文转录不受 tokenCap 截断=误伤护栏实证；S-E 6.6× 分桶
提速维持）；停止竞态 17 项全绿。

## v0.2.8（2026-10-13）— 杀死 whisper 温度重试风暴（真机 v0.2.7 日志定罪）

**真机证据**（v0.2.7 日志 7 段）：分桶生效——前 3 段安静音频 bucket=200/400，ASR
289/317/509ms（v0.2.6 恒 2400ms，**提速 5~8×**）。后 4 段偏吵（rms 0.06→0.13 爬升）
同样落 bucket=200 却 8652~18445ms，且源文全是复读（"你吃了吗×3""要吃什么×2"）：
decoder 复读→质量闸门（entropy/logprob）不达标→默认 `temperature_inc=0.2` 触发
0.0→0.2→…→1.0 六轮全量重试，**10~18 秒后输出的还是同一句复读**——重试零收益纯
烧时间。回看 v0.2.5 真机翻车的 8908ms 与本次 8652ms 同数量级：当时归因"图形状
重建"不完整，真凶主犯就是这个重试链（安静日整窗没炸=没触发复读）。

**修复**：`fp->temperature_inc = 0.0f` 一行（whisper.cpp 源码 L7042：inc≤0 →
temperatures 只含 [0.0] 单档，结构性关闭重试链）。同传取舍：立刻出不完美的字 >
10 秒后同样不完美的字。复读残留属文案层问题（源文重复由 MT 照实翻译），不在
引擎层等。

**预期**：安静段维持 0.3~0.9s；吵闹复读段 8.6~18.4s → <1s（单次解码）；asr_q
不再堆积。真机以 measure 行 `asr=` + 源文是否复读取证。

## v0.2.7（2026-10-13）— ASR 分桶窗（v0.2.5 翻车方案的正确打开方式）

**目标**：用户真机 v0.2.6 日志定罪最后瓶颈=ASR 固定 1500 整窗恒 2.5s（音频 2s 或 4s
都跑满 30s mel 窗，encoder 白算 3/4）。v0.2.5 连续变长窗在真机翻车（每段新图形状→
ggml 重建+温度重试风暴 8908ms），本版护栏重做。

**AsrBucket（PureSim，A 系列 19 断言）**：桶表 {200, 400, 700, 1100}，取"容量 ≥
帧数+10 余"的最小桶；装不下→0=整窗兜底。护栏两条：①全机图形状最多 4 种（重建可
预期）；②桶永远向上取整——绝不截断音频（v0.2.5 下限 64 帧切尾→重试风暴的根因）。
对话段（pad 头 1.3s+说 2~4.4s≈165~285 帧）落 200/400 桶，encoder 卷积量=整窗
13%~27%。

**冒烟抓到并修掉的两个 bug**：
- `whisper_n_len(ctx)` 在首次 whisper_full 前解引用未创建的 ctx->state（实测
  windowFrames=0，分桶被静默禁用，且埋首段 SIGSEGV 雷）→ 改用模型参数
  `whisper_model_n_audio_ctx`（=1500 恒定，不依赖 state）。
- S-E A/B 逐字相等断言过严：整窗自身重跑都会抖逗号（greedy 解码不稳定），
  改为词内容相等+计时门槛（≤85%）。

**模拟器 S-E A/B 实测（x86_64 纯 CPU，同 5s 切片，预热两轮）**：整窗 380.4s vs
400 桶 57.9s = **6.6× 提速**，词内容逐字一致（唯一差一个逗号）。真机预期同样
比例受益（短句 ASR 2.4s → ~1.0s 量级），以 measure 行 bucket= 取证。

**回归证据**：61 断言全绿（原 42+A19）；debug+release BUILD SUCCESSFUL；
SMOKE-TCY PASS（含 S-E）；停止竞态 17 项全绿。measure 行新增 `bucket=` 字段，
真机日志直接可见每段落桶。

## v0.2.6（2026-10-13）— 修「点停止→app 被杀」ANR + 变长 encoder 回退（真机双反馈驱动）

**根因1（自动退出）**：stopSession 的 join（最坏 3×13.5s）跑在主线程。v0.2.4 时代 ASR
恒 2.4s join 秒回没炸；v0.2.5 ASR 9s+/卡死 20s+ 不返回 → 主线程超 5s 无响应 →
ANR → 系统强杀 =「点击停止会话软件自动退出」（14:34 日志实证：3 段闭合 0 段完成）。
**根因2（v0.2.5 反而更慢）**：同一句「中午好」2.15s 音频，v0.2.4 固定 1500 窗 2354ms
vs v0.2.5 动态 ~115 窗 **8908ms**；模拟器长音频 4.1× 提速在真机短句不成立——
手机端每段一个新图形状，ggml 反复重建/重试风暴，净亏。

**修复**：
- ① stopSession 只置标志+interrupt（瞬时），join/vad-free/stopSelf 全挪
  tcy-cleanup 后台线程；会话代际 sessionGen 防旧 worker 污染新会话；
  队列每会话新建；MT 流式回调改 per-call 传参（旧 cleanup 不清全局 listener）。
- ② 引擎装载（真机 1.5–3.2s）也挪 tcy-boot 后台线程——顺手拆掉「点开始也会 ANR」
  的第二颗雷；装载中点停止=置 bootCancelled，装载完直接收尾；按钮三态
  「开始同传/停止会话/停止中」。
- ③ vad 释放：join 采集线程成功才 free（宁泄漏不野指针）；Vad.free() 加 CAS 幂等
  防 cleanup/onDestroy 双释放堆损坏。
- ④ 采集 read 连续 200 次非正值=麦克风不可用，自停会话（防无音频设备忙等拖垮 CPU）。
- ⑤ whisper_engine.cpp `fp->audio_ctx = 0`（回退 v0.2.5 变长窗，恢复 v0.2.4 基线：
  短句 ASR ~2.4s）。分桶窗（有限几种图形状）是 v0.2.7 再战方案。

**回归证据**：42 断言全绿；debug+release BUILD SUCCESSFUL；模拟器 SMOKE-TCY PASS
（MT stream_eq=true / vad ok / jfk 逐字与旧版一致）；**新 e2e_stop_race.py 17 项全绿**：
装载中点停止、正常点停止、快速连点 8 次——全程无 ANR、无 FATAL、无 native crash、
进程始终存活、按钮三态正确回位。真机「推理中点停止」路径待用户复测。

## v0.2.5（2026-10-13）— ASR 变长 encoder（audio_ctx 按段长取窗，用户拍板"做"）

**来源**：v0.2.4 真机日志（base 模型）定罪瓶颈：音频 1.96s→3.33s 四段，ASR 恒
2.35–2.79s——成本不随语音时长变，大头是 whisper.cpp 默认 `audio_ctx=1500` 把短段
补零陪跑满 30s encoder 窗。MT 已 0.5–0.85s 不动。方案=RTranslator 同款思路、
whisper.cpp 官方 `--audio-ctx` 路线（源码实证 `whisper_full_with_state` 尊重
`params.audio_ctx`，仅约束 ≤ 模型上限，不会触发 -5）。

**改动（whisper_engine.cpp asrRun，一行计算 + 注释）：**
- `fp->audio_ctx = clamp(n/320 + 8, 64, whisper_n_audio_ctx(ctx))`：
  n=样本数（16k），n/320=秒×50（encoder 窗覆盖 2×n_ctx mel 帧 @100fps）；
  +8 帧余量防 mel 取整后二次分块重解码；下限 64 帧（≈1.28s）防超短段精度抽风
  （用户关切已答：不裁语音内容、会议长句受益最大风险最小；改回 0 即恢复旧行为）。
- 版本：versionCode 7 / versionName "0.2.5"。

**预期**：2s 短句 ASR 2.6s→~1.0–1.3s（encoder 计算量 ~15 倍压缩，decoder 与
mel 不变故非整 15 倍）；整句延迟 ~3.3s→~1.7s。真机 A/B 以 measure 行为准。

**回归证据**：42 断言全绿（核心零改动）；gradle debug+release BUILD SUCCESSFUL
（native 重编译）；模拟器 SMOKE-TCY PASS：jfk 11.5s 音频 ASR **376.6s→92.7s（4.1×，
rtf 34.24→8.43）**，转写逐字与旧版一致（不截断不丢字实证），stream_eq=true，
MT load 750ms。真机短句预期同比例受益（2.6s→~1.0–1.5s），以 measure 行 A/B 为准。

## v0.2.4（2026-10-13）— 单行顶栏改版 + 修死字幕自动跟底 bug（真机反馈驱动）

**来源**：用户真机 v0.2.3 反馈两条：①中/印尼字幕框不自动向上滚动；②顶栏太占高，
要求「设置」挪右上、绿字标题删掉、版本号小字压灰字下方、「开始同传」与标题同行居中
（用户明确修正：同行、无上下）、状态灰字整条删除，省出的高度全部给字幕框。

**改动：**
- **修死 scrollToBottom 恒 false bug（问题①根因）**：v0.2.2 的
  `scrollToBottom(pane: View?)` 判 `pane is Pane`，但调用处传的是
  `topBox.parent`（= ScrollView，不是 Pane）→ 判断恒 false，**自动跟底从未生效过**，
  字幕超一屏即停在顶部。v0.2.4 主 Activity 直存 `topScroller/bottomScroller`
  引用，`scrollToBottom(sv: ScrollView?)` 无条件 post fullScroll(FOCUS_DOWN)。
- **单行顶栏**：左「同传译」18sp 深灰 + 下方 10sp 浅灰版本号｜中「开始同传」
  紧凑按钮（minHeight 44dp）与标题同行｜右「设置」。删应用内绿色标题行
  「同传译 v0.2.3」与独立大按钮行。
- **状态行删除**：`statusTv` 整条去掉。会话态只由按钮文字表达（开始同传↔停止会话）；
  引擎装载失败/模型未就绪/麦克风不可用改 toast；模型下载进度只在设置页显示
  （MainActivity 不再抢挂 ModelManager 监听，设置页 onResume 重挂）。
- **字幕框变大**：root 顶 padding 10→4dp、标签 13→12sp、权重 1.2/1.6→1.3/1.7，
  顶栏省出的整块高度全进双字幕框。
- 版本：versionCode 6 / versionName "0.2.4"。

**回归证据**：42 断言全绿（核心逻辑零改动）；gradle debug+release BUILD SUCCESSFUL；
aapt 断言 versionCode=6/0.2.4；模拟器装机 uiautomator dump 实证——「同传译/v0.2.4/
开始同传/设置」同行顶栏（bounds y 312–444），状态字（就绪/空闲/会话中）零残留，
双标签 12sp 上移；SMOKE-TCY 见下。

## v0.2.3（2026-10-13）— 段头回填修复 + base 可下载 + MT 默认 4 核（RTranslator 源码对照驱动）

**来源**：通读 RTranslator 2.1.5（F-Droid 稳定版）+ 3.0.0-beta2 源码。确认三件事：
① RTranslator 同为 Whisper-Small + VAD 定段整句识别（无滑窗流式），每句同样吃秒级整段
成本——我们架构路线与业界标杆一致；② 3.0-beta 已把 Hy-MT 收进 Translator.java（mode=8）
——MT 选型被官方路线背书；③ 它值得抄的是定段参数（prev voice 1300ms）和 MT token 级
partial 上屏（我们 v0.2.2 已实装，本轮核查确认链路全通）。

**改动：**
- **段头回填 200ms→1300ms（并揪出潜伏 bug）**：`VadSplit` 旧 padChunks 公式整型除法
  `(200*16/1000+511)/512` 恒等于 1 窗=32ms——**speechPad 从来没生效过**，真机"早上好"
  →"总部好"首字糊的头号嫌疑。修公式 + 回填按 RTranslator 口径取 1300ms（preRoll 16→41 窗）；
  环形缓冲 16s→20s（15s 最长段+1.312s 回填需 ≥16.3s）。新增单测 S1ga/S1gb 钉死回填生效。
- **base 模型可下载**（用户报"base 没有下载显示"，实为三连环 bug）：
  ① `SettingsActivity.refreshModelStatus` 只遍历 `SPECS`，WSP_BASE 不在其中→整行不显示；
  ② 注册表 `sha256=""` 但下载器硬比对空串→下完必校验失败；③ size 78,514,879 是猜的，
  HF API 实测 81,768,585、sha `c577b9a8…`，size 不符直接丢弃。三处全修 + `spec()` 查询
  扩到 WSP_BASE + 日志头选中 base 时显示 base 就绪态。
- **MT 线程默认 0→4**：真机 A/B 实测 4 核最快（骁龙 7+Gen2 性能簇=4×A710，auto=6 有
  2 线程掉 A510 小核拖慢 token 同步）。装载/日志/UI 三处默认值对齐；"自动"挡位行为不变。

**回归**：核心单测 42 断言全绿（新增 S1g 两条）；debug+release BUILD SUCCESSFUL；
模拟器 SMOKE-TCY PASS；versionCode=5。

## v0.2.2（2026-10-13）— UI 画框 + 流水线并行 + 修停止闪退（真机 measure 驱动）

**根因（真机 measure 证据）**：上轮 measure 行首次拿到——`audio=1190ms → asr=8075ms`、
`audio=2950ms → asr=7973ms`、`audio=8102ms → asr=8994ms`：1.2s 音频和 8.1s 音频都花
~8s，是 whisper small 30s encoder 补齐的固定成本。点停止闪退 + 日志被清空 = worker
在 nativeAsrRun 中点停止 → onDestroy 立即 freeAsr → use-after-free SIGSEGV 进程崩，
LogBuf 内存全失。

**修法：**
- **修闪退**（致命 bug 必改）：onDestroy 排队释放到 disposeExec 后台线程；freeAsr 加
  asrLock tryAcquire 抢不到就跳过释放，模型留驻 264MB（12GB 机器无压力，下次会话 0 冷启动）。
  onDestroy 头部紧急落盘 `tcy-log-emergency.txt`（私有外部目录，闪退也能取回）。
- **UI 三件套**（上轮已提）：原文/译文 Pane 改成 FrameLayout+ScrollView 套 GradientDrawable
  圆角描边框（原文灰 9CA3AF、译文绿 16A34A）；字幕改为新句在底部、ScrollView 上屏后
  fullScroll(FOCUS_DOWN) 自动跟底，超 40 行裁最老的（顶部）。
- **核数挡位选中态**：选中的按钮绿底白字 16A34A，未选中灰底深字 F3F4F6/374151；点挡位
  refreshThreadLabels 立刻换色，方向选择那排 RadioButton 不动。
- **流水线并行**：单 worker 改 2 ASR worker（双 Whisper 上下文吞吐×2，解「队列满丢段」）
  + 1 MT 独立线程——段 N 译时段 N+1 已在另一条 ASR worker 识别，MT 等待时间从端到端里消掉。
  measure 行带 asr_q / mt_q 队列深度，下次日志一眼看出是否积压。
- **ASR 核数透传修复**：`transcribe()` 写死 threads=0 → 改读 SP 选中值（之前设 6 核永远 4 核）。
- **ASR 模型开关**：设置页加 small/base 二选一（绿底白字），measure 行带 asr_model=small/base。
  base 速度 ×3、精度略降——A/B 验证用，由用户拍板。

**回归：**
- 核心单测 40 断言全绿
- 模拟器 SMOKE-TCY PASS（MT load 773ms / jfk 379s RTF=34.46）
- 生命周期 stress：开会话立刻点停止 5 次循环，0 FATAL / 0 SIGSEGV，进程一致存活，
  服务/通知归零；asr freed 5 次（说明 freeAsr 走的是正常路径，不是 tryAcquire 跳过分支——
  模拟器无麦克风输入，worker 一直阻塞在 segQueue.take，点停止时还没拿到锁。

**release**：19.6MB，versionCode=4，md5 `da40b636e49e71346334ef528ee28d00`。

## v0.2.0（2026-10-12）— UI 重构（真机日志驱动）

- **删悬浮字幕**：overlay 模块/SYSTEM_ALERT_WINDOW 权限/权限引导全移除
- **首页=字幕台**：上半屏原文、下半屏译文（各独立滚动区，最新在上），
  中间方向单选（印尼语↔中文，会话中改需重启会话）；译文行长按复制
- **新增 SettingsActivity**：模型三件套（下载/重新检测/sideload 接管）、
  MT 线程（自动/2/4/6/8/10 横排一屏全显）、ASR 线程（自动/2/4/6）、
  词典编辑、导出运行日志
- **段长阈值 1s→0.5s**（真机日志：0.8s/0.9s 正常短句被 1s 阈值全吞）；
  ASR 线程改为读 SP asrThreads（原固定 4）
- 冒烟：SMOKE-TCY PASS（MT load 835ms / stream_eq=true / VAD ok / jfk 逐字对）
- release：19.6MB，md5 `0694cfae2319a351e36f7db945d685c8`

## v0.1.0-fix1（2026-10-12）— 模拟器冒烟 SMOKE-TCY PASS

- **根因（双 ggml 串扰）**：CMake 裸名 `target_link_libraries(local_engine ggml
  ggml-base)` 被解析为 whisper.cpp add_subdirectory 定义的 **0.26 STATIC target**
  （target 优先级高于 link_directories 文件搜索）→ 新 ggml 静态链进
  liblocal_engine.so（实证导出 856 ggml 符号）→ 运行时绑到新副本 → dlopen
  jniLibs 旧 0.19 CPU 后端报 `incompatible API version (backend: 2, current: 3)`
  → model load FAILED。
- **修复**：预编译链改 `add_library(ht_* SHARED IMPORTED)` + IMPORTED_LOCATION；
  whisper_simul 加 `-Wl,--exclude-libs,ALL`（-fvisibility=hidden 压不住 ggml.h
  显式 visibility("default") 的 GGML_API）；jniLibs 出包 / prebuilt/lib 仅链接期。
- **实测**（x86_64 软件 CPU 模拟器，仅正确性证据）：MT Q4 load 840ms、18字译文
  5.5–6.3s、**stream_eq=true**（流式 piece 拼接==整段译文）、Silero VAD ok、
  whisper small jfk 11.0s 音频转写逐字正确（380s=RTF 34.5，纯模拟 CPU 无参考意义）。
- release APK：arm64-v8a+x86_64、19.6MB、md5 `cc850278464363369c093fa9992f96c3`。

## 模型（3 件套，设置页一键下载，sha256 锁表）

| id | 文件 | 大小 | 源 |
|---|---|---|---|
| hyq4 | Hy-MT2-1.8B-Q4_K_M.gguf | 1080MB | tencent/Hy-MT2-1.8B-GGUF（+hf-mirror） |
| wspsmall | ggml-small-q8_0.bin | 264MB | ggerganov/whisper.cpp |
| silero | ggml-silero-v5.1.2.bin | 0.8MB | ggml-org/whisper-vad |

sideload：PC 下载后放进 `Android/data/id.co.tongchuanyi/files/models/`，
App 内点「刷新/下载」会自动接管校验（同 WA M2 纪律）。

## 构建

- 工具链与 wa-translate 完全一致：AGP 8.7.0 / Kotlin 1.9.24 / NDK r29 /
  `ANDROID_HOME=/home/chenbin/Android`，`~/gradle-8.10.2/bin/gradle --no-daemon`
- 核心单测：`bash compile_core.sh` → `ALL CORE TESTS PASSED (JVM core)`（T/S 系列）
- release = arm64-only + legacy packaging（ggml dlopen CPU 后端变体）；
  debug = arm64+x86_64（模拟器冒烟）
- 签名沿用 wa-translate keystore（同族规范，见 keystore.properties）

## 双 ggml 共存（本工程唯一新增风险，编译期对策）

进程内同时存在 llama 预编译 libggml.so（动态）与 whisper 静态 ggml（0.26）。
对策：whisper/ggml 静态链 + hidden visibility + `-Bsymbolic`，whisper_simul.so
不重导出 ggml 符号；libllama 链只走 local_engine.so。真机冒烟必测双引擎同载。

## 已知限制（v0.1.0）

- 半句翻译质量依赖 VAD 定段（0.5s 静音），快速连讲时会出现从句截断——
  真机日志定量后再决定是否补「部分输入→部分译文」示例对
- 人名音译保留=1.8B 天花板（WA v0.3.6 四格电池结论：无净赢条款）
- 长时间会话发热降频未实测（真机日志的 measure: 行可分析）
- 模拟器无法测真实麦克风；e2e 用注入 wav 工装（后续版本）
