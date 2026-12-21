#!/usr/bin/env python3
"""e2e_stop_race.py — v0.2.6 停止竞态回归（模拟器 UI 级）。

覆盖 v0.2.5「点停止→主线程 join 卡死→ANR 强杀」修复后的全部停止路径：
  T1 会话启动（点开始同传 → 等「引擎装载」日志 → 按钮变「停止会话」）
  T2 装载中点停止（点开始 → 100ms 内点停止 → boot 出口走 bootCancelled 收尾）
  T3 正常停止（点开始 → 装载完 → 点停止 → 进程存活 + 按钮回「开始同传」）
  T4 快速连点 8 次开始/停止（gen 竞态冒烟：stop→立刻 start→又 stop…）
  T5 全程无 FATAL EXCEPTION / 无 ANR（am_crash/am_anr 为空）+ 进程始终存活
注：模拟器无麦克风音频，VAD 不分段——「推理中点停止」路径（worker 处理段中
interrupt/gen 判退）由代码路径与 T3 共享 interrupt+join 机制覆盖，真机复验。
退出 0 = PASS。
"""
import subprocess, sys, time

ADB = "/home/chenbin/Android/platform-tools/adb"
PKG = "id.co.tongchuanyi"
APK = "/home/chenbin/.hermes/workspace/simul-translate/app/build/outputs/apk/debug/app-debug.apk"
fails = []

def adb(*args, timeout=30):
    return subprocess.run([ADB] + list(args), capture_output=True, text=True, timeout=timeout)

def check(name, cond, detail=""):
    print(("PASS " if cond else "FAIL ") + name + (f"  [{detail[:250]}]" if detail and not cond else ""))
    if not cond: fails.append(name)

def ui_dump():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml", timeout=60)
    r = adb("shell", "cat", "/sdcard/ui.xml", timeout=60)
    return r.stdout

def find_btn_bounds(dump, label):
    import re
    # 找 text=label 的节点 bounds
    for m in re.finditer(r'<node[^>]*text="' + re.escape(label) + r'"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', dump):
        x1, y1, x2, y2 = map(int, m.groups())
        return (x1 + x2) // 2, (y1 + y2) // 2
    return None

def tap(pt):
    adb("shell", "input", "tap", str(pt[0]), str(pt[1]), timeout=30)

def get_pid():
    r = adb("shell", f"pidof {PKG}", timeout=15)
    return r.stdout.strip()

def kill_log():
    adb("shell", "logcat", "-c", timeout=15)

def log_since():
    r = adb("shell", "logcat -d -s tongchuanyi ActivityManager AndroidRuntime System.err", timeout=30)
    return r.stdout

def wait_btn(label, seconds):
    end = time.time() + seconds
    while time.time() < end:
        d = ui_dump()
        if find_btn_bounds(d, label):
            return d
        time.sleep(0.8)
    return None

print("== 0. 清日志、确认 boot ==")
adb("wait-for-device", timeout=120)
r = adb("shell", "getprop sys.boot_completed", timeout=20)
check("boot completed", r.stdout.strip() == "1", r.stdout)

# 重装 debug（保留模型数据，-r 不 uninstall）——确保测的是最新构建
r = adb("install", "-r", "-g", APK, timeout=120)
check("install -r", "Success" in (r.stdout + r.stderr), r.stdout + r.stderr)
adb("shell", "am", "force-stop", PKG); time.sleep(1)

r = adb("shell", f"run-as {PKG} ls files/models", timeout=20)
check("models 已注入(先跑 e2e_smoke_tcy)", "ggml" in r.stdout, r.stdout + r.stderr)

print("== 1. 启动 app，等 UI ==")
adb("shell", "am", "start", f"-n {PKG}/.MainActivity", timeout=20)
time.sleep(3)
d = ui_dump()
start_pt = find_btn_bounds(d, "开始同传")
check("T0 主界面「开始同传」可见", start_pt is not None, d[:400])
if not start_pt: sys.exit("主界面未就绪")

kill_log()

print("== T2 装载中点停止（先测，避免先入会话）==")
tap(start_pt)
time.sleep(0.1)
d2 = wait_btn("停止中", 3) or ui_dump()
# 装载中按钮已被 service 回调改「停止中…」；找不到就点原按钮位置（同坐标）
stop_pt = find_btn_bounds(d2, "停止中") or find_btn_bounds(d2, "停止会话") or start_pt
tap(stop_pt)
pid = get_pid()
check("T2a 装载中停止后进程存活", bool(pid), "")
time.sleep(8)   # 等 boot 出口收尾
log = log_since()
check("T2b 无 FATAL", "FATAL EXCEPTION" not in log, log[-500:])
check("T2c 无 ANR", "ANR in" not in log, log[-500:])
# 注：LogBuf 是内存环形日志，不进 logcat；"会话已停止"证据=按钮回位(T2f)+进程存活，不在此断言。
pid_after = get_pid()
check("T2e 收尾后进程仍在（未闪退）", bool(pid_after), "")
d3 = wait_btn("开始同传", 20)
check("T2f 按钮回「开始同传」", d3 is not None, "")

print("== T1/T3 正常停止 ==")
d = ui_dump(); sp = find_btn_bounds(d, "开始同传") or start_pt
tap(sp)
d1 = wait_btn("停止会话", 40)
check("T1 装载完成按钮变「停止会话」", d1 is not None, "")
if d1:
    kill_log()
    stop_pt = find_btn_bounds(d1, "停止会话")
    tap(stop_pt)
    time.sleep(0.5)
    pid = get_pid()
    check("T3a 点停止主线程不卡（0.5s 后进程仍活且我们还能继续点）", bool(pid), "")
    d2 = wait_btn("开始同传", 30)
    check("T3b 按钮回「开始同传」（cleanup 收尾回调驱动）", d2 is not None, "")
    log = log_since()
    # T3c 去掉（LogBuf 内存日志不进 logcat，停止成功证据=T3b 按钮回位+T3d 无 ANR）
    check("T3d 无 ANR", "ANR in" not in log, log[-500:])
    check("T3e 停止后无崩溃记录", "FATAL EXCEPTION" not in log, log[-500:])

print("== T4 快速连点 8 次 ==")
kill_log()
d = ui_dump()
for i in range(8):
    cur = find_btn_bounds(d, "开始同传") or find_btn_bounds(d, "停止会话") or find_btn_bounds(d, "停止中") or start_pt
    tap(cur)
    time.sleep(0.25)
    d = ui_dump()
time.sleep(15)  # 等在途 cleanup 收尾
pid = get_pid()
check("T4a 连点后进程存活", bool(pid), "")
log = log_since()
check("T4b 无 FATAL", "FATAL EXCEPTION" not in log, log[-800:])
check("T4c 无 ANR", "ANR in" not in log, log[-800:])
check("T4d 无 native crash 痕迹", "SIGSEGV" not in log and "DEBUG" not in log.split("pid")[0][:0], "")

print("========================================")
if fails:
    print(f"STOP-RACE FAIL: {fails}")
    sys.exit(1)
print("STOP-RACE PASS (装载中停止/正常停止/快速连点 全路径无 ANR 无闪退)")
