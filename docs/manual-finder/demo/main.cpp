// マニュアル検索デモ (Windows 10 x64)。実演用の最小版。
// ホストPC(ループバック接続)は管理画面、同じネットワークの別PCはチャット画面と検索だけ。
#include <winsock2.h>
#include <windows.h>
#include <shellapi.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <map>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include <httplib.h>
#include <nlohmann/json.hpp>
#include <fpdfview.h>
#include <fpdf_text.h>
#include <onnxruntime_cxx_api.h>
#include <sentencepiece_processor.h>

namespace fs = std::filesystem;
using json = nlohmann::json;

static std::wstring wide(const std::string& s) {
  if (s.empty()) return {};
  int n = MultiByteToWideChar(CP_UTF8, 0, s.data(), (int)s.size(), nullptr, 0);
  std::wstring w(n, 0);
  MultiByteToWideChar(CP_UTF8, 0, s.data(), (int)s.size(), w.data(), n);
  return w;
}
static std::string utf8(const std::wstring& w) {
  if (w.empty()) return {};
  int n = WideCharToMultiByte(CP_UTF8, 0, w.data(), (int)w.size(), nullptr, 0, nullptr, nullptr);
  std::string s(n, 0);
  WideCharToMultiByte(CP_UTF8, 0, w.data(), (int)w.size(), s.data(), n, nullptr, nullptr);
  return s;
}
static std::string readFile(const fs::path& p) {
  std::ifstream f(p, std::ios::binary);
  if (!f) return {};
  std::ostringstream o;
  o << f.rdbuf();
  return o.str();
}

// NFKC 正規化して空白類を除く (PDF抽出テキストの揺れを吸収する)
static std::wstring normalize(const std::wstring& in) {
  std::wstring src;
  for (wchar_t c : in)
    if (c >= 0x20 && c != 0xFFFE && c != 0xFFFF) src += c;
  if (src.empty()) return src;
  std::wstring out = src;
  int n = NormalizeString(NormalizationKC, src.data(), (int)src.size(), nullptr, 0);
  if (n > 0) {
    std::wstring buf(n, 0);
    n = NormalizeString(NormalizationKC, src.data(), (int)src.size(), buf.data(), n);
    if (n > 0) out = buf.substr(0, n);
  }
  std::wstring r;
  for (wchar_t c : out)
    if (c != L' ' && c != 0x3000 && c != 0xAD) r += c;
  return r;
}

// ---- 埋め込みモデル (multilingual-e5-small) ----
struct Embedder {
  Ort::Env env{ORT_LOGGING_LEVEL_ERROR, "mf"};
  sentencepiece::SentencePieceProcessor sp;
  std::unique_ptr<Ort::Session> session;
  std::mutex mu;

  void load(const fs::path& dir) {
    std::string model = readFile(dir / L"spm.model");
    if (model.empty() || !sp.LoadFromSerializedProto(model).ok())
      throw std::runtime_error("model\\spm.model を読み込めません");
    Ort::SessionOptions o;
    o.SetIntraOpNumThreads(std::max(1u, std::min(4u, std::thread::hardware_concurrency())));
    session = std::make_unique<Ort::Session>(env, (dir / L"model.onnx").c_str(), o);
  }

  std::vector<float> run(const std::string& text) {
    std::vector<int> pieces;
    sp.Encode(text, &pieces);
    if (pieces.size() > 510) pieces.resize(510);
    // XLM-R の語彙番号は SentencePiece +1。<s>=0, </s>=2, <unk>=3
    std::vector<int64_t> ids{0};
    for (int p : pieces) ids.push_back(p == 0 ? 3 : p + 1);
    ids.push_back(2);
    std::vector<int64_t> mask(ids.size(), 1), types(ids.size(), 0);

    std::lock_guard<std::mutex> lock(mu);
    auto mem = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
    int64_t shape[2] = {1, (int64_t)ids.size()};
    const char* names[] = {"input_ids", "attention_mask", "token_type_ids"};
    std::vector<int64_t>* data[] = {&ids, &mask, &types};
    size_t inputs = session->GetInputCount();
    std::vector<Ort::Value> values;
    for (size_t i = 0; i < inputs && i < 3; i++)
      values.push_back(Ort::Value::CreateTensor<int64_t>(mem, data[i]->data(), data[i]->size(), shape, 2));
    const char* outName[] = {"last_hidden_state"};
    auto out = session->Run(Ort::RunOptions{nullptr}, names, values.data(), values.size(), outName, 1);
    auto dims = out[0].GetTensorTypeAndShapeInfo().GetShape();
    size_t len = (size_t)dims[1], dim = (size_t)dims[2];
    const float* h = out[0].GetTensorData<float>();
    std::vector<float> v(dim, 0.f);
    for (size_t t = 0; t < len; t++)
      for (size_t d = 0; d < dim; d++) v[d] += h[t * dim + d];
    float norm = 0;
    for (float x : v) norm += x * x;
    norm = std::sqrt(norm);
    for (float& x : v) x /= norm;
    return v;
  }
};

