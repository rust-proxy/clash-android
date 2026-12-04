"""Operate Clash controls and the Android VPN consent dialog on the English test AVD."""

import re
import time
import xml.etree.ElementTree as ET


def center(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
    return (left + right) // 2, (top + bottom) // 2


class ClashUi:
    def __init__(self, shell, package):
        self.shell = shell
        self.package = package

    def screen(self):
        path = "/data/local/tmp/clash-matrix-window.xml"
        for _ in range(3):
            message = self.shell("uiautomator", "dump", path)
            if "dumped to" in message:
                return ET.fromstring(self.shell("cat", path))
            time.sleep(0.4)
        raise RuntimeError(f"UI Automator could not read the window: {message}")

    def find(self, screen, title):
        return next((n for n in screen.iter("node") if n.get("package") == self.package
                     and title in (n.get("text"), n.get("content-desc"))), None)

    def tap(self, node):
        self.shell("input", "tap", *map(str, center(node)))

    def click(self, title):
        for _ in range(4):
            node = self.find(self.screen(), title)
            if node is not None:
                self.tap(node)
                return
        raise RuntimeError(f"Clash control not found: {title}")

    def scroll(self, screen, down):
        node = screen.find(".//node[@scrollable='true']")
        if node is None:
            raise RuntimeError("Settings list is not scrollable")
        left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
        x, pad = (left + right) // 2, (bottom - top) // 5
        start, end = bottom - pad, top + pad
        if not down:
            start, end = end, start
        self.shell("input", "swipe", str(x), str(start), str(x), str(end), "320")

    def switch(self, title, enabled):
        for _ in range(6):
            screen = self.screen()
            label = self.find(screen, title)
            if label is not None:
                # The Compose switch is a sibling of the label/description column.
                _, top, _, bottom = map(int, re.findall(r"\d+", label.get("bounds")))
                switches = [n for n in screen.iter("node") if n.get("checkable") == "true"
                            and n.get("package") == self.package
                            and abs(center(n)[1] - center(label)[1]) <= (bottom - top) * 1.5]
                if len(switches) == 1:
                    if (switches[0].get("checked") == "true") == enabled:
                        return
                    self.tap(switches[0])
                    continue
            self.scroll(screen, down=True)
        raise RuntimeError(f"Could not set {title} to {enabled}")

    def configure(self, mode, ipv6, fake_ip):
        self.click("Settings")
        for _ in range(5):
            screen = self.screen()
            if self.find(screen, "Proxy mode") is not None:
                break
            self.scroll(screen, down=False)
        self.click("Proxy mode")
        self.click("VPN" if mode == "vpn" else "KernelSU TPROXY")
        self.switch("Enable Fake IP", fake_ip)
        self.switch("Enable IPv6", ipv6)
        if mode == "tproxy":
            self.switch("Intercept system DNS", True)
        self.click("Home")
        self.click("Tap to start")
        if mode == "vpn":
            deadline = time.monotonic() + 15
            while time.monotonic() < deadline:
                screen = self.screen()
                if self.find(screen, "Tap to stop") is not None:
                    break
                allow = screen.find(".//node[@package='com.android.vpndialogs'][@resource-id='android:id/button1']")
                if allow is not None:
                    self.tap(allow)
                    break

    def stop(self):
        self.click("Tap to stop")
