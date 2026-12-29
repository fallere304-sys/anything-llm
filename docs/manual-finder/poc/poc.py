# 使い方: python3 poc.py <作業ディレクトリ S> <スレッド数> <埋め込みモデル.onnx>
#   必要: LibreOffice(soffice)、onnxruntime、tokenizers(1.0系)、pypdfium2、python-docx、numpy
#   S/poc/work は実行のたびに削除して作り直す。
#   モデル(Hugging Face から取得):
#     S/models/e5/tokenizer.json  ← intfloat/multilingual-e5-small の tokenizer.json
#     埋め込み int8 版             ← Xenova/multilingual-e5-small の onnx/model_quantized.onnx
#     S/models/rr/q.onnx, tokenizer.json ← hotchpotch/japanese-reranker-xsmall-v2 の onnx/model_qint8_avx2.onnx
# PoC: 合成マニュアル → PDF化(LibreOffice) → ページ単位抽出 → ハイブリッド検索
import sys, os, time, re, sqlite3, hashlib, subprocess, shutil, unicodedata, resource
import numpy as np, onnxruntime as ort, pypdfium2 as pdfium
from tokenizers import Tokenizer
from docx import Document
from docx.enum.text import WD_BREAK
S = sys.argv[1]; THREADS = int(sys.argv[2]); EMB = sys.argv[3]
W = f"{S}/poc/work"; shutil.rmtree(W, ignore_errors=True); os.makedirs(f"{W}/src"); os.makedirs(f"{W}/pdf")

M = {  # ファイル名: [ページごとの(見出し, 本文)]
"看護手順_輸液管理.docx": [
 ("点滴の準備","医師の指示を確認し、患者氏名、薬剤名、投与量、投与速度を指差し呼称で確認する。混注は清潔な作業台で行う。"),
 ("末梢静脈カテーテルの管理","刺入部の発赤、腫脹、疼痛を各勤務帯で観察する。末梢静脈カテーテルは72時間から96時間を目安に入れ替える。"),
 ("輸液ラインの交換","輸液セットと延長チューブは週2回、定められた曜日に交換する。脂肪乳剤を投与したラインは24時間以内に交換する。")],
"中心静脈カテーテル管理.odt": [
 ("挿入時の介助","マキシマルバリアプリコーションで実施する。滅菌ガウン、滅菌手袋、大型ドレープを準備する。"),
 ("ドレッシング交換","透明フィルムドレッシングは7日ごと、ガーゼは2日ごとに交換する。汚染や剥がれがあれば直ちに交換する。")],
"感染対策マニュアル.docx": [
 ("手指衛生","患者に触れる前、清潔操作の前、体液曝露の後、患者に触れた後、環境に触れた後に手指衛生を行う。"),
 ("個人防護具","手袋、エプロン、マスク、ゴーグルの順序を守って着脱する。"),
 ("針刺し事故発生時の対応","直ちに流水と石けんで洗浄し、責任者へ報告する。感染管理担当者に連絡し、採血を受ける。")],
"尿道留置カテーテル手順.docx": [
 ("挿入手順","滅菌操作で挿入し、尿の流出を確認してからバルーンを膨らませる。"),
 ("交換の目安","カテーテルは定期交換を行わず、閉塞や感染の徴候がある場合に交換する。採尿バッグは膀胱より低い位置に保つ。")],
"経管栄養マニュアル.odt": [
 ("投与前の確認","胃管の位置を確認し、上体を30度以上挙上する。"),
 ("物品の管理","栄養ボトルと投与ルートは24時間ごとに交換し、洗浄後は次亜塩素酸ナトリウムで消毒する。")],
"医療機器_輸液ポンプ操作.docx": [
 ("基本操作","ポンプに輸液セットを装着し、流量と予定量を設定する。開始前にクレンメを開放する。"),
 ("アラーム対応","閉塞アラームが鳴った場合はラインの屈曲、クレンメ、三方活栓の向きを確認する。")],
"防災マニュアル.docx": [
 ("火災発生時","初期消火を行い、非常ベルを押し、患者を避難誘導する。"),
 ("停電時","人工呼吸器と輸液ポンプのバッテリー残量を確認し、非常電源コンセントに差し替える。")],
}
QUERIES = [  # (質問, 正解ファイル, 正解ページ)
 ("点滴の交換日数について載っているマニュアルを教えて", "看護手順_輸液管理", {2,3}),
 ("点滴の針はいつ差し替える？", "看護手順_輸液管理", {2}),
 ("CVのテープって何日で張り替えるんだっけ", "中心静脈カテーテル管理", {2}),
 ("針を自分に刺しちゃった時どうすればいい", "感染対策マニュアル", {3}),
 ("バルーンはどのくらいで交換", "尿道留置カテーテル手順", {2}),
 ("ピーピー鳴って点滴が止まった", "医療機器_輸液ポンプ操作", {2}),
 ("電気が消えたら呼吸器はどうする", "防災マニュアル", {2}),
 ("胃ろうのチューブや容器の取り替え", "経管栄養マニュアル", {2}),
 ("手洗いのタイミング", "感染対策マニュアル", {1}),
 ("火事のときの動き方", "防災マニュアル", {1}),
]
def make(name, pages):
    d = Document()
    for i,(h,b) in enumerate(pages):
        d.add_heading(h, 1); p = d.add_paragraph(b)
        if i < len(pages)-1: p.add_run().add_break(WD_BREAK.PAGE)
    stem, ext = os.path.splitext(name)
    d.save(f"{W}/src/{stem}.docx")
    if ext == ".odt":
        subprocess.run(["soffice","--headless","--convert-to","odt","--outdir",f"{W}/src",f"{W}/src/{stem}.docx"],check=True,capture_output=True)
        os.remove(f"{W}/src/{stem}.docx")
