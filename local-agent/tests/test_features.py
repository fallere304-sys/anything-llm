"""機能の検証: 常駐・記憶・頭脳（質の補強・接続・実測）・操作口・自己診断。"""

import json
import os
import tempfile
import time
import unittest
from datetime import datetime
from pathlib import Path

from helpers import Clock, Env, FakeLlamaServer, act, final


def at(y, mo, d, h, mi) -> float:
    return datetime(y, mo, d, h, mi).timestamp()


def fire(e) -> list[int]:
    """発火した仕事のうち、通常の依頼だけ（常に登録されている夜間整理は除く）。"""
    return [i for i in e.daemon.fire_schedules() if e.store.job(i)["kind"] == "task"]


class Scheduling(unittest.TestCase):  # M8
    def test_interval_fires_once_per_slot_even_after_restart(self):
        e = Env([])
        try:
            e.store.add_schedule("poll", "interval", "3600", "定期確認")
            self.assertEqual(len(fire(e)), 1)
            self.assertEqual(fire(e), [])  # 同じ時間内は発火しない。
            e.clock.advance(3601)
            self.assertEqual(len(fire(e)), 1)
        finally:
            e.close()

    def test_daily_catches_up_after_power_off_once(self):
        e = Env([])
        try:
            e.clock.t = at(2026, 12, 3, 9, 0)  # 3時を過ぎて起きた。電源が切れていた。
            e.store.add_schedule("morning", "daily", "03:00", "朝の確認")
            self.assertEqual(len(fire(e)), 1)  # 起きた後に1回。
            e.clock.advance(60)
            self.assertEqual(fire(e), [])  # 同じ日は二度目なし。
            e.clock.t = at(2026, 12, 4, 3, 5)
            self.assertEqual(len(fire(e)), 1)  # 翌日は発火。
        finally:
            e.close()

    def test_dedupe_survives_process_restart(self):
        """last_run が失われても、同じ回の仕事は二度作られない。"""
        e = Env([])
        try:
            e.clock.t = at(2026, 12, 3, 9, 0)
            e.store.add_schedule("morning", "daily", "03:00", "朝の確認")
            first = fire(e)
            e.store.db.execute("UPDATE schedules SET last_run=NULL WHERE name='morning'")  # 記録だけが戻った状況。
            self.assertEqual(fire(e), [])
            self.assertEqual(len(first), 1)
        finally:
            e.close()

    def test_file_watch_fires_on_change_only(self):
        e = Env([])
        try:
            f = e.cfg.files_dir / "watch.txt"
            f.write_text("v1")
            e.store.add_schedule("w", "file_changed", str(f), "変わったので見て")
            self.assertEqual(fire(e), [])  # 最初は基準を覚えるだけ。
            self.assertEqual(fire(e), [])
            f.write_text("v2")
            self.assertEqual(len(fire(e)), 1)
            self.assertEqual(fire(e), [])
        finally:
            e.close()

    def test_waiting_job_resumes_after_restart(self):
        """承認待ちのまま再起動 → 承認が来たら、続きから。"""
        e = Env([act("write_file", path="a.txt", content="N", overwrite=True)])
        try:
            e.file("a.txt").write_text("O")
            jid, _ = e.store.submit("上書き")
            e.agent.run_job(jid)
            e.store.recover()  # 再起動
            code = e.store.db.execute("SELECT code FROM approvals").fetchone()["code"]
            e.store.decide(code, True)
            e.llm.replies.append(final("終"))
            report = e.daemon.tick()
            self.assertEqual(report["ran"], (jid, "done"))
            self.assertEqual(e.file("a.txt").read_text(), "N")
        finally:
            e.close()


