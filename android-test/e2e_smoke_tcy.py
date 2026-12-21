#!/usr/bin/env python3
"""e2e_smoke_tcy.py — 同传译 v0.1.0 模拟器冒烟（debug x86_64 + 注入三模型，零云端流量）。

链路：
  1. host 侧三模型 sha 复核（装进模拟器的必须正品）
  2. adb install -g app-debug.apk → am start（建目录）
  3. run-as 注入模型到 files/models + SP(tcy.xml) 写 model_ok_<id>=<注册表 sha>
     （免手机重算 sha；SP 注入必须在首次启动【之后】——目录由 app 创建）
  4. 重启 app → logcat 断言：进程存活 / 无 UnsatisfiedLinkError / 无 FATAL /
     "LocalEngine" 或 "tongchuanyi" native 初始化痕迹（MainActivity onCreate 启服务）。
退出 0 = PASS。
"""
import subprocess, sys, time, hashlib, os, xml.etree.ElementTree as ET

ADB = "/home/chenbin/Android/platform-tools/adb"
PKG = "id.co.tongchuanyi"
ROOT = "/home/chenbin/.hermes/workspace/simul-translate"
APK = ROOT + "/app/build/outputs/apk/debug/app-debug.apk"

MODELS = [  # (id, host_path, reg_sha)  —— 与 ModelManager.kt 注册表一致
    # v0.5.2：MT 默认换 Index-Translate-2B（hyq4 已停用，冒烟改注入 idxq4）
    ("idxq4", "/home/chenbin/models/mt-ab/Index-Translate-2B.Q4_K_M.gguf",
     "044b313d29342bd3b2c77cbb64023ca0d209bd9b3247763f9d162767ef2d746a"),
    ("wspsmall", ROOT + "/smoke-models/ggml-small-q8_0.bin",
     "49c8fb02b65e6049d5fa6c04f81f53b867b5ec9540406812c643f177317f779f"),
    ("silero", ROOT + "/smoke-models/ggml-silero-v5.1.2.bin",
     "29940d98d42b91fbd05ce489f3ecf7c72f0a42f027e4875919a28fb4c04ea2cf"),
    # v0.4.0：Paraformer 两件套（S-F 冒烟）
    ("pfmodel", "/home/chenbin/models/asr-ab/sherpa-onnx-paraformer-zh-small-2024-03-09/model.int8.onnx",
     "3ef6c19369b912f7caf3cef8e545c5ccd1a33d9d7ec792a46668dc41c4b229ec"),
    ("pftokens", "/home/chenbin/models/asr-ab/sherpa-onnx-paraformer-zh-small-2024-03-09/tokens.txt",
     "4b2d964e18b9cf139b473003b6698fb2ed9a2a5ec55b93daa677b28f578897aa"),
    # v0.5.5.16：zid 印尼语流式四件套（S-H 冒烟）
    ("zidenc", "/home/chenbin/models/asr-ab/id-zipformer/encoder-iter-100000-avg-15-chunk-32-left-256.int8.onnx",
     "3a6f85f5d199ad0d495562988af017a75d4ae81b51126db240d959b065d6eaad"),
    ("ziddec", "/home/chenbin/models/asr-ab/id-zipformer/decoder-iter-100000-avg-15-chunk-32-left-256.int8.onnx",
     "6544848ca80b557ec3c8569169522dc6243b5bc9b296ea73791728510caacb4a"),
    ("zidjoiner", "/home/chenbin/models/asr-ab/id-zipformer/joiner-iter-100000-avg-15-chunk-32-left-256.int8.onnx",
     "4b89d96292460a92dedcb39e0b17904f10dbad335a8ab11015e567b4864102e0"),
    ("zidtokens", "/home/chenbin/models/asr-ab/id-zipformer/tokens.txt",
     "f0b6f5bf602d96f60d79bb17192c51eeffb6189250f132b1dfdf72b130d66968"),
]

def adb(*args, check=False):
    r = subprocess.run([ADB] + list(args), capture_output=True, text=True)
    if check and r.returncode != 0:
        print("ADB FAIL:", " ".join(args), r.stderr[:300]); sys.exit(1)
    return r

fails = []
def check(name, cond, detail=""):
    print(("PASS " if cond else "FAIL ") + name + (f"  [{detail[:200]}]" if detail and not cond else ""))
    if not cond: fails.append(name)

# ---- 0. host sha 复核 ----
for mid, path, sha in MODELS:
    h = hashlib.sha256(open(path, "rb").read()).hexdigest()
    check(f"host sha {mid}", h == sha, h)
if fails: sys.exit("host 模型 sha 不过，中止")

# ---- 1. 安装 + 首启建目录 ----
adb("uninstall", PKG)
r = adb("install", "-g", APK)
check("install", "Success" in (r.stdout + r.stderr), r.stdout + r.stderr)
adb("shell", "am", "start", f"-n {PKG}/.MainActivity")
time.sleep(6)
adb("shell", "am", "force-stop", PKG)