for n,p in M.items(): make(n,p)

def convert(path):
    subprocess.run(["soffice","--headless","--convert-to","pdf","--outdir",f"{W}/pdf",path],check=True,capture_output=True)
    return f"{W}/pdf/{os.path.splitext(os.path.basename(path))[0]}.pdf"
def pages_of(pdf):
    d = pdfium.PdfDocument(pdf)
    return [re.sub(r"\s+","",unicodedata.normalize("NFKC", d[i].get_textpage().get_text_range())) for i in range(len(d))]

so = ort.SessionOptions(); so.intra_op_num_threads = THREADS; so.inter_op_num_threads = 1
def load(model, tok):
    t = Tokenizer.from_file(tok).compile()
    return ort.InferenceSession(model, so, providers=["CPUExecutionProvider"]), t
def run(sess, enc):  # 512トークンで切り詰め
    cut = lambda a: a if len(a)<=512 else a[:511]+a[-1:]
    f = {"input_ids":np.array([cut(enc.ids)]),"attention_mask":np.array([cut(enc.attention_mask)]),"token_type_ids":np.array([cut(enc.type_ids)])}
    return sess.run(None, {i.name:f[i.name] for i in sess.get_inputs()})[0]
es, et = load(EMB, f"{S}/models/e5/tokenizer.json")
def embed(text):
    v = run(es, et.encode(text))[0].mean(0); return (v/np.linalg.norm(v)).astype(np.float32)
rs, rt = load(f"{S}/models/rr/q.onnx", f"{S}/models/rr/tokenizer.json")

def grams(t):  # 文字2-gram (日本語の2文字語を検索できるようにする)
    t = re.sub(r"[\s、。,.?？!！()「」]","",unicodedata.normalize("NFKC",t)).lower()
    return [t[i:i+2] for i in range(len(t)-1)]
db = sqlite3.connect(":memory:")
db.execute("create virtual table f using fts5(g)")
rows, vec = [], []
t0 = time.time()
for f in sorted(os.listdir(f"{W}/src")): convert(f"{W}/src/{f}")
tconv = time.time()-t0
t0 = time.time()
for f in sorted(os.listdir(f"{W}/pdf")):
    for pno, text in enumerate(pages_of(f"{W}/pdf/{f}"), 1):
        stem = os.path.splitext(f)[0]; full = stem + " " + text
        rows.append((stem,pno,full)); db.execute("insert into f(rowid,g) values(?,?)",(len(rows)-1," ".join(grams(full))))
        vec.append(embed("passage: "+full))
tidx = time.time()-t0
V = np.stack(vec)
expect = sum(len(p) for p in M.values())
print(f"pages={len(rows)} (expected {expect})  convert {tconv:.1f}s / 7files, embed {tidx*1000/len(rows):.0f} ms/page")

