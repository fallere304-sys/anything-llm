# local-agent — ローカルLLMを頭脳にした常駐エージェント

GTX 1060 6GB のPCで、**API なし・速度は問わない・質を優先**で動かす、Muse 風の個人エージェント。標準ライブラリのみ（ブラウザ操作の Playwright は任意）。

- **頭脳**: llama.cpp の `llama-server`（自分のPC内だけ）。モデルはSSDに置き、メモリに載り切らない分はSSDから読む（mmap）。
- **常駐**: 永続キュー（SQLite）、定期・毎日・ファイル変更の起動、承認待ちのまま再起動しても続きから、強制終了後も二重に実行しない。
- **記憶**: Markdown。夜間に整理（元の記録は別名で残す）。
- **安全**: 取り消せない操作は承認が必要（単回・期限つき・内容と画面に紐づく）。外から読んだ文章は命令として扱わない。鍵はモデル・記録・通知に出さない。
- **質の補強**: 最終回答の批評→修正、多数決。

結果と採点は `docs/MATCH_REPORT.md`、基準は `docs/CRITERIA.md`。

## 使えるようにする手順（Windows）※実機では未確認

1. Python 3.10 以上を入れる。
2. llama.cpp（`llama-server.exe`）を入れ、モデル(.gguf)を SSD に置く。
3. 設定を書く（例）:
   ```json
   {"workspace": "D:\\localagent\\data", "llm_url": "http://127.0.0.1:8080", "verify_rounds": 1}
   ```
4. `scripts/start-llama.ps1 -Model D:\models\xxx.gguf` で頭脳を起動（モデル読み込みは数分かかることがある）。
5. `python -m localagent --config 設定.json doctor --model D:\models\xxx.gguf` で診断。
6. `python -m localagent --config 設定.json bench` で **実測**（トークン/秒、1依頼の所要時間の目安）。
7. `python -m localagent --config 設定.json run` で常駐。依頼は `submit "…"`。承認は `approve 符号`。

（`PYTHONPATH=src` が要る。常駐は `scripts/register-task.ps1` でログオン時に自動起動できる。）

## メール（任意）

`mail_owner`（持ち主のアドレス）と `mail_bot`（専用Gmail）を設定し、アプリパスワードを環境変数 `LOCALAGENT_SECRET_GMAIL_APP_PASSWORD` に置く。持ち主からのメールだけを依頼として受け、承認は返信の**1行目**に「承認 ○○○○○○○○」と書く。形を間違えても却下にはならず、書き方が返ってくる。**実Gmailでは未確認。**

## 限界（正直に）

- GTX 1060・実モデルでの速度は**未測定**。SSD展開の大型モデルは、1トークンが数秒かかる見込み（推定）。`bench` で確かめること。
- Windowsのアプリ操作（UIA）は**未実装**。ブラウザ操作は Chromium で試験済み。音声・画像生成・カレンダー連携は無い。
- 停電・電源断の間は動かない。再開できるだけ。
- 頭脳が小さいほど、検証ループでは直せない誤りが残る。