class MemoryTests(unittest.TestCase):  # M3
    def test_remember_recall_japanese(self):
        e = Env([])
        try:
            e.memory.remember("持ち主は毎週月曜に病棟の勉強会がある")
            e.memory.remember("好きな飲み物はほうじ茶")
            self.assertIn("ほうじ茶", e.memory.recall("飲み物は何が好き")[0])
        finally:
            e.close()

    def test_nightly_consolidation_with_llm_keeps_backup(self):
        e = Env([json.dumps({"memory": "# 記憶\n- 勉強会は毎週月曜\n- 飲み物はほうじ茶"}, ensure_ascii=False)])
        try:
            e.memory.main.write_text("# 記憶\n- 古い事実\n", encoding="utf-8")
            e.memory.remember("勉強会は毎週月曜")
            e.clock.t = at(2026, 12, 3, 4, 0)
            e.daemon.tick()  # 組み込みの夜間整理が発火して実行される。
            self.assertIn("ほうじ茶", e.memory.main.read_text(encoding="utf-8"))
            self.assertIn("古い事実", (e.memory.dir / "MEMORY.md.bak").read_text(encoding="utf-8"))
            self.assertFalse(e.memory.inbox.exists())
            self.assertTrue(list(e.memory.dir.glob("inbox.processed-*")))  # 元の記録は消さず別名で残る。
        finally:
            e.close()

    def test_consolidation_falls_back_when_llm_fails(self):
        class Down:
            def chat(self, *a, **k):
                raise RuntimeError("down")
        e = Env([])
        try:
            e.memory.remember("大事な事実A")
            r = e.memory.consolidate(Down())
            self.assertEqual(r["mode"], "append")
            self.assertIn("大事な事実A", e.memory.main.read_text(encoding="utf-8"))
        finally:
            e.close()

    def test_consolidation_rejects_secret_in_llm_output(self):
        e = Env([json.dumps({"memory": "password: hunter2 を覚える"})])
        try:
            e.memory.remember("普通の事実")
            r = e.memory.consolidate(e.llm)
            self.assertEqual(r["mode"], "append")  # 鍵らしい出力は採用しない。
            self.assertNotIn("hunter2", e.memory.main.read_text(encoding="utf-8"))
        finally:
            e.close()

    def test_corrupted_inbox_line_does_not_lose_others(self):
        e = Env([])
        try:
            e.memory.remember("残るべき事実")
            with e.memory.inbox.open("a", encoding="utf-8") as f:
                f.write("{壊れた行\n")
            self.assertEqual(e.memory.consolidate(None)["merged"], 1)
        finally:
            e.close()


class BrainBoost(unittest.TestCase):  # M2
    def test_extract_json_variants(self):
        from localagent.boost import extract_json
        self.assertEqual(extract_json('前置き ```json\n{"final": "a}b"}\n``` 後書き'), {"final": "a}b"})
        self.assertEqual(extract_json('{"tool":"x","args":{"n":{"m":1}}}'), {"tool": "x", "args": {"n": {"m": 1}}})
        self.assertIsNone(extract_json("JSONではない"))

    def test_verify_loop_revises_then_stops(self):
        from localagent.boost import verify_final
        from localagent.llm import FakeLLM
        llm = FakeLLM([json.dumps({"ok": False, "problems": "数値違い", "revised": "答えは22.5です"}, ensure_ascii=False),
                       json.dumps({"ok": True})])
        ans, fixed = verify_final(llm, "BMIは？", "答えは25です", rounds=3)
        self.assertEqual((ans, fixed), ("答えは22.5です", 1))
        self.assertEqual(len(llm.calls), 2)  # 直す必要がなくなった時点で止まる。

    def test_vote_picks_majority_ignoring_whitespace(self):
        from localagent.boost import vote_final
        self.assertEqual(vote_final(["22.5", "21", "22.5 ", "22.5"]), "22.5")

    def test_agent_applies_verification_to_final_answer(self):
        e = Env([final("BMIは25です"), json.dumps({"ok": False, "revised": "BMIは22.5です"}, ensure_ascii=False), json.dumps({"ok": True})], verify_rounds=2)
        try:
            jid, _ = e.store.submit("BMIを計算して")
            self.assertEqual(e.agent.run_job(jid), "done")
            self.assertIn("22.5", e.store.job(jid)["result"])
            self.assertIn("検証で1回修正", (e.cfg.outbox_dir / f"job-{jid}.md").read_text(encoding="utf-8"))
        finally:
            e.close()

    def test_agent_votes_when_configured(self):
        e = Env([final("A"), final("B"), final("B")], vote_samples=3)
        try:
            jid, _ = e.store.submit("選んで")
            e.agent.run_job(jid)
            self.assertEqual(e.store.job(jid)["result"], "B")
        finally:
            e.close()

    def test_bad_model_output_is_retried_then_fails_cleanly(self):
        e = Env(["えーと", "うーん", "わかりません"])
        try:
            jid, _ = e.store.submit("何か")
            self.assertEqual(e.agent.run_job(jid), "failed")
            self.assertIn("読み取れ", e.store.job(jid)["note"])
        finally:
            e.close()

    def test_unknown_tool_and_bad_args_are_reported_to_model_not_executed(self):
        e = Env([act("rm_rf", path="/"), act("write_file", path=""), final("終")])
        try:
            jid, _ = e.store.submit("試す")
            self.assertEqual(e.agent.run_job(jid), "done")
            states = [s["state"] for s in e.store.steps(jid)]
            self.assertEqual(states, ["error", "error"])
        finally:
            e.close()