struct Page {
  int number;
  std::vector<std::vector<float>> vectors;
};
struct Doc {
  std::string path, name;
  uint64_t size = 0;
  int64_t mtime = 0;
  std::vector<Page> pages;
};

static Embedder g_embedder;
static std::mutex g_mu;
static std::map<std::string, Doc> g_docs;
static std::string g_folder, g_status = "フォルダを指定して「読み込む」を押してください";
static std::vector<std::string> g_errors;
static bool g_busy = false;
static fs::path g_appDir, g_dataDir;

static void setStatus(const std::string& s) {
  std::lock_guard<std::mutex> lock(g_mu);
  g_status = s;
}

static fs::path findSoffice() {
  std::vector<fs::path> c{g_appDir / L"LibreOffice\\program\\soffice.exe"};
  for (const wchar_t* var : {L"ProgramFiles", L"ProgramFiles(x86)", L"ProgramW6432"}) {
    wchar_t buf[MAX_PATH];
    if (GetEnvironmentVariableW(var, buf, MAX_PATH))
      c.push_back(fs::path(buf) / L"LibreOffice\\program\\soffice.exe");
  }
  for (auto& p : c)
    if (fs::exists(p)) return p;
  return {};
}

// 接続元で判定する。ヘッダー(X-Forwarded-For 等)は信用しない。
static bool isHost(const httplib::Request& req) {
  const std::string& a = req.remote_addr;
  return a == "::1" || a.rfind("127.", 0) == 0 || a.rfind("::ffff:127.", 0) == 0;
}

static std::string lanUrl(int port) {
  wchar_t name[256];
  DWORD n = 256;
  if (!GetComputerNameExW(ComputerNamePhysicalDnsHostname, name, &n)) return {};
  return "http://" + utf8(name) + ":" + std::to_string(port) + "/";
}

// 原本は読むだけ。作業フォルダの英数字名コピーを LibreOffice で PDF にする。
static fs::path toPdf(const fs::path& src) {
  fs::path soffice = findSoffice();
  if (soffice.empty()) throw std::runtime_error("LibreOffice が見つかりません");
  fs::path work = g_dataDir / L"work";
  fs::create_directories(work);
  fs::path copy = work / (L"input" + src.extension().wstring());
  fs::path pdf = work / L"input.pdf";
  fs::remove(copy);
  fs::remove(pdf);
  fs::copy_file(src, copy);
  std::wstring profile = (g_dataDir / L"lo-profile").wstring();
  std::replace(profile.begin(), profile.end(), L'\\', L'/');
  std::wstring url = L"file:///";
  for (unsigned char ch : utf8(profile)) {
    if (isalnum(ch) || strchr("/:-_.~", ch)) url += (wchar_t)ch;
    else {
      wchar_t hex[4];
      swprintf(hex, 4, L"%%%02X", ch);
      url += hex;
    }
  }
  std::wstring cmd = L"\"" + soffice.wstring() + L"\" -env:UserInstallation=" + url +
                     L" --headless --norestore --convert-to pdf --outdir \"" + work.wstring() +
                     L"\" \"" + copy.wstring() + L"\"";
  STARTUPINFOW si{};
  si.cb = sizeof(si);
  PROCESS_INFORMATION pi{};
  if (!CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi))
    throw std::runtime_error("LibreOffice を起動できません");
  if (WaitForSingleObject(pi.hProcess, 300000) != WAIT_OBJECT_0) TerminateProcess(pi.hProcess, 1);
  CloseHandle(pi.hProcess);
  CloseHandle(pi.hThread);
  if (!fs::exists(pdf)) throw std::runtime_error("PDFへの変換に失敗しました");
  return pdf;
}

static std::vector<std::wstring> pageTexts(const fs::path& pdf) {
  std::string bytes = readFile(pdf);
  FPDF_DOCUMENT doc = FPDF_LoadMemDocument64(bytes.data(), bytes.size(), nullptr);
  if (!doc) throw std::runtime_error("PDFを開けません");
  std::vector<std::wstring> out;
  for (int i = 0; i < FPDF_GetPageCount(doc); i++) {
    std::wstring text;
    if (FPDF_PAGE page = FPDF_LoadPage(doc, i)) {
      if (FPDF_TEXTPAGE tp = FPDFText_LoadPage(page)) {
        int n = FPDFText_CountChars(tp);
        if (n > 0) {
          std::vector<unsigned short> buf(n * 2 + 1);
          int got = FPDFText_GetText(tp, 0, n, buf.data());
          if (got > 1) text.assign(buf.begin(), buf.begin() + got - 1);
        }
        FPDFText_ClosePage(tp);
      }
      FPDF_ClosePage(page);
    }
    out.push_back(normalize(text));
  }
  FPDF_CloseDocument(doc);
  return out;
}

