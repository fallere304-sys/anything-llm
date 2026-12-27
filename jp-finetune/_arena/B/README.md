# JP-Finetune

ローカルのGGUFモデルに、日本語の小説テキストでLoRAファインチューニングを行い、日本語力を強化するWindowsデスクトップアプリです。
対象環境: Windows / i7-7700 / GTX1060 6GB (Pascal, bf16なし) / RAM 16GB。遅くても動くことを重視しています。

## 使い方
1. インストーラー `JP-Finetune-Setup-x.y.z.exe` を実行(管理者権限不要)。
2. 初回のみ「初期セットアップ(PyTorch)」を押す。cu126版PyTorch(失敗時cu118)と依存パッケージをpipで導入します(数GB)。
3. 「環境チェック」でGPU・PyTorchのsm_61対応・VRAMを確認。
4. GGUFモデル(Llama系 / Qwen2・Qwen3系、1.5B以下推奨)を選択。
5. 小説ファイル(.txt / .epub / 青空文庫形式、Shift_JIS可)またはフォルダを追加。任意で指示データJSONL(`instruction/input/output`、`prompt/response`、`messages`形式)を指定すると、学習時に混ぜて指示追従性の低下を抑えます。
6. 設定(既定値: r=8, lr=1.5e-4, 1エポック, 系列長512, 勾配累積16)を確認し「学習開始」。キャンセルしても次回は途中から再開できます。
7. 完了後、出力フォルダに以下が出力されます。
   - `<モデル名>-jp-lora.gguf` : `llama-cli --lora` で使えるアダプターGGUF
   - `<モデル名>-jp-lora-peft/` : PEFT形式アダプター
   - `<モデル名>-jp-<量子化>.gguf` : 「マージ済みGGUFも出力」を選んだ場合
   - `report.txt` / `report.json` : 学習前後の検証perplexityなど

作業フォルダ(既定 `C:\JPFinetuneWork`)に一時ファイル・チェックポイント・中間ファイルを書き込みます。SSDのあるドライブを指定してください。

## 構成
- `jpft/gui.py` tkinterのGUI(重い処理はすべて別プロセス)
- `jpft/worker.py` / `jobrunner.py` 学習ワーカーとGUI間のJSONイベント通信、キャンセル
- `jpft/pipeline.py` 全体の流れ / `trainer.py` LoRA学習 / `dataset.py` `textprep.py` データ処理
- `jpft/envcheck.py` 環境・モデル適合チェック / `exporter.py` llama.cpp変換

## テスト(Linux CPUで可)
```
pip install -r requirements-dev.txt torch   # torchはCPU版でよい
python -m pytest -q -m "not e2e"            # 高速な純ロジックテスト
JPFT_TEST_GGUF=/path/q.gguf JPFT_LLAMACPP=/path/llama.cpp python -m pytest -q   # E2E含む
```
E2EはQwen2.5-0.5B Q4_K_MのGGUFとllama.cppチェックアウトが必要です(無ければskip)。

## ビルド(Windows)
`ci/build-windows.yml` を `.github/workflows/` に置くとGitHub Actions(windows-latest)でインストーラーが生成されます。手順:
1. `pyinstaller jp-finetune.spec` でランチャーexe(torch非同梱)を作成
2. `ci/prepare_runtime.ps1` で埋め込みPythonを配置、`ci/fetch_llama_cpp.ps1` でllama.cppを `vendor/llama.cpp` へ取得
3. `installer/jp-finetune.iss` をInno Setupでコンパイル

## 注意
- Windows側のビルド・実機GPU学習はこの開発環境では未検証です。
- 学習は系列長・LoRAランクを小さくするとVRAMを節約できます。
