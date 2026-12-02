# llama-server をこのPCの中だけで起動する（Windows用。※実機では未確認。フラグは使う版の `llama-server --help` で確かめること）
param(
  [Parameter(Mandatory=$true)][string]$Model,      # 例: D:\models\xxx.gguf（SSDに置く）
  [int]$Context = 8192,                            # 長いほど、メモリを使う（SSDから読み直しが増える）
  [int]$GpuLayers = 0                              # GTX 1060 6GB に載せる層の数。0=CPUのみ。増やして `localagent bench` で比べる
)
# 注意: --no-mmap と --mlock は付けない（付けるとモデル全体をメモリに載せようとして、載り切らないモデルは起動に失敗する）。
& llama-server.exe -m $Model -c $Context -ngl $GpuLayers --host 127.0.0.1 --port 8080
