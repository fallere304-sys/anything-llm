# JP-Finetune

ローカルの量子化GGUFモデルに、日本語小説テキストでLoRA追加学習を行い、日本語力を強化するWindows向けデスクトップアプリです。
対象環境: Windows / Core i7-7700 / GTX 1060 6GB (Pascal, bf16なし) / RAM 16GB。遅くても動くことを優先しています。

## 流れ
1. GGUFモデルを選ぶ(Llama / Qwen2系。〜1.5B程度を推奨)
2. 小説(.txt / .epub、青空文庫のルビ・注記は自動除去、UTF-8/Shift_JIS/CP932/EUC-JP自動判別、失敗時はcharset-normalizer)を追加。任意で指示データJSONL(instruction/output、prompt/response、messages、ShareGPT形式のconversations)を混合
3. 設定(既定値は保守的: r=8, lr=1.5e-4, 1エポック, 最大系列長512, バッチ1+勾配蓄積16, fp16)
4. 学習開始(キャンセル可・チェックポイントから再開可)
5. 結果: 学習前後の検証パープレキシティ、`*-lora.gguf`(llama.cppの `--lora` で使用)、任意でマージ済み量子化GGUF

展開済みモデル・チェックポイント・一時ファイルはすべて「作業フォルダ」(既定 `C:\JPFinetuneWork`)に作られ、インストール先には書き込みません。

## インストール版の使い方
`JP-Finetune-Setup-x.y.z.exe` を実行 → 起動 → 初回セットアップ(PyTorch 2.6.0 cu126、失敗時cu118を自動導入。数GB)。
PyTorchは `%LOCALAPPDATA%\JPFinetune\runtime` に入ります(pipキャッシュは使わずCドライブを圧迫しません)。導入後に `torch.cuda.get_arch_list()` でGPUのsmへの対応を検証し、非対応ならcu118へ切り替えます。NVIDIA GPUが無い場合はCPU版を導入します。インストール先を移動/再インストールしても、起動のたびにアプリのソース位置をランタイムへ書き直すため動作します。
学習中にlossがNaN/infになった場合、またはGradScalerが連続してステップをスキップした場合は、日本語のエラーで学習を中止します。GTX1060(sm_61)非対応のPyTorchが入っている場合は「環境チェック」が警告し、再インストール手順を表示します。

## 開発・テスト(Linux/CPUで可)
```
pip install -r requirements-dev.txt
pytest tests                       # 純ロジック + E2E(アダプターGGUF・マージ+量子化GGUFまで検証。GGUFが無ければE2Eはskip)
JPFT_TEST_GGUF=/path/q.gguf JPFT_VENDOR=/path/to/llama.cpp pytest tests/test_e2e.py
python run_gui.py                  # GUI起動(開発時は現在のPythonをワーカーに使用)
```
`JPFT_VENDOR` はllama.cppのスクリプト/バイナリの場所(既定: `vendor/llama.cpp`)。

## ビルド(Windows)
`packaging\build.ps1`(jp-finetuneフォルダで実行)。手順:
1. llama.cppのconvertスクリプトと `llama-quantize.exe` を取得: `python scripts/fetch_vendor.py`(または `ci/fetch_llama_cpp.ps1`。gh使用、cpu-x64が無いリリースではavx2アセットにフォールバック)
2. `ci/prepare_runtime.ps1` で埋め込みPython 3.11を作成(`import site`有効化とpipの導入をビルド時に実施。初回起動時のget-pip/パッチ処理は不要)
3. PyInstaller(`packaging/jpfinetune.spec`) → Inno Setup(`packaging/installer.iss`)。出力: `installer_out\JP-Finetune-Setup-*.exe`

### GitHub Actionsで使う場合
`ci/build-windows.yml` は `ci/` に置いてあるだけでは動きません。**リポジトリ直下の `.github/workflows/build-windows.yml` へコピー**してください。
このファイルは `jp-finetune/` サブフォルダ配下にアプリがある構成(`defaults.run.working-directory: jp-finetune` とパスフィルタ)を想定しています。jp-finetuneをリポジトリのルートにする場合は、`working-directory`・`jp-finetune/`のパス接頭辞・`paths:`を削除してください。

## 構成
- `jpft/gui.py` tkinterのGUI(標準ライブラリのみ。学習は別プロセス `jpft/worker.py` で実行)
- `jpft/pipeline.py` 環境チェック→データ整形→学習→エクスポート
- `jpft/textprep.py` / `dataset.py` 青空文庫除去・正規化・チャンク・重複除去・分割・指示データ混合
- `jpft/trainer.py` LoRA学習(fp16 AMP, gradient checkpointing, 再開可能チェックポイント)
- `jpft/export.py` アダプターGGUF変換・マージ・量子化
- `jpft/envcheck.py` GPU/VRAM/sm_61対応/モデルサイズ/アーキテクチャ検査
- `jpft/bootstrap.py` 初回セットアップ(同梱Pythonのコピー、torch導入とGPU対応検証、cu126→cu118→CPUフォールバック)
- `ci/` Windowsビルド用スクリプト(prepare_runtime.ps1, fetch_llama_cpp.ps1)とGitHub Actionsワークフロー