class LlamaServerConnection(unittest.TestCase):  # M2: APIなし・SSD展開の接続
    def test_chat_and_timings_and_retry_while_model_loading(self):
        from localagent.llm import LlamaServerClient
        srv = FakeLlamaServer(["こんにちは"], fail_first=2)  # 読み込み中は失敗する想定。
        try:
            c = LlamaServerClient(srv.url, timeout=10, retries=4, backoff=0, sleep=lambda s: None)
            self.assertEqual(c.chat([{"role": "user", "content": "やあ"}]), "こんにちは")
            self.assertEqual(c.last_timings["predicted_per_second"], 0.5)
            self.assertTrue(c.wait_ready(max_wait=1, poll=0.1))
        finally:
            srv.close()

    def test_gives_up_with_clear_error(self):
        from localagent.llm import LLMUnavailable, LlamaServerClient
        c = LlamaServerClient("http://127.0.0.1:9", timeout=1, retries=2, backoff=0, sleep=lambda s: None)
        with self.assertRaises(LLMUnavailable):
            c.chat([{"role": "user", "content": "x"}])

    def test_bench_measures_and_estimates(self):
        from localagent import bench
        srv = FakeLlamaServer(["要約"])
        try:
            m = bench.measure(srv.url, prompt_words=100, gen_tokens=8, timeout=10)
            self.assertEqual((m["prefill_tok_per_sec"], m["decode_tok_per_sec"]), (8.0, 0.5))
            self.assertIn("時間", bench.estimate(m, steps=30))
            self.assertIn("見積もれません", bench.estimate({"wall_sec": 1}))  # 測れていなければ、見積もらない。
        finally:
            srv.close()


class CommandLine(unittest.TestCase):  # 操作口〜LLM〜道具〜成果物の通し
    def test_end_to_end_through_http_llm(self):
        from localagent import cli
        srv = FakeLlamaServer([act("write_file", path="memo.txt", content="買い物: 牛乳"), final("memo.txt に書きました")])
        with tempfile.TemporaryDirectory() as d:
            cfg = Path(d) / "c.json"
            cfg.write_text(json.dumps({"workspace": d, "llm_url": srv.url, "verify_rounds": 0}), encoding="utf-8")
            try:
                self.assertEqual(cli.main(["--config", str(cfg), "submit", "買い物メモを作って"]), 0)
                self.assertEqual(cli.main(["--config", str(cfg), "run", "--once"]), 0)
                self.assertEqual((Path(d) / "files" / "memo.txt").read_text(encoding="utf-8"), "買い物: 牛乳")
                self.assertIn("書きました", (Path(d) / "outbox" / "job-1.md").read_text(encoding="utf-8"))
                self.assertEqual(cli.main(["--config", str(cfg), "submit", "password=abc123 で入って"]), 2)  # 鍵入りは断る。
            finally:
                srv.close()

    def test_unknown_config_key_is_error(self):
        from localagent.config import Config
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "c.json"
            p.write_text(json.dumps({"workspace": d, "alow_domains": []}), encoding="utf-8")
            with self.assertRaises(ValueError):
                Config.load(p)


class DoctorAndPower(unittest.TestCase):
    def test_doctor_reports_unknowns_honestly(self):
        from localagent import doctor
        with tempfile.TemporaryDirectory() as d:
            from localagent.config import Config
            rows = doctor.run(Config(workspace=Path(d), llm_url="http://127.0.0.1:9"), model_path=None)
            states = {item: st for st, item, _ in rows}
            self.assertEqual(states["モデルファイル"], "?")  # 調べられない項目は「？」。
            self.assertIn("?", [st for st, item, _ in rows if "llama-server" in item])

    def test_doctor_predicts_ssd_streaming_when_model_exceeds_ram(self):
        from localagent import doctor
        from localagent.config import Config
        with tempfile.TemporaryDirectory() as d:
            model = Path(d) / "m.gguf"
            with model.open("wb") as f:
                f.truncate((doctor.ram_bytes() or 2**30) * 2)  # メモリの2倍の疎ファイル。
            rows = doctor.run(Config(workspace=Path(d)), model_path=str(model))
            self.assertTrue(any("SSDから読みながら" in item for _, item, _ in rows))

    def test_keep_awake_is_noop_off_windows(self):
        from localagent import power
        import sys
        if sys.platform != "win32":
            self.assertFalse(power.keep_awake())


if __name__ == "__main__":
    unittest.main()


class AuditTrail(unittest.TestCase):  # 安全性: 監査記録
    def test_audit_records_key_events_without_secrets(self):
        e = Env([act("write_file", path="a.txt", content="N", overwrite=True)])
        try:
            e.file("a.txt").write_text("O")
            jid, _ = e.store.submit("上書き password は別 token: abcdefgh")  # 直接store経由でも、保存時に伏せる。
            e.agent.run_job(jid)
            events = [r["event"] for r in e.store.db.execute("SELECT event FROM audit")]
            for need in ("submit", "status", "approval_requested"):
                self.assertIn(need, events)
            dump = json.dumps([dict(r) for r in e.store.db.execute("SELECT * FROM audit")], ensure_ascii=False)
            self.assertNotIn("abcdefgh", dump)
        finally:
            e.close()
