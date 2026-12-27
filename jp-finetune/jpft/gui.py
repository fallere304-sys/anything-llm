"""tkinter/ttk GUI (stdlib only). Heavy work happens in the worker process."""
from __future__ import annotations

import os
import queue
import subprocess
import sys
import threading
import tkinter as tk
from dataclasses import asdict, fields
from pathlib import Path
from tkinter import filedialog, messagebox, ttk
from typing import Any

from . import __version__, bootstrap, paths, runner
from .config import QUANT_TYPES, Settings

TITLE = f"JP-Finetune {__version__} - 日本語LoRA強化ツール"


def fmt_eta(sec: int) -> str:
    h, r = divmod(max(0, sec), 3600)
    m, s = divmod(r, 60)
    return f"{h}時間{m:02d}分" if h else f"{m}分{s:02d}秒"


class App(ttk.Frame):
    def __init__(self, root: tk.Tk) -> None:
        super().__init__(root, padding=8)
        self.root = root
        self.pack(fill="both", expand=True)
        self.job: runner.TrainingJob | None = None
        self._cancel_timer: str | None = None
        self.msgq: queue.Queue[tuple[str, Any]] = queue.Queue()
        self.last_result: dict[str, Any] = {}
        self.vars: dict[str, tk.Variable] = {}
        self._build()
        self._load_last_settings()
        self.after(150, self._poll)
        self.after(500, self._first_run_check)

    # ---------- UI construction ----------
    def _build(self) -> None:
        nb = ttk.Notebook(self)
        nb.pack(fill="both", expand=True)
        self.nb = nb
        self._tab_model(nb)
        self._tab_data(nb)
        self._tab_settings(nb)
        self._tab_run(nb)
        self._tab_result(nb)

    def _var(self, name: str, default: Any) -> tk.Variable:
        v: tk.Variable
        if isinstance(default, bool):
            v = tk.BooleanVar(value=default)
        elif isinstance(default, int):
            v = tk.IntVar(value=default)
        elif isinstance(default, float):
            v = tk.DoubleVar(value=default)
        else:
            v = tk.StringVar(value=str(default))
        self.vars[name] = v
        return v

    def _path_row(self, parent: ttk.Frame, label: str, name: str, row: int, kind: str, types=None) -> None:
        ttk.Label(parent, text=label).grid(row=row, column=0, sticky="w", pady=3)
        ttk.Entry(parent, textvariable=self.vars[name], width=60).grid(row=row, column=1, sticky="ew", padx=4)

        def browse() -> None:
            if kind == "dir":
                p = filedialog.askdirectory(title=label)
            else:
                p = filedialog.askopenfilename(title=label, filetypes=types or [("すべて", "*.*")])
            if p:
                self.vars[name].set(p)
                if name == "gguf_path":
                    self._inspect_model()
        ttk.Button(parent, text="参照...", command=browse).grid(row=row, column=2)
        parent.columnconfigure(1, weight=1)

    def _tab_model(self, nb: ttk.Notebook) -> None:
        f = ttk.Frame(nb, padding=10)
        nb.add(f, text="1. モデル")
        d = Settings()
        self._var("gguf_path", d.gguf_path)
        self._var("work_dir", d.work_dir)
        self._var("output_dir", d.output_dir)
        self._var("run_name", d.run_name)
        self._path_row(f, "GGUFモデル:", "gguf_path", 0, "file", [("GGUF", "*.gguf")])
        self._path_row(f, "作業フォルダ(Cドライブ推奨):", "work_dir", 1, "dir")
        self._path_row(f, "出力フォルダ(空=作業フォルダ内):", "output_dir", 2, "dir")
        ttk.Label(f, text="実行名:").grid(row=3, column=0, sticky="w")
        ttk.Entry(f, textvariable=self.vars["run_name"], width=24).grid(row=3, column=1, sticky="w", padx=4)
        self.model_info = ttk.Label(f, text="モデル未選択", wraplength=700, justify="left")
        self.model_info.grid(row=4, column=0, columnspan=3, sticky="w", pady=10)
        ttk.Label(f, text="※展開済みモデル・チェックポイント・一時ファイルは作業フォルダに作成されます。\n"
                          "※対応: Llama / Qwen2 系の量子化GGUF (小さめのモデル推奨: 〜1.5B程度)。",
                  foreground="#555").grid(row=5, column=0, columnspan=3, sticky="w")

    def _tab_data(self, nb: ttk.Notebook) -> None:
        f = ttk.Frame(nb, padding=10)
        nb.add(f, text="2. 学習データ")
        ttk.Label(f, text="小説のテキスト(.txt / .epub、青空文庫形式可)またはフォルダを追加:").pack(anchor="w")
        box = ttk.Frame(f)
        box.pack(fill="both", expand=True, pady=4)
        self.data_list = tk.Listbox(box, height=10, selectmode="extended")
        self.data_list.pack(side="left", fill="both", expand=True)
        sb = ttk.Scrollbar(box, command=self.data_list.yview)
        sb.pack(side="right", fill="y")
        self.data_list.config(yscrollcommand=sb.set)
        bar = ttk.Frame(f)
        bar.pack(fill="x")
        ttk.Button(bar, text="ファイル追加...", command=self._add_files).pack(side="left", padx=2)
        ttk.Button(bar, text="フォルダ追加...", command=self._add_folder).pack(side="left", padx=2)
        ttk.Button(bar, text="選択を削除", command=self._remove_selected).pack(side="left", padx=2)
        self._var("instruct_jsonl", "")
        g = ttk.Frame(f)
        g.pack(fill="x", pady=(10, 0))
        self._path_row(g, "指示データJSONL(任意):", "instruct_jsonl", 0, "file", [("JSONL", "*.jsonl *.json")])
        ttk.Label(f, text="指示形式のデータを混ぜると、指示追従力の低下を抑えられます。",
                  foreground="#555").pack(anchor="w")

    def _tab_settings(self, nb: ttk.Notebook) -> None:
        f = ttk.Frame(nb, padding=10)
        nb.add(f, text="3. 設定")
        d = Settings()
        rows = [
            ("max_seq_len", "最大系列長(トークン)", d.max_seq_len), ("overlap_tokens", "チャンクのオーバーラップ", d.overlap_tokens),
            ("val_ratio", "検証データ割合", d.val_ratio), ("max_chunks", "最大チャンク数(0=無制限)", d.max_chunks),
            ("instruct_ratio", "指示データ混合比", d.instruct_ratio),
            ("lora_r", "LoRAランク r", d.lora_r), ("lora_alpha", "LoRA alpha", d.lora_alpha),
            ("lora_dropout", "LoRA dropout", d.lora_dropout),
            ("learning_rate", "学習率", d.learning_rate), ("epochs", "エポック数", d.epochs),
            ("max_steps", "最大ステップ(0=エポック基準)", d.max_steps), ("grad_accum", "勾配蓄積(バッチ1固定)", d.grad_accum),
            ("save_every", "チェックポイント間隔(ステップ)", d.save_every),
        ]
        for i, (name, label, default) in enumerate(rows):
            r, c = divmod(i, 2)
            ttk.Label(f, text=label + ":").grid(row=r, column=c * 2, sticky="w", padx=(0, 6), pady=3)
            ttk.Entry(f, textvariable=self._var(name, default), width=12).grid(row=r, column=c * 2 + 1, sticky="w", padx=(0, 24))
        r = len(rows) // 2 + 1
        ttk.Label(f, text="LoRA対象:").grid(row=r, column=0, sticky="w")
        self._var("target_set", d.target_set)
        ttk.Combobox(f, textvariable=self.vars["target_set"], values=["attn", "all"], width=10, state="readonly").grid(row=r, column=1, sticky="w")
        ttk.Label(f, text="デバイス:").grid(row=r, column=2, sticky="w")
        self._var("device", d.device)
        ttk.Combobox(f, textvariable=self.vars["device"], values=["auto", "cuda", "cpu"], width=10, state="readonly").grid(row=r, column=3, sticky="w")
        self._var("export_merged", d.export_merged)
        ttk.Checkbutton(f, text="マージ済みGGUFも出力する", variable=self.vars["export_merged"]).grid(row=r + 1, column=0, columnspan=2, sticky="w", pady=8)
        ttk.Label(f, text="量子化:").grid(row=r + 1, column=2, sticky="w")
        self._var("quant_type", d.quant_type)
        ttk.Combobox(f, textvariable=self.vars["quant_type"], values=QUANT_TYPES, width=10, state="readonly").grid(row=r + 1, column=3, sticky="w")
        ttk.Button(f, text="既定値に戻す", command=self._reset_defaults).grid(row=r + 2, column=0, pady=10, sticky="w")
        ttk.Label(f, text="既定値は低メモリ(GTX1060 6GB)向けの保守的な設定です。", foreground="#555").grid(
            row=r + 3, column=0, columnspan=4, sticky="w")

    def _tab_run(self, nb: ttk.Notebook) -> None:
        f = ttk.Frame(nb, padding=10)
        nb.add(f, text="4. 実行")
        bar = ttk.Frame(f)
        bar.pack(fill="x")
        self.btn_env = ttk.Button(bar, text="環境チェック", command=self._env_check)
        self.btn_env.pack(side="left", padx=2)
        self.btn_setup = ttk.Button(bar, text="初回セットアップ(PyTorch導入)", command=self._run_setup)
        self.btn_setup.pack(side="left", padx=2)
        self.btn_start = ttk.Button(bar, text="学習開始", command=self._start)
        self.btn_start.pack(side="left", padx=12)
        self.btn_cancel = ttk.Button(bar, text="キャンセル", command=self._cancel, state="disabled")
        self.btn_cancel.pack(side="left", padx=2)
        self.progress = ttk.Progressbar(f, maximum=100)
        self.progress.pack(fill="x", pady=8)
        self.status = ttk.Label(f, text="待機中")
        self.status.pack(anchor="w")
        box = ttk.Frame(f)
        box.pack(fill="both", expand=True, pady=4)
        self.log = tk.Text(box, height=18, state="disabled", wrap="word")
        self.log.pack(side="left", fill="both", expand=True)
        sb = ttk.Scrollbar(box, command=self.log.yview)
        sb.pack(side="right", fill="y")
        self.log.config(yscrollcommand=sb.set)

    def _tab_result(self, nb: ttk.Notebook) -> None:
        f = ttk.Frame(nb, padding=10)
        nb.add(f, text="5. 結果")
        self.result_text = tk.Text(f, height=14, state="disabled", wrap="word")
        self.result_text.pack(fill="both", expand=True)
        bar = ttk.Frame(f)
        bar.pack(fill="x", pady=6)
        ttk.Button(bar, text="出力フォルダを開く", command=self._open_output).pack(side="left", padx=2)
        ttk.Label(f, text="使い方: llama-cli -m <元のGGUF> --lora <*-lora.gguf>  (マージ版は単体で利用可)",
                  foreground="#555").pack(anchor="w")

    # ---------- helpers ----------
    def _log(self, msg: str) -> None:
        self.log.config(state="normal")
        self.log.insert("end", msg + "\n")
        self.log.see("end")
        self.log.config(state="disabled")

    def _set_text(self, widget: tk.Text, text: str) -> None:
        widget.config(state="normal")
        widget.delete("1.0", "end")
        widget.insert("end", text)
        widget.config(state="disabled")

    def _add_files(self) -> None:
        for p in filedialog.askopenfilenames(title="小説ファイル", filetypes=[("テキスト/EPUB", "*.txt *.epub"), ("すべて", "*.*")]):
            self.data_list.insert("end", p)

    def _add_folder(self) -> None:
        p = filedialog.askdirectory(title="小説フォルダ")
        if p:
            self.data_list.insert("end", p)

    def _remove_selected(self) -> None:
        for i in reversed(self.data_list.curselection()):
            self.data_list.delete(i)

    def _reset_defaults(self) -> None:
        d = asdict(Settings())
        for k, v in self.vars.items():
            if k in d and k not in ("gguf_path", "work_dir", "output_dir", "run_name", "instruct_jsonl"):
                v.set(d[k])

    def collect_settings(self) -> Settings:
        s = Settings()
        for f in fields(Settings):
            if f.name in self.vars:
                try:
                    setattr(s, f.name, self.vars[f.name].get())
                except tk.TclError:
                    raise ValueError(f"設定値が不正です: {f.name}")
        s.data_paths = list(self.data_list.get(0, "end"))
        return s

    def _last_settings_path(self) -> Path:
        return paths.runtime_dir().parent / "last_settings.json"

    def _load_last_settings(self) -> None:
        try:
            s = Settings.from_json(self._last_settings_path())
        except Exception:
            return
        for k, v in self.vars.items():
            if hasattr(s, k):
                v.set(getattr(s, k))
        for p in s.data_paths:
            self.data_list.insert("end", p)

    # ---------- actions ----------
    def _first_run_check(self) -> None:
        bootstrap.refresh_source_pth()
        if paths.worker_python() is None:
            if messagebox.askyesno("初回セットアップ", "学習に必要なPyTorch等が未導入です。今すぐセットアップしますか?\n(数GBのダウンロードが発生します)"):
                self._run_setup()

    def _run_setup(self) -> None:
        self.nb.select(3)
        self._busy(True)
        self._log("初回セットアップを開始します...")

        def work() -> None:
            ok = bootstrap.setup_runtime(lambda m: self.msgq.put(("log", m)))
            self.msgq.put(("setup_done", ok))
        threading.Thread(target=work, daemon=True).start()

    def _inspect_model(self) -> None:
        path = self.vars["gguf_path"].get()
        if not path or paths.worker_python() is None:
            return
        self.model_info.config(text="モデルを確認中...")

        def work() -> None:
            try:
                r = runner.run_json(["inspect", path])
                lines = [f"アーキテクチャ: {r['arch']}  /  パラメータ数: 約{r['n_params'] / 1e9:.2f}B"]
                lines += [f"[{i['level']}] {i['message']}" for i in r["issues"] if i["level"] != "info"]
                self.msgq.put(("model_info", "\n".join(lines)))
            except Exception as e:
                self.msgq.put(("model_info", f"確認に失敗しました: {e}"))
        threading.Thread(target=work, daemon=True).start()

    def _env_check(self) -> None:
        if paths.worker_python() is None:
            messagebox.showwarning("環境チェック", "先に「初回セットアップ」を実行してください。")
            return
        self._log("環境チェック中...")

        def work() -> None:
            try:
                r = runner.run_json(["envcheck"])
                self.msgq.put(("log", f"torch={r['torch_version'] or '-'} GPU={r['gpu_name'] or '-'} "
                                      f"VRAM={r['vram_gb']}GB {r['gpu_sm']} CUDA={r['cuda_available']}"))
                for i in r["issues"]:
                    self.msgq.put(("log", f"[{i['level']}] {i['message']}"))
                if r["issues"] == []:
                    self.msgq.put(("log", "問題は見つかりませんでした。"))
            except Exception as e:
                self.msgq.put(("log", f"環境チェック失敗: {e}"))
        threading.Thread(target=work, daemon=True).start()

    def _busy(self, busy: bool) -> None:
        self.btn_start.config(state="disabled" if busy else "normal")
        self.btn_setup.config(state="disabled" if busy else "normal")
        self.btn_env.config(state="disabled" if busy else "normal")

    def _start(self) -> None:
        try:
            s = self.collect_settings()
        except ValueError as e:
            messagebox.showerror("設定エラー", str(e))
            return
        errs = s.validate()
        if errs:
            messagebox.showerror("設定エラー", "\n".join(errs))
            return
        if paths.worker_python() is None:
            messagebox.showwarning("未セットアップ", "先に「初回セットアップ」を実行してください。")
            return
        run_dir = s.run_dir()
        run_dir.mkdir(parents=True, exist_ok=True)
        sp = run_dir / "settings.json"
        s.to_json(sp)
        s.to_json(self._last_settings_path())
        self._busy(True)
        self.btn_cancel.config(state="normal")
        self.progress.config(value=0)
        self.nb.select(3)
        try:
            self.job = runner.TrainingJob(sp, run_dir / "CANCEL")
        except Exception as e:
            messagebox.showerror("起動失敗", str(e))
            self._busy(False)
            return
        self._log("学習プロセスを起動しました。")

    def _cancel(self) -> None:
        if self.job:
            self.job.cancel()
            self._log("キャンセルを要求しました。チェックポイントを保存して停止します...")
            self.btn_cancel.config(state="disabled")
            self._cancel_timer = self.after(90000, lambda j=self.job: self._force_kill(j))

    def _force_kill(self, job: "runner.TrainingJob") -> None:
        """Kill-timer callback: only acts if the same job is still the active one."""
        self._cancel_timer = None
        if self.job is job:
            job.kill()

    def _cancel_kill_timer(self) -> None:
        if self._cancel_timer is not None:
            self.after_cancel(self._cancel_timer)
            self._cancel_timer = None

    def _open_output(self) -> None:
        d = self.last_result.get("output_dir") or str(self.collect_settings().resolved_output_dir())
        if os.name == "nt":
            os.startfile(d)  # type: ignore[attr-defined]
        else:
            subprocess.Popen(["xdg-open", d])

    def _show_result(self, r: dict[str, Any]) -> None:
        self.last_result = r
        b, a = r.get("baseline_ppl"), r.get("final_ppl")
        lines = ["学習が完了しました。", ""]
        if b and a:
            lines.append(f"検証パープレキシティ: {b:.3f} -> {a:.3f}  ({'改善' if a < b else '悪化'}, {(a - b) / b * 100:+.1f}%)")
        lines += [f"ステップ: {r['steps']}/{r['total_steps']}  学習チャンク: {r['n_train']}  検証: {r['n_val']}  デバイス: {r['device']}",
                  f"最終loss: {r.get('final_loss')}", "", f"アダプターGGUF: {r['adapter_gguf']}"]
        if r.get("merged_gguf"):
            lines.append(f"マージ済みGGUF: {r['merged_gguf']}")
        lines.append(f"出力フォルダ: {r['output_dir']}")
        self._set_text(self.result_text, "\n".join(lines))
        self.nb.select(4)

    def _handle_event(self, ev: dict[str, Any]) -> None:
        t = ev.get("type")
        if t == "log":
            self._log(ev.get("msg", ""))
        elif t == "progress":
            tot = max(1, ev["total"])
            self.progress.config(value=100 * ev["step"] / tot)
            txt = f"{ev['stage']}: {ev['step']}/{ev['total']}"
            if "loss" in ev:
                txt += f"  loss={ev['loss']}  残り約{fmt_eta(ev.get('eta_sec', 0))}"
            self.status.config(text=txt)
        elif t == "result":
            self._show_result(ev)
        elif t == "error":
            messagebox.showerror("エラー", ev.get("msg", ""))
        elif t == "cancelled":
            self.status.config(text="キャンセルしました(再開可能)")
        elif t == "exit":
            self._cancel_kill_timer()
            self.job = None
            self._busy(False)
            self.btn_cancel.config(state="disabled")
            if ev.get("code") not in (0, 3):
                self.status.config(text=f"異常終了 (コード {ev.get('code')})")

    def _poll(self) -> None:
        try:
            while True:
                kind, val = self.msgq.get_nowait()
                if kind == "log":
                    self._log(val)
                elif kind == "model_info":
                    self.model_info.config(text=val)
                elif kind == "setup_done":
                    self._busy(False)
                    messagebox.showinfo("セットアップ", "完了しました。" if val else "失敗しました。ログを確認してください。")
        except queue.Empty:
            pass
        if self.job:
            try:
                for _ in range(200):
                    self._handle_event(self.job.events.get_nowait())
            except queue.Empty:
                pass
        self.after(150, self._poll)


def main() -> None:
    root = tk.Tk()
    root.title(TITLE)
    root.geometry("860x640")
    App(root)
    root.mainloop()


if __name__ == "__main__":
    main()