def bm25(q):
    g = " OR ".join('"%s"'%x.replace('"','') for x in grams(q))
    return [r[0] for r in db.execute("select rowid from f where f match ? order by bm25(f) limit 20",(g,))]
def bm25k(q):  # 事後改善: 漢字・カタカナを含む2-gramのみ検索語にする
    g = " OR ".join('"%s"'%x for x in grams(q) if re.search(r"[一-龠ァ-ヶ]",x) and '"' not in x)
    return [r[0] for r in db.execute("select rowid from f where f match ? order by bm25(f) limit 20",(g,))] if g else []
def dense(q): return list(np.argsort(-(V @ embed("query: "+q)))[:20])
def rrf(*ls):
    s = {}
    for l in ls:
        for r,i in enumerate(l): s[int(i)] = s.get(int(i),0)+1/(60+r)
    return sorted(s, key=lambda i:-s[i])
def rerank(q):
    c = rrf(bm25(q), dense(q))[:10]
    sc = [run(rs, rt.encode((q, rows[i][2])))[0][0] for i in c]
    return [c[k] for k in np.argsort(-np.array(sc))]
for name, fn in [("BM25(2gram)",bm25),("埋め込み",dense),("併用(RRF)",lambda q: rrf(bm25(q),dense(q))),("併用+再ランク",rerank),("BM25改(漢字カナ)",bm25k),("併用改(埋め込み重視)",lambda q: rrf(dense(q),dense(q),bm25k(q)))]:
    h1=h3=h5=0; lat=[]; miss=[]
    for q,f,ps in QUERIES:
        t0=time.time(); res=fn(q); lat.append(time.time()-t0)
        hit=[rows[i][0]==f and rows[i][1] in ps for i in res[:3]]
        h1+=bool(hit[:1] and hit[0]); h3+=any(hit); h5+=any(rows[i][0]==f and rows[i][1] in ps for i in res[:5])
        if not (hit and hit[0]): miss.append((q, rows[res[0]][0], rows[res[0]][1]) if res else (q,None))
    print(f"{name}: top1 {h1}/10 top3 {h3}/10 top5 {h5}/10  avg {np.mean(lat)*1000:.0f} ms"); print("   miss1:", miss)

# 長いチャンク(約500字)の埋め込み時間と、5万チャンク総当たり時間
long = "".join(r[2] for r in rows)[:500]
embed("passage: "+long); t0=time.time(); [embed("passage: "+long) for _ in range(10)]; print(f"500字チャンク埋め込み {(time.time()-t0)*100:.0f} ms")
big = np.random.rand(50000,384).astype(np.float32); t0=time.time(); np.argsort(-(big@V[0]))[:20]; print(f"5万ベクトル総当たり {(time.time()-t0)*1000:.0f} ms")
t0=time.time(); [run(rs, rt.encode((QUERIES[0][0], long))) for _ in range(10)]; print(f"再ランク1件(500字) {(time.time()-t0)*100:.0f} ms")

# 差し替え: 中心静脈の1ページ目の前に1ページ挿入 → 再抽出し、ハッシュ一致分は埋め込み再利用
cache = {hashlib.sha256(r[2].encode()).hexdigest() for r in rows}
make("中心静脈カテーテル管理.odt", [("改訂履歴","2026年改訂。ドレッシング交換の記載を見直した。")] + M["中心静脈カテーテル管理.odt"])
new = pages_of(convert(f"{W}/src/中心静脈カテーテル管理.odt"))
reuse = sum(hashlib.sha256(("中心静脈カテーテル管理 "+t).encode()).hexdigest() in cache for t in new)
print(f"差し替え後 {len(new)}ページ, 埋め込み再利用 {reuse}, 新規 {len(new)-reuse}; 'ドレッシング'の新ページ番号 {[i+1 for i,t in enumerate(new) if 'ガーゼは2日' in t]}")
print(f"ピークRSS(Python込) {resource.getrusage(resource.RUSAGE_SELF).ru_maxrss/1024:.0f} MB")
c=sqlite3.connect(":memory:"); c.execute("create virtual table t using fts5(x, tokenize='trigram')"); c.execute("insert into t values('点滴の交換は週2回')")
print("trigram 2文字'点滴' hit:", c.execute("select count(*) from t where t match '点滴'").fetchone()[0], " 3文字'点滴の':", c.execute("select count(*) from t where t match '点滴の'").fetchone()[0])
