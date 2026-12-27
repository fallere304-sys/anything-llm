"""tkinter/ttk GUI. All heavy work runs in worker subprocesses (see jobrunner)."""
from __future__ import annotations

import os
import queue
import sys
import tempfile
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox, ttk

from . import __version__, runtime
from .config import DEFAULT_WORK_DIR, QUANT_TYPES, JobConfig
from .jobrunner import WorkerProcess


class App(ttk.Frame):
    def __init__(self, master: tk.Tk) -> None:
        super().__init__(master, padding=8)
        self.master.title(f"JP-Finetune {__version__} - 日本語LoRA学習")
        self.master.geometry("860x820")
        self.pack(fill="both", expand=True)
        self.worker: WorkerProcess | None = None
        self.mode = ""  # "run" | "setup" | "env" | ""
        self.vars: dict[str, tk.Variable] = {}
        self._build()
        self.after(150, self._poll)
        self.after(400, self.check_env)

    # -- layout -------------------------------------------------------
    def _var(self, name: str, value, kind=tk.StringVar):
        v = kind(value=value)
        self.vars[name] = v
        return v

    def _row(self, parent, label: str, var, browse=None, r: int = 0) -> None:
        ttk.Label(parent, text=label).grid(row=r, column=0, sticky="w", padx=2, pady=2)
        ttk.Entry(parent, textvariable=var).grid(row=r, column=1, sticky="ew", padx=2)
        if browse:
            ttk.Button(parent, text="参照...", command=browse).grid(row=r, column=2, padx=2)
        parent.columnconfigure(1, weight=1)

    def _build(self) -> None:
        f1 = ttk.LabelFrame(self, text="1. モデル(GGUF)")
        f1.pack(fill="x", pady=3)
        self._row(f1, "GGUFファイル", self._var("model_path", ""), self.pick_model)

        f2 = ttk.LabelFrame(self, text="2. 学習データ(小説 .txt / .epub / 青空文庫形式)")
        f2.pack(fill="x", pady=3)
        self.novels = tk.Listbox(f2, height=4, selectmode="extended")
        self.novels.grid(row=0, column=0, rowspan=3, sticky="ew", padx=2, pady=2)
        f2.columnconfigure(0, weight=1)
        ttk.Button(f2, text="ファイル追加", command=self.add_files).grid(row=0, column=1, padx=2, sticky="ew")
        ttk.Button(f2, text="フォルダ追加", command=self.add_folder).grid(row=1, column=1, padx=2, sticky="ew")
        ttk.Button(f2, text="削除", command=self.remove_novels).grid(row=2, column=1, padx=2, sticky="ew")
        f2b = ttk.Frame(f2)
        f2b.grid(row=3, column=0, columnspan=2, sticky="ew")
        self._row(f2b, "指示データJSONL(任意)", self._var("instruction_jsonl", ""), self.pick_jsonl)

        f3 = ttk.LabelFrame(self, text="3. 設定(既定値は低リスクの推奨値)")
        f3.pack(fill="x", pady=3)
        d = JobConfig()
        items = [("LoRAランク", "lora_r", d.lora_r), ("学習率", "learning_rate", d.learning_rate),
                 ("エポック数", "epochs", d.epochs), ("最大系列長", "max_seq_len", d.max_seq_len),
                 ("勾配累積", "grad_accum", d.grad_accum), ("指示データ混合率", "instruction_mix_ratio", d.instruction_mix_ratio)]
        for i, (lab, key, val) in enumerate(items):
            ttk.Label(f3, text=lab).grid(row=i // 3, column=(i % 3) * 2, sticky="w", padx=4, pady=2)
            ttk.Entry(f3, width=9, textvariable=self._var(key, val)).grid(row=i // 3, column=(i % 3) * 2 + 1, padx=4)
        r = 2
        self._var("export_merged", False, tk.BooleanVar)
        ttk.Checkbutton(f3, text="マージ済みGGUFも出力(時間・容量が増えます)",
                        variable=self.vars["export_merged"]).grid(row=r, column=0, columnspan=3, sticky="w", padx=4)
        ttk.Label(f3, text="量子化").grid(row=r, column=3, sticky="e")
        ttk.Combobox(f3, values=QUANT_TYPES, width=8, state="readonly",
                     textvariable=self._var("quant_type", d.quant_type)).grid(row=r, column=4, sticky="w", padx=4)
        self._var("all_linear", False, tk.BooleanVar)
        ttk.Checkbutton(f3, text="MLP層もLoRA対象にする(VRAM増)",
                        variable=self.vars["all_linear"]).grid(row=r + 1, column=0, columnspan=3, sticky="w", padx=4)

        f4 = ttk.LabelFrame(self, text="4. フォルダ")
        f4.pack(fill="x", pady=3)
        self._row(f4, "作業フォルダ(Cドライブ推奨)", self._var("work_dir", DEFAULT_WORK_DIR if os.name == "nt" else str(Path.home() / "JPFinetuneWork")),
                  lambda: self.pick_dir("work_dir"), 0)
        self._row(f4, "出力フォルダ", self._var("output_dir", str(Path.home() / "JPFinetuneOutput")),
                  lambda: self.pick_dir("output_dir"), 1)

        fb = ttk.Frame(self)
        fb.pack(fill="x", pady=4)
        self.btn_env = ttk.Button(fb, text="環境チェック", command=self.check_env)
        self.btn_setup = ttk.Button(fb, text="初期セットアップ(PyTorch)", command=self.run_setup)
        self.btn_start = ttk.Button(fb, text="学習開始", command=self.start)
        self.btn_cancel = ttk.Button(fb, text="キャンセル", command=self.cancel, state="disabled")
        for b in (self.btn_env, self.btn_setup, self.btn_start, self.btn_cancel):
            b.pack(side="left", padx=3)

        self.stage_lbl = ttk.Label(self, text="待機中")
        self.stage_lbl.pack(anchor="w")
        self.bar = ttk.Progressbar(self, maximum=100)
        self.bar.pack(fill="x", pady=2)
        nb = ttk.Notebook(self)
        nb.pack(fill="both", expand=True)
        self.log_txt = self._text_tab(nb, "ログ")
        self.res_txt = self._text_tab(nb, "結果")
        ttk.Button(self, text="出力フォルダを開く", command=self.open_output).pack(anchor="e", pady=2)

    def _text_tab(self, nb: ttk.Notebook, title: str) -> tk.Text:
        fr = ttk.Frame(nb)
        t = tk.Text(fr, height=12, wrap="word", state="disabled")
        sb = ttk.Scrollbar(fr, command=t.yview)
        t.configure(yscrollcommand=sb.set)
        t.pack(side="left", fill="both", expand=True)
        sb.pack(side="right", fill="y")
        nb.add(fr, text=title)
        return t

    # -- pickers ------------------------------------------------------
    def pick_model(self) -> None:
        p = filedialog.askopenfilename(title="GGUFモデルを選択", filetypes=[("GGUF", "*.gguf")])
        if p:
            self.vars["model_path"].set(p)

    def pick_jsonl(self) -> None:
        p = filedialog.askopenfilename(title="指示データJSONL", filetypes=[("JSONL", "*.jsonl *.json")])
        if p:
            self.vars["instruction_jsonl"].set(p)

    def pick_dir(self, key: str) -> None:
        p = filedialog.askdirectory()
        if p:
            self.vars[key].set(p)

    def add_files(self) -> None:
        for p in filedialog.askopenfilenames(title="小説ファイル", filetypes=[("小説", "*.txt *.epub")]):
            self.novels.insert("end", p)

    def add_folder(self) -> None:
        p = filedialog.askdirectory(title="小説フォルダ")
        if p:
            self.novels.insert("end", p)

    def remove_novels(self) -> None:
        for i in reversed(self.novels.curselection()):
            self.novels.delete(i)

    def open_output(self) -> None:
        p = self.vars["output_dir"].get()
        if os.name == "nt" and Path(p).is_dir():
            os.startfile(p)  # type: ignore[attr-defined]

    # -- helpers ------------------------------------------------------
    def log(self, msg: str, widget: tk.Text | None = None) -> None:
        t = widget or self.log_txt
        t.configure(state="normal")
        t.insert("end", msg + "\n")
        t.see("end")
        t.configure(state="disabled")

    def collect(self) -> JobConfig:
        base = JobConfig()
        kw: dict = {}
        for k, v in self.vars.items():
            raw = v.get()
            cur = getattr(base, k)
            kw[k] = raw if isinstance(cur, (str, bool)) else type(cur)(raw)
        kw["novel_paths"] = list(self.novels.get(0, "end"))
        return JobConfig.from_dict(kw)

    def set_busy(self, mode: str) -> None:
        self.mode = mode
        busy = bool(mode)
        for b in (self.btn_env, self.btn_setup, self.btn_start):
            b.configure(state="disabled" if busy else "normal")
        self.btn_cancel.configure(state="normal" if mode in ("run", "setup") else "disabled")

    # -- actions ------------------------------------------------------
    def check_env(self) -> None:
        if self.worker and self.worker.running():
            return
        self.worker = WorkerProcess("jpft.worker", ["env"])
        self.set_busy("env")
        self.worker.start()

    def run_setup(self) -> None:
        if not messagebox.askyesno("初期セットアップ", "PyTorch(数GB)と依存パッケージをダウンロードしてインストールします。続行しますか?"):
            return
        self.worker = WorkerProcess("jpft.setup_torch", [])
        self.set_busy("setup")
        self.stage_lbl.configure(text="初期セットアップ中...")
        self.bar.configure(mode="indeterminate")
        self.bar.start(15)
        self.worker.start()

    def start(self) -> None:
        try:
            cfg = self.collect()
        except ValueError:
            messagebox.showerror("入力エラー", "数値欄に不正な値があります。")
            return
        errs = cfg.validate()
        if errs:
            messagebox.showerror("入力エラー", "\n".join(errs))
            return
        job = Path(tempfile.gettempdir()) / "jpft_job.json"
        self.worker = WorkerProcess.for_job(cfg, job)
        self.bar.configure(mode="determinate", value=0)
        self.res_txt.configure(state="normal")
        self.res_txt.delete("1.0", "end")
        self.res_txt.configure(state="disabled")
        self.set_busy("run")
        self.log("--- 開始 ---")
        self.worker.start()

    def cancel(self) -> None:
        if self.worker and self.worker.running():
            if self.mode == "setup":
                self.worker.kill()
            else:
                self.worker.cancel()
                self.log("キャンセル要求を送信しました。安全な位置で停止します...")

    # -- event pump ---------------------------------------------------
    def _poll(self) -> None:
        if self.worker:
            try:
                while True:
                    self.handle(self.worker.events.get_nowait())
            except queue.Empty:
                pass
        self.after(150, self._poll)

    def handle(self, ev: dict) -> None:
        t = ev.get("type")
        if t == "log":
            self.log(ev["msg"])
        elif t == "stage":
            self.stage_lbl.configure(text=ev["name"])
        elif t == "progress":
            if ev["total"]:
                self.bar.configure(value=100 * ev["step"] / ev["total"])
            self.stage_lbl.configure(text=f"学習中 {ev['step']}/{ev['total']}  loss={ev['loss']:.4f}")
        elif t == "env":
            r = ev["report"]
            self.log(f"環境: Python {r['python']} / torch {r['torch_version'] or '未導入'} / "
                     f"GPU {r['gpu_name'] or 'なし'} {r['vram_gb'] or ''}GB {r['capability']} / 使用: {r['device']}")
            for w in r["warnings"]:
                self.log("警告: " + w)
            if not r["torch_ok"]:
                messagebox.showwarning("セットアップが必要", "PyTorchが未導入です。「初期セットアップ」を実行してください。")
            elif r["warnings"] and r["cuda_available"] and not r["arch_supported"]:
                messagebox.showwarning("GPU非対応のPyTorch", r["warnings"][-1])
        elif t == "result":
            self.log(ev["result"]["summary"], self.res_txt)
            messagebox.showinfo("完了", "学習とエクスポートが完了しました。\n「結果」タブを確認してください。")
        elif t == "cancelled":
            self.log("キャンセルされました。", self.res_txt)
        elif t == "error":
            self.log("エラー: " + ev["msg"])
            self.log(ev.get("detail", ""))
            messagebox.showerror("エラー", ev["msg"])
        elif t == "exit":
            mode = self.mode
            self.bar.stop()
            self.bar.configure(mode="determinate")
            self.set_busy("")
            self.stage_lbl.configure(text="待機中")
            if mode == "setup":
                self.log(f"セットアップ終了 (コード {ev['code']})")
                self.check_env()


def main() -> None:
    root = tk.Tk()
    try:
        ttk.Style().theme_use("vista" if sys.platform == "win32" else "clam")
    except tk.TclError:
        pass
    App(root)
    root.mainloop()
