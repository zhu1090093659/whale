#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把一次 --console 抓到的 App 日志解析成真机测量卡。

用法：
    python3 scripts/measure-card.py <原始日志>
    python3 scripts/measure-card.py <原始日志> --pairing yes|no|unknown
    python3 scripts/measure-card.py --self-check          # 用 scripts/fixtures/ 里的 fixture 自检

卡片上的每个数字都只来自六族日志令牌（契约见 ios/README.md 的 Device Measurement 一节）。
除看门狗外缺任何一族、或某行缺了它该带的令牌，本程序不会打印 0 顶替：它把缺什么写进
stderr，以 1 退出。日志里的帧体、会话标题、提示词、令牌一律不外泄——这里只挑令牌。
"""

import re
import sys
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
FIXTURE = SCRIPT_DIR / "fixtures" / "measure-device-fixture.log"

# App 自己的前缀：[ISO8601 带毫秒] t=+N.NNNs。没有前缀的行（devicectl 自身的输出）一律忽略。
PREFIX = re.compile(r"^\[[^\]]*\] t=\+[0-9]+\.[0-9]{3}s (?P<body>.*)$")

DIAL = re.compile(r"\bdial=([0-9]+)ms\b")
HELLO_MS = re.compile(r"\bhello=([0-9]+)ms\b")
AUTH = re.compile(r"\bauth=([^\s]+)")
BYTES = re.compile(r"\bbytes=([0-9]+)\b")
RES_ID = re.compile(r"\bres id=\S")
RTT = re.compile(r"\brtt=([0-9]+)ms\b")
REQ = re.compile(r"\breq=([0-9]+)B\b")
RES = re.compile(r"\bres=([0-9]+)B\b")
LIVE_TOKEN = re.compile(r"(?:^|\s)\+([0-9]+\.[0-9]+)s\b")
SINCE = re.compile(r"\bsince=([0-9]+\.[0-9]+)s\b")
ALIGN_START = re.compile(r"^SYNC aligning start \((?P<reason>[^)]*)\)")
ALIGNED = re.compile(r"^SYNC aligned \((?P<reason>[^)]*)\) in ([0-9]+)ms")
SNAPSHOT = re.compile(r"^SYNC snapshot\((?P<reason>[^)]*)\)")
FETCH = re.compile(r"\bfetch=([0-9]+)ms\b")

PAIRING_TEXT = {
    "yes": "是（PAIR=1：先取一次性令牌，再以 -WhaleBootstrapToken 启动；令牌不进日志、不进卡片）",
    "no": "否（沿用设备上已存的设备令牌）",
    "unknown": "未声明（只解析已有日志，不知道它当初怎么配对）",
}

MISSING = {
    "hello": "缺少握手行 LINK hello ok ... dial=<int>ms hello=<int>ms（一次成功握手会写它）",
    "rtt": "缺少带 rtt 的应答行 RECV bytes=<N> res id=<K> ok=<B> ... rtt=<int>ms req=<int>B res=<int>B（至少一次请求/应答）",
    "live": "缺少 LINK state=live +<s.sss>s 行（链路必须进入 live；state=live-unpaired 不算，没配对的链路给不出可用路径）",
    "watchdog": "缺少 LINK watchdog: no frame for <s.s>s, dropping the socket since=<s.s>s（要一次空闲越过阈值）",
    "align": "缺少 SYNC aligning start / SYNC aligned ... in <int>ms（要打开一次会话，或发生一次重连）",
    "snapshot": "缺少带 fetch=<int>ms 的 SYNC snapshot(<reason>) 行（要打开一次会话）",
}


class Missing(Exception):
    def __init__(self, problems):
        super().__init__("；".join(problems))
        self.problems = problems


def median(values):
    ordered = sorted(values)
    n = len(ordered)
    if n % 2:
        return float(ordered[n // 2])
    return (ordered[n // 2 - 1] + ordered[n // 2]) / 2.0


def p90(values):
    # nearest-rank：k = ceil(0.9n)，用整数算，不碰浮点。
    ordered = sorted(values)
    n = len(ordered)
    k = (9 * n + 9) // 10
    return float(ordered[max(k, 1) - 1])


def number(value):
    return str(int(value)) if float(value).is_integer() else "%.1f" % value


def read_log(path):
    text = path.read_text(encoding="utf-8", errors="replace")
    bodies, total = [], 0
    for line in text.splitlines():
        if not line.strip():
            continue
        total += 1
        matched = PREFIX.match(line)
        if matched:
            bodies.append(matched.group("body"))
    return bodies, total


def parse(bodies):
    problems = []
    handshakes = []   # (dial_ms, hello_ms, auth)
    rtts = []         # (rtt_ms, req_bytes, res_bytes)
    live = []         # "+<s.sss>s" 的原文（解析器不重排数字）
    watchdogs = []    # "since=" 的原文
    align_starts = [] # "SYNC aligning start" 的理由，只用来判定这一族出现过
    aligns = []       # 对齐后的毫秒
    snapshots = []    # 基线抓取的毫秒
    send_bytes = send_frames = 0
    recv_bytes = recv_frames = 0

    for body in bodies:
        if body.startswith("SEND "):
            counted = BYTES.search(body)
            if not counted:
                problems.append("SEND 行缺少 bytes=<N> 令牌")
                continue
            send_bytes += int(counted.group(1))
            send_frames += 1

        elif body.startswith("RECV "):
            counted = BYTES.search(body)
            if not counted:
                problems.append("RECV 行缺少 bytes=<N> 令牌")
            else:
                recv_bytes += int(counted.group(1))
                recv_frames += 1
            if RES_ID.search(body):
                rtt, req, res = RTT.search(body), REQ.search(body), RES.search(body)
                if not (rtt and req and res):
                    problems.append("RECV 应答行缺少 rtt=<int>ms / req=<int>B / res=<int>B 之一")
                else:
                    rtts.append((int(rtt.group(1)), int(req.group(1)), int(res.group(1))))

        elif body.startswith("LINK hello ok"):
            dial, hello = DIAL.search(body), HELLO_MS.search(body)
            if not (dial and hello):
                problems.append("LINK hello ok 行缺少 dial=<int>ms 或 hello=<int>ms 令牌")
                continue
            auth = AUTH.search(body)
            handshakes.append((int(dial.group(1)), int(hello.group(1)),
                               auth.group(1) if auth else "不知道"))

        elif body == "LINK state=live" or body.startswith("LINK state=live "):
            at = LIVE_TOKEN.search(body)
            if not at:
                problems.append("LINK state=live 行缺少 +<s.sss>s 令牌")
                continue
            live.append(at.group(1))

        elif body.startswith("LINK watchdog:"):
            since = SINCE.search(body)
            if not since:
                problems.append("LINK watchdog 行缺少 since=<s.s>s 令牌")
                continue
            watchdogs.append(since.group(1))

        elif body.startswith("SYNC aligning start ("):
            started = ALIGN_START.match(body)
            if not started:
                problems.append("SYNC aligning start 行的 (<reason>) 读不出来")
                continue
            # 起点本身不带数字，它只证明这一族出现过；耗时在对齐完成那一行。
            align_starts.append(started.group("reason"))

        elif body.startswith("SYNC aligned ("):
            done = ALIGNED.match(body)
            if not done:
                problems.append('SYNC aligned 行缺少 "in <int>ms" 令牌')
                continue
            # Keep the reason: "open" alignment is opening a session, "reconnect"
            # is recovering a dropped link. They are different costs and mixing
            # them reports the reconnect column with numbers it never earned.
            aligns.append((done.group("reason"), int(done.group(2))))

        elif body.startswith("SYNC snapshot("):
            fetched = FETCH.search(body)
            if fetched:
                snapshots.append(int(fetched.group(1)))
            # 没有 fetch= 的 snapshot 行（例如 "finished for a session that is not open"）
            # 本来就不带这个令牌，不当缺行处理：全篇一个都不带才算缺。

    missing = []
    if not handshakes:
        missing.append(MISSING["hello"])
    if not rtts:
        missing.append(MISSING["rtt"])
    if not live:
        missing.append(MISSING["live"])
    # A watchdog line only exists when the link actually died, so a healthy run has
    # none. Requiring it would make every clean measurement uncardable; the family
    # stays optional and the card says plainly that no disconnect was observed.
    if not align_starts or not aligns:
        missing.append(MISSING["align"])
    if not snapshots:
        missing.append(MISSING["snapshot"])

    if missing or problems:
        raise Missing(missing + problems)

    return {
        "prefixed": len(bodies),
        "handshakes": handshakes,
        "live": live,
        "watchdogs": watchdogs,
        "aligns": aligns,
        "snapshots": snapshots,
        "rtts": rtts,
        "send_bytes": send_bytes,
        "send_frames": send_frames,
        "recv_bytes": recv_bytes,
        "recv_frames": recv_frames,
    }


def render(card, source, total, pairing):
    first = card["handshakes"][0]
    rtt_values = [sample[0] for sample in card["rtts"]]
    req_total = sum(sample[1] for sample in card["rtts"])
    res_total = sum(sample[2] for sample in card["rtts"])

    out = []
    out.append("== 设备测量卡 ==")
    out.append("来源: %s" % source)
    out.append("日志: 带时间前缀 %d 行，非空 %d 行" % (card["prefixed"], total))
    out.append("配对路径: %s" % PAIRING_TEXT[pairing])
    out.append("")
    out.append("握手（首次连接）")
    out.append("  dial: %d ms" % first[0])
    out.append("  hello: %d ms" % first[1])
    out.append("  auth: %s" % first[2])
    if len(card["handshakes"]) > 1:
        samples = "、".join("dial=%d/hello=%d ms" % (d, h) for d, h, _ in card["handshakes"])
        out.append("  全部握手: %d 次 — %s" % (len(card["handshakes"]), samples))
    out.append("")
    out.append("可用性")
    out.append("  首次可用: +%s s（LINK state=live 的 +<s.sss>s 令牌）" % card["live"][0])
    if len(card["live"]) > 1:
        out.append("  其余 live 行: %s" % "、".join("+%ss" % value for value in card["live"][1:]))
    if card["watchdogs"]:
        out.append("  看门狗检出: %s s（since=<s.s>s，%d 次）"
                   % ("、".join(card["watchdogs"]), len(card["watchdogs"])))
    else:
        out.append("  看门狗检出: 未观测到断线（本次运行链路没有断过，这一项没有样本）")
    out.append("")
    out.append("重连")
    reopen = [(reason, value) for reason, value in card["aligns"] if reason == "reconnect"]
    other = [(reason, value) for reason, value in card["aligns"] if reason != "reconnect"]
    if reopen:
        out.append("  重连对齐: %s ms（%d 次）"
                   % ("、".join(str(value) for _, value in reopen), len(reopen)))
    else:
        out.append("  重连对齐: 本次运行没有发生重连（没有 (reconnect) 的对齐样本）")
    if other:
        out.append("  其它对齐（打开会话等）: %s"
                   % "、".join("%s=%dms" % (reason, value) for reason, value in other))
    out.append("  基线抓取: %s ms（%d 次）"
               % ("、".join(str(v) for v in card["snapshots"]), len(card["snapshots"])))
    out.append("")
    out.append("请求 rtt: %d 个样本" % len(rtt_values))
    out.append("  中位数: %s ms" % number(median(rtt_values)))
    out.append("  p90: %s ms（nearest-rank）" % number(p90(rtt_values)))
    out.append("  请求字节合计: %d B" % req_total)
    out.append("  响应字节合计: %d B" % res_total)
    out.append("")
    out.append("链路字节合计（每条 SEND/RECV 行的 bytes= 令牌）")
    out.append("  SEND: %d B / %d 帧" % (card["send_bytes"], card["send_frames"]))
    out.append("  RECV: %d B / %d 帧" % (card["recv_bytes"], card["recv_frames"]))
    out.append("  合计: %d B / %d 帧"
               % (card["send_bytes"] + card["recv_bytes"], card["send_frames"] + card["recv_frames"]))
    out.append("")
    out.append("rtt 原始样本（日志顺序，全部打印）")
    for index, (rtt, req, res) in enumerate(card["rtts"], start=1):
        out.append("  #%d: rtt=%dms req=%dB res=%dB" % (index, rtt, req, res))
    out.append("")
    out.append("判定: 必需令牌齐全（看门狗一族是可选的：健康的运行本来就不会断线）")
    return "\n".join(out)


def display(path):
    try:
        return str(path.resolve().relative_to(REPO_ROOT))
    except ValueError:
        return str(path)


def report(problems, path=None):
    head = "测量卡无法生成：缺 %d 项必需输入" % len(problems)
    if path is not None:
        head += "（%s）" % path
    print(head, file=sys.stderr)
    for problem in problems:
        print("  - %s" % problem, file=sys.stderr)
    print("  补齐后重跑；不要在缺行时把 0 当成测量结果。", file=sys.stderr)


def run(path, pairing):
    if not path.is_file():
        print("找不到日志：%s" % path, file=sys.stderr)
        return 2
    bodies, total = read_log(path)
    try:
        card = parse(bodies)
    except Missing as missing:
        report(missing.problems, path)
        return 1
    print(render(card, display(path), total, pairing))
    return 0


def self_check():
    # 期望值就是 fixture 头部注释里那一组；改动 fixture 必须一起改这里。
    expected = {
        "prefixed": 28,
        "handshakes": [(142, 97, "paired"), (138, 101, "paired")],
        "live": ["0.470", "48.959"],
        "watchdogs": ["46.0"],
        "aligns": [("reconnect", 231)],
        "snapshots": [318],
        "rtts": [(40, 96, 312), (55, 104, 640), (120, 128, 2048),
                 (38, 96, 312), (44, 112, 448), (61, 104, 980)],
        "send_bytes": 692,
        "send_frames": 7,
        "recv_bytes": 4920,
        "recv_frames": 7,
    }
    failures = []

    bodies, total = read_log(FIXTURE)
    try:
        card = parse(bodies)
    except Missing as missing:
        failures.extend(missing.problems)
        card = None

    if card is not None:
        for key, want in expected.items():
            got = card.get(key)
            if got != want:
                failures.append("自检期望 %s = %r，实得 %r" % (key, want, got))
        rtt_values = [sample[0] for sample in card["rtts"]]
        for name, want, got in (("中位数", 49.5, median(rtt_values)),
                                ("p90", 120.0, p90(rtt_values))):
            if got != want:
                failures.append("自检期望 rtt %s = %s，实得 %s" % (name, number(want), number(got)))

    # 抽掉看门狗那一行：健康的运行本来就没有断线行，所以这里必须仍能出卡，
    # 而不是把 0 当成检出耗时打印出来。
    stripped_watchdog = [body for body in bodies if not body.startswith("LINK watchdog:")]
    try:
        without_watchdog = parse(stripped_watchdog)
        if without_watchdog["watchdogs"]:
            failures.append("负向自检失败：没有 watchdog 行时却解析出看门狗样本")
    except Missing as missing:
        failures.append("负向自检失败：缺 watchdog 行不该让整卡失败（%s）" % "；".join(missing.problems))

    # 负向自检：抽掉一个必需族（握手行），必须失败并点名它。
    stripped_hello = [body for body in bodies if not body.startswith("LINK hello ok")]
    try:
        parse(stripped_hello)
        failures.append("负向自检失败：删掉必需族 hello 后解析器仍返回了结果")
    except Missing as missing:
        if not any("hello" in problem for problem in missing.problems):
            failures.append("负向自检失败：报错里没有指出 hello 缺行")

    if card is not None and not failures:
        print(render(card, display(FIXTURE), total, "unknown"))
        print("")
        print("自检通过：fixture 必需族全部解析、期望值逐项一致；缺 watchdog 行仍出卡，缺必需族非零退出。")
        return 0

    print("自检失败：%d 项" % len(failures), file=sys.stderr)
    for failure in failures:
        print("  - %s" % failure, file=sys.stderr)
    return 1


def usage():
    print(__doc__.strip(), file=sys.stderr)


def main(argv):
    rest, pairing = [], "unknown"
    index = 0
    while index < len(argv):
        arg = argv[index]
        if arg == "--self-check":
            return self_check()
        if arg in ("-h", "--help"):
            usage()
            return 0
        if arg == "--pairing":
            index += 1
            if index >= len(argv) or argv[index] not in PAIRING_TEXT:
                print("--pairing 需要 yes / no / unknown 之一", file=sys.stderr)
                return 2
            pairing = argv[index]
        elif arg.startswith("-"):
            print("未知参数：%s" % arg, file=sys.stderr)
            usage()
            return 2
        else:
            rest.append(arg)
        index += 1

    if len(rest) != 1:
        usage()
        return 2
    return run(Path(rest[0]), pairing)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