static Doc buildDoc(const fs::path& p) {
  Doc d;
  d.path = utf8(p.wstring());
  d.name = utf8(p.filename().wstring());
  std::wstring ext = p.extension().wstring();
  for (auto& c : ext) c = towlower(c);
  auto texts = pageTexts(ext == L".pdf" ? p : toPdf(p));
  std::string stem = utf8(p.stem().wstring());
  for (size_t i = 0; i < texts.size(); i++) {
    const std::wstring& t = texts[i];
    if (t.empty()) continue;
    Page page{(int)i + 1, {}};
    for (size_t at = 0; at < t.size(); at += 350) {  // 約400字、50字重ねて分割
      size_t len = std::min<size_t>(400, t.size() - at);
      page.vectors.push_back(g_embedder.run("passage: " + stem + " " + utf8(t.substr(at, len))));
      if (at + len >= t.size()) break;
    }
    d.pages.push_back(std::move(page));
  }
  return d;
}

// フォルダを走査し、追加・変更されたファイルだけを読み直す。消えたファイルは索引から外れる。
static void indexFolder(std::string folder) {
  std::map<std::string, Doc> old, next;
  {
    std::lock_guard<std::mutex> lock(g_mu);
    if (folder == g_folder) old = g_docs;
  }
  std::vector<std::string> errors;
  try {
    std::vector<fs::path> files;
    auto opts = fs::directory_options::skip_permission_denied;
    for (auto& e : fs::recursive_directory_iterator(fs::path(wide(folder)), opts)) {
      if (!e.is_regular_file()) continue;
      std::wstring name = e.path().filename().wstring(), ext = e.path().extension().wstring();
      for (auto& c : ext) c = towlower(c);
      if (name.rfind(L"~$", 0) == 0 || name.rfind(L".~lock", 0) == 0) continue;
      if (ext == L".docx" || ext == L".doc" || ext == L".odt" || ext == L".pdf") files.push_back(e.path());
    }
    for (size_t i = 0; i < files.size(); i++) {
      std::string key = utf8(files[i].wstring());
      setStatus("読み込み中 " + std::to_string(i + 1) + "/" + std::to_string(files.size()) + " : " +
                utf8(files[i].filename().wstring()));
      try {
        uint64_t size = fs::file_size(files[i]);
        int64_t mtime = fs::last_write_time(files[i]).time_since_epoch().count();
        auto it = old.find(key);
        if (it != old.end() && it->second.size == size && it->second.mtime == mtime) {
          next[key] = it->second;
          continue;
        }
        Doc d = buildDoc(files[i]);
        d.size = size;
        d.mtime = mtime;
        if (d.pages.empty()) errors.push_back(d.name + " : 文字を取り出せません(画像のみの可能性)");
        next[key] = std::move(d);
      } catch (const std::exception& e) {
        errors.push_back(utf8(files[i].filename().wstring()) + " : " + e.what());
      }
    }
    size_t pages = 0;
    for (auto& [k, d] : next) pages += d.pages.size();
    std::lock_guard<std::mutex> lock(g_mu);
    g_docs = std::move(next);
    g_folder = folder;
    g_errors = errors;
    std::ofstream(g_dataDir / L"folder.txt", std::ios::binary) << folder;  // 次回起動時に読み直す
    g_status = "読み込み完了: " + std::to_string(g_docs.size()) + "ファイル / " + std::to_string(pages) + "ページ";
    g_busy = false;
  } catch (const std::exception& e) {
    std::lock_guard<std::mutex> lock(g_mu);
    g_status = std::string("フォルダを読めません: ") + e.what();
    g_busy = false;
  }
}

static void startIndex(const std::string& folder) {
  std::lock_guard<std::mutex> lock(g_mu);
  if (folder.empty() || g_busy) return;
  g_busy = true;
  g_status = "読み込みを開始します";
  std::thread(indexFolder, folder).detach();
}

static json search(const std::string& question) {
  auto q = g_embedder.run("query: " + utf8(normalize(wide(question))));
  struct Hit {
    float score;
    const Doc* doc;
    int page;
  };
  std::lock_guard<std::mutex> lock(g_mu);
  std::vector<Hit> hits;
  for (auto& [k, d] : g_docs)
    for (auto& p : d.pages) {
      float best = -1;
      for (auto& v : p.vectors) {
        float s = 0;
        for (size_t i = 0; i < v.size(); i++) s += v[i] * q[i];
        best = std::max(best, s);
      }
      hits.push_back({best, &d, p.number});
    }
  std::sort(hits.begin(), hits.end(), [](const Hit& a, const Hit& b) { return a.score > b.score; });
  json out = json::array();
  for (size_t i = 0; i < hits.size() && i < 5; i++)
    out.push_back({{"name", hits[i].doc->name}, {"path", hits[i].doc->path}, {"page", hits[i].page}});
  return out;
}

