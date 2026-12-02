"""ブラウザ操作（Playwright・任意）。モデルが指定できるのは、画面の部品の「番号」だけ。押す・入れるは必ず承認。"""

from __future__ import annotations

import os

from .config import Config
from .tools import Context, Tool, check_url

JS_ELEMENTS = """() => {
  const sel = 'a[href],button,input,select,textarea,[role=button]';
  return Array.from(document.querySelectorAll(sel)).filter(e => e.offsetParent !== null).slice(0, 40).map((e, i) => {
    e.setAttribute('data-la-idx', String(i));
    return {i, tag: e.tagName.toLowerCase(), type: e.getAttribute('type') || '',
            label: (e.innerText || e.value || e.getAttribute('aria-label') || e.getAttribute('placeholder') || e.name || '').trim().slice(0, 60)};
  });
}"""


class BrowserSession:
    """最初に使うときまで起動しない。1つの画面だけを持つ。"""

    def __init__(self, cfg: Config) -> None:
        self.cfg, self._pw, self._browser, self.page, self.elements = cfg, None, None, None, []

    def _ensure(self):
        if self.page is None:
            from playwright.sync_api import sync_playwright  # 入っていなければ、ここで分かりやすく失敗する。
            self._pw = sync_playwright().start()
            exe = os.environ.get("LOCALAGENT_CHROMIUM") or None
            self._browser = self._pw.chromium.launch(headless=True, executable_path=exe, args=["--no-sandbox"] if os.environ.get("LOCALAGENT_NO_SANDBOX") else [])
            self.page = self._browser.new_context().new_page()
        return self.page

    def snapshot(self) -> str:
        p = self._ensure()
        self.elements = p.evaluate(JS_ELEMENTS)
        text = p.inner_text("body")[:3000]
        rows = "\n".join(f"[{e['i']}] {e['tag']}{'/' + e['type'] if e['type'] else ''}: {e['label']}" for e in self.elements)
        return f"題名: {p.title()}\nURL: {p.url}\n--- 本文 ---\n{text}\n--- 操作できる部品（番号で指定） ---\n{rows}"

    def open(self, url: str) -> str:
        check_url(url, self.cfg)
        self._ensure().goto(url, wait_until="load", timeout=60000)
        return self.snapshot()

    def _element(self, index: int) -> dict:
        if not self.elements:
            self.snapshot()
        for e in self.elements:
            if e["i"] == index:
                return e
        raise ValueError("その番号の部品はありません。開き直してください")

    def fingerprint(self, index: int) -> str:
        """承認は、承認した時と同じ画面（URL）・同じ部品にだけ効く。"""
        if self.page is None:
            return "no-page"
        try:
            e = self._element(index)
            return f"{self.page.url}|{e['tag']}|{e['type']}|{e['label']}"
        except ValueError:
            return f"{self.page.url}|missing"

    def click(self, index: int) -> str:
        e = self._element(index)
        self.page.click(f"[data-la-idx='{index}']", timeout=15000)
        self.page.wait_for_load_state("load")
        return f"「{e['label']}」を押しました。\n" + self.snapshot()

    def fill(self, index: int, text: str) -> str:
        e = self._element(index)
        if e["tag"] not in ("input", "textarea"):
            raise ValueError("入力できる部品ではありません")
        self.page.fill(f"[data-la-idx='{index}']", text, timeout=15000)
        return f"「{e['label']}」に入力しました"

    def close(self) -> None:
        if self._browser:
            self._browser.close()
        if self._pw:
            self._pw.stop()
        self.page = self._browser = self._pw = None


def browser_tools(ctx: Context, vault) -> dict[str, Tool]:
    sess = BrowserSession(ctx.cfg)
    ctx.extra["browser"] = sess

    def idx(a):
        if not isinstance(a.get("index"), int):
            raise ValueError("index は整数の番号です")

    def fill_check(a):
        idx(a)
        if not isinstance(a.get("text"), str) or not a["text"].strip():
            raise ValueError("text が空です")

    def fill_run(a):
        return vault.mask(sess.fill(a["index"], vault.resolve(a["text"])))  # 鍵は実行の直前にだけ値に直す。

    def fill_desc(a):
        label = ""
        try:
            label = sess._element(a["index"])["label"]
        except Exception:
            pass
        return f"画面の部品[{a.get('index')}]「{label}」に文字を入れます（{'鍵を使います' if '{{secret:' in a.get('text', '') else '入力内容は' + a.get('text', '')[:30]}）"

    def click_desc(a):
        label = ""
        try:
            label = sess._element(a["index"])["label"]
        except Exception:
            pass
        return f"画面の部品[{a.get('index')}]「{label}」を押します"

    tools = [
        Tool("browser_open", "read", "許可したサイトを開き、本文と操作できる部品の番号を見る。args: url", lambda a: sess.open(a["url"]),
             lambda a: f"{a.get('url')} を開きます", lambda a: check_url(a["url"], ctx.cfg), external=True),
        Tool("browser_click", "irreversible", "部品の番号を指定して押す（承認が要る）。args: index", lambda a: sess.click(a["index"]),
             click_desc, idx, external=True, always_approve=True, fingerprint=lambda a: sess.fingerprint(a["index"])),
        Tool("browser_fill", "irreversible", "部品の番号を指定して入力する（承認が要る）。鍵は {{secret:名前}} と書く。args: index, text", fill_run,
             fill_desc, fill_check, external=True,
             always_approve=True, fingerprint=lambda a: sess.fingerprint(a["index"])),
    ]
    return {t.name: t for t in tools}
