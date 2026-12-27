# JP-Finetune

ローカルの量子化GGUFモデルに、日本語小説テキストでLoRA追加学習を行い、日本語力を強化するWindows向けデスクトップアプリです。
対象環境: Windows / Core i7-7700 / GTX 1060 6GB (Pascal, bf16なし) / RAM 16GB。遅くても動くことを優先しています。

## 流れ
1. GGUFモデルを選ぶ(Llama / Qwen2系。〜1.5B程度を推奨)
2. 小説(.txt / .epub、青空文庫のルビ・注記は自動除去、UTF-8/Shift_JIS/CP932自動判別)を追加。任意で指示データJSONLを混合
3. 設定(既定値は保守的: r=8, lr=1.5e-4, 1エポック, 最大系列長512, バッチ1+勾配蓄積16, fp16)
4. 学習開始(キャンセル可・チェックポイントから再開可)
5. 結果: 学習前後の検証パープレキシティ、`*-lora.gguf`(llama.cppの `--lora` で使用)、任意でマージ済み量子化GGUF

展開済みモデル・チェックポイント・一時ファイルはすべて「作業フォルダ」(既定 `C:\JPFinetuneWork`)に作られ、インストール先には書き込みません。

## インストール版の使い方
`JP-Finetune-Setup-x.y.z.exe` を実行 → 起動 → 初回セットアップ(PyTorch 2.6.0 cu126、失敗時cu118を自動導入。数GB)。
PyTorchは `%LOCALAPPDATA%\JPFinetune\runtime` に入ります。GTX1060(sm_61)非対応のPyTorchが入っている場合は「環境チェック」が警告し、再インストール手順を表示します。

## 開発・テスト(Linux/CPUで可)
```
pip install -r requirements-dev.txt
pytest tests                       # 純ロジック + E2E(GGUFが無ければE2Eはskip)
JPFT_TEST_GGUF=/path/q.gguf JPFT_VENDOR=/path/to/llama.cpp pytest tests/test_e2e.py
JPFT_TEST_MERGED=1 ... pytest tests/test_e2e.py -k merged   # マージ+量子化も検証
python run_gui.py                  # GUI起動(開発時は現在のPythonをワーカーに使用)
```
`JPFT_VENDOR` はllama.cppのスクリプト/バイナリの場所(既定: `vendor/llama.cpp`)。

## ビルド(Windows)
`packaging\build.ps1`(または GitHub Actions: `ci/build-windows.yml` を `.github/workflows/` へコピー)。
手順: `scripts/fetch_vendor.py` でllama.cppのconvertスクリプトと `llama-quantize.exe` を取得 → 埋め込みPython準備 → PyInstaller(`packaging/jpfinetune.spec`) → Inno Setup(`packaging/installer.iss`)。出力: `installer_out\JP-Finetune-Setup-*.exe`。

## 構成
- `jpft/gui.py` tkinterのGUI(標準ライブラリのみ。学習は別プロセス `jpft/worker.py` で実行)
- `jpft/pipeline.py` 環境チェック→データ整形→学習→エクスポート
- `jpft/textprep.py` / `dataset.py` 青空文庫除去・正規化・チャンク・重複除去・分割・指示データ混合
- `jpft/trainer.py` LoRA学習(fp16 AMP, gradient checkpointing, 再開可能チェックポイント)
- `jpft/export.py` アダプターGGUF変換・マージ・量子化
- `jpft/envcheck.py` GPU/VRAM/sm_61対応/モデルサイズ/アーキテクチャ検査
- `jpft/bootstrap.py` 初回セットアップ(Python + torch導入)