int wmain(int argc, wchar_t** argv) {
  SetConsoleOutputCP(CP_UTF8);
  wchar_t self[MAX_PATH], local[MAX_PATH];
  GetModuleFileNameW(nullptr, self, MAX_PATH);
  g_appDir = fs::path(self).parent_path();
  if (!GetEnvironmentVariableW(L"LOCALAPPDATA", local, MAX_PATH)) GetTempPathW(MAX_PATH, local);
  g_dataDir = fs::path(local) / L"ManualFinderDemo";
  int port = 8765;
  bool openBrowser = true;
  for (int i = 1; i < argc; i++)
    if (std::wstring(argv[i]) == L"--no-browser") openBrowser = false;

  try {
    fs::create_directories(g_dataDir);
    FPDF_InitLibrary();
    g_embedder.load(g_appDir / L"model");
  } catch (const std::exception& e) {
    printf("起動できません: %s\nEnterで終了します\n", e.what());
    getchar();
    return 1;
  }

  httplib::Server svr;
  svr.set_payload_max_length(16 * 1024);
  // ホストPCのブラウザ経由で他サイトから操作されないよう Host を確認する。POST は JSON のみ受け付ける。
  svr.set_pre_routing_handler([port](const httplib::Request& req, httplib::Response& res) {
    std::string host = req.get_header_value("Host"), p = ":" + std::to_string(port);
    bool ok = !isHost(req) || host == "127.0.0.1" + p || host == "localhost" + p;
    if (req.method == "POST") ok = ok && req.get_header_value("Content-Type").rfind("application/json", 0) == 0;
    if (ok) return httplib::Server::HandlerResponse::Unhandled;
    res.status = 403;
    return httplib::Server::HandlerResponse::Handled;
  });
  svr.Get("/", [](const httplib::Request& req, httplib::Response& res) {
    res.set_content(readFile(g_appDir / (isHost(req) ? L"index.html" : L"chat.html")), "text/html; charset=utf-8");
  });
  svr.Get("/chat", [](const httplib::Request&, httplib::Response& res) {
    res.set_content(readFile(g_appDir / L"chat.html"), "text/html; charset=utf-8");
  });
  svr.Get("/api/status", [port](const httplib::Request& req, httplib::Response& res) {
    std::lock_guard<std::mutex> lock(g_mu);
    // 別PCには、使える状態かどうかだけを返す(フォルダ名やエラー内容は返さない)
    json j{{"ready", !g_docs.empty()}, {"busy", g_busy}};
    if (isHost(req)) {
      j["status"] = g_status;
      j["folder"] = g_folder;
      j["errors"] = g_errors;
      j["lanUrl"] = lanUrl(port);
    }
    res.set_content(j.dump(-1, ' ', false, json::error_handler_t::replace), "application/json");
  });
  svr.Post("/api/index", [](const httplib::Request& req, httplib::Response& res) {
    if (!isHost(req)) {
      res.status = 403;
      return;
    }
    json j = json::parse(req.body, nullptr, false);
    std::string folder = j.is_object() ? j.value("folder", "") : "";
    while (!folder.empty() && (folder.front() == '"' || folder.front() == ' ')) folder.erase(0, 1);
    while (!folder.empty() && (folder.back() == '"' || folder.back() == ' ')) folder.pop_back();
    startIndex(folder);
    res.set_content("{}", "application/json");
  });
  svr.Post("/api/search", [](const httplib::Request& req, httplib::Response& res) {
    json j = json::parse(req.body, nullptr, false);
    std::string q = j.is_object() ? j.value("q", "") : "";
    json out = q.empty() ? json::array() : search(q);
    res.set_content(out.dump(-1, ' ', false, json::error_handler_t::replace), "application/json");
  });

  if (!svr.bind_to_port("0.0.0.0", port)) {
    printf("ポート %d が使用中です。すでに起動していないか確認してください。\nEnterで終了します\n", port);
    getchar();
    return 1;
  }
  std::string url = "http://127.0.0.1:" + std::to_string(port) + "/";
  printf("起動しました。\n  このPC(管理画面): %s\n  別のPC(チャット): %s\nこの黒い画面を閉じると終了します。\n",
         url.c_str(), lanUrl(port).c_str());
  startIndex(readFile(g_dataDir / L"folder.txt"));
  fflush(stdout);
  if (openBrowser) ShellExecuteA(nullptr, "open", url.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
  svr.listen_after_bind();
  return 0;
}