# ---- 2. run-as 注入模型 ----
# v0.4.0：dst 名可覆盖（Paraformer host 侧叫 model.int8.onnx/tokens.txt，
# 注册表 fileName=paraformer-model.int8.onnx/paraformer-tokens.txt，必须改名注入）
DST_NAME = {"model.int8.onnx": "paraformer-model.int8.onnx", "tokens.txt": "paraformer-tokens.txt",
            "encoder-iter-100000-avg-15-chunk-32-left-256.int8.onnx": "zid-enc.int8.onnx",
            "decoder-iter-100000-avg-15-chunk-32-left-256.int8.onnx": "zid-dec.int8.onnx",
            "joiner-iter-100000-avg-15-chunk-32-left-256.int8.onnx": "zid-joiner.int8.onnx"}
for mid, path, base_sha in MODELS:
    base = os.path.basename(path)
    # v0.5.5.16：tokens.txt 按 id 区分——pf 用 paraformer-tokens，zid 用 zid-tokens
    if base == "tokens.txt":
        dst = "paraformer-tokens.txt" if mid == "pftokens" else "zid-tokens.txt"
    else:
        dst = DST_NAME.get(base, base)
    r = adb("push", path, f"/data/local/tmp/{mid}-{base}")
    check(f"push {mid}", r.returncode == 0, r.stderr)
    r = adb("shell", f"run-as {PKG} sh -c 'mkdir -p files/models && cp /data/local/tmp/{mid}-{base} files/models/{dst} && ls -la files/models'")
    ok = dst in r.stdout
    check(f"inject {mid}", ok, r.stdout + r.stderr)

# ---- 3. SP 写 model_ok（tcy.xml）----
sp_xml = """<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
""" + "".join(f"    <string name=\"model_ok_{mid}\">{sha}</string>\n" for mid, _, sha in MODELS) + "</map>\n"
local_sp = "/tmp/tcy-sp.xml"
open(local_sp, "w").write(sp_xml)
r = adb("push", local_sp, "/data/local/tmp/tcy-sp.xml")
r = adb("shell", f"run-as {PKG} sh -c 'mkdir -p shared_prefs && cp /data/local/tmp/tcy-sp.xml shared_prefs/tcy.xml'")
check("SP model_ok 注入", r.returncode == 0, r.stderr)
# 解析回验（纪律：注入即取证）
r = adb("shell", f"run-as {PKG} cat shared_prefs/tcy.xml")
try:
    root = ET.fromstring(r.stdout)
    got = {e.get("name"): e.text for e in root}
    check("SP 三键齐全", all(f"model_ok_{mid}" in got and got[f"model_ok_{mid}"] == sha
                            for mid, _, sha in MODELS), str(got))
except Exception as e:
    check("SP 可解析", False, str(e) + r.stdout[:200])

# ---- 4. jfk raw 注入 + smoke flag + 重启 ----
adb("push", "/tmp/jfk-f32.raw", "/data/local/tmp/smoke-jfk-f32.raw")
adb("shell", f"run-as {PKG} sh -c 'cp /data/local/tmp/smoke-jfk-f32.raw files/smoke-jfk-f32.raw'")
# v0.4.0：Paraformer S-F raw（中文 0.wav + 叠字 rep6，host 侧 python 预转 f32le）
for local, name in [("/tmp/pf-0-f32.raw", "smoke-pf-f32.raw"),
                    ("/tmp/pf-rep6-f32.raw", "smoke-pf-rep6-f32.raw"),
                    ("/tmp/zid-t000-f32.raw", "smoke-zid-f32.raw")]:
    adb("push", local, f"/data/local/tmp/{name}")
    adb("shell", f"run-as {PKG} sh -c 'cp /data/local/tmp/{name} files/{name}'")
adb("shell", "touch /data/local/tmp/tcy-smoke")
# 清掉旧 log（防上次 run 的 SMOKE 行污染轮询判定）再重启
adb("logcat", "-c")
adb("shell", "am", "start", f"-n {PKG}/.MainActivity")
time.sleep(5)   # 等进程起来
r = adb("shell", "pidof", PKG)
check("进程存活", bool(r.stdout.strip()), r.stdout)
# 轮询等 smoke 跑完（模拟器纯 CPU ASR 要数分钟；超时 15 分钟）
log = ""
deadline = time.time() + 1500
smoke_done = ("SMOKE-TCY PASS" in log) or ("SMOKE-TCY FAIL" in log)
while time.time() < deadline:
    log = adb("logcat", "-d", "-v", "brief").stdout
    if ("SMOKE-TCY PASS" in log) or ("SMOKE-TCY FAIL" in log):
        smoke_done = True; break
    time.sleep(20)
check("无 UnsatisfiedLinkError", "UnsatisfiedLinkError" not in log)
check("无 FATAL EXCEPTION", "FATAL EXCEPTION" not in log)
check("SMOKE-TCY PASS", "SMOKE-TCY PASS" in log, log[-1200:] if smoke_done else "轮询超时未见收尾行")
for line in log.splitlines():
    if "SMOKE" in line and "tongchuanyi" in line:
        print("  ", line.strip())

print("=" * 40)
if fails:
    print(f"SMOKE FAIL: {fails}")
    print("---- logcat 尾部 ----"); print(log[-2500:])
    sys.exit(1)
print("SMOKE PASS  (APK 完整性 + 模型注入链 + SP + 进程存活 + 无 native 链接错误)")
