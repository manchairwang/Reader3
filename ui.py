# -*- coding: utf-8 -*-
"""UI 小工具: 按文本/描述找控件并点击, 避免硬编码坐标。"""
import re
import subprocess
import sys
import time

DEV = "192.168.1.11:5555"


def sh(*args, timeout=60):
    return subprocess.run(["adb", "-s", DEV, "shell", *args],
                          capture_output=True, text=True, encoding="utf-8",
                          errors="replace", timeout=timeout).stdout


def dump():
    sh("uiautomator dump /sdcard/u.xml >/dev/null 2>&1")
    return sh("cat /sdcard/u.xml")


def nodes(xml=None):
    """返回 [(text, desc, bounds, clickable)]"""
    xml = xml or dump()
    out = []
    for tag in re.findall(r"<node[^>]*>", xml):
        t = re.search(r'text="([^"]*)"', tag)
        c = re.search(r'content-desc="([^"]*)"', tag)
        b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
        cl = re.search(r'clickable="(true|false)"', tag)
        if not b:
            continue
        x1, y1, x2, y2 = map(int, b.groups())
        out.append(((t.group(1) if t else ""), (c.group(1) if c else ""),
                    (x1, y1, x2, y2), (cl.group(1) == 'true' if cl else False)))
    return out


def tap_text(text, exact=False, nth=0, desc=False):
    hits = [n for n in nodes()
            if (n[1] if desc else n[0]) and ((n[1] if desc else n[0]) == text if exact
                                             else text in (n[1] if desc else n[0]))]
    if len(hits) <= nth:
        return False
    x1, y1, x2, y2 = hits[nth][2]
    sh("input tap %d %d" % ((x1 + x2) // 2, (y1 + y2) // 2))
    return True


def tap_xy(x, y):
    sh("input tap %d %d" % (x, y))


def back(n=1):
    for _ in range(n):
        sh("input keyevent 4")
        time.sleep(1.5)


def texts():
    return [n[0] for n in nodes() if n[0] and n[0] != "text"]
