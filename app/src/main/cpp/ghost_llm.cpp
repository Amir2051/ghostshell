// JNI bridge: runs a GGUF chat model (Qwen3-1.7B) on the tablet with llama.cpp.
#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <mutex>
#include <string>
#include <vector>
#include "llama.h"

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "GhostLLM", __VA_ARGS__)

static llama_model *g_model = nullptr;
static llama_context *g_ctx = nullptr;
static std::atomic<bool> g_stop{false};
static std::mutex g_mu;
// Tokens currently held in the KV cache, so a new prompt only decodes what changed.
static std::vector<llama_token> g_cached;

// Length of the longest prefix of s made of complete UTF-8 sequences.
static size_t utf8_complete(const std::string &s) {
    size_t i = 0, ok = 0;
    while (i < s.size()) {
        unsigned char c = s[i];
        size_t n = c < 0x80 ? 1 : (c >> 5) == 6 ? 2 : (c >> 4) == 14 ? 3 : (c >> 3) == 30 ? 4 : 1;
        if (i + n > s.size()) break;
        i += n;
        ok = i;
    }
    return ok;
}

static void free_all() {
    g_cached.clear();
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_ghost_launcher_LocalLlm_nativeLoad(JNIEnv *env, jobject, jstring jpath, jint nCtx, jint nThreads) {
    std::lock_guard<std::mutex> lk(g_mu);
    free_all();
    static bool backend = false;
    if (!backend) { llama_backend_init(); backend = true; }

    const char *path = env->GetStringUTFChars(jpath, nullptr);
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    g_model = llama_model_load_from_file(path, mp);
    env->ReleaseStringUTFChars(jpath, path);
    if (!g_model) { LOG("model load failed"); return JNI_FALSE; }

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = nCtx;
    cp.n_batch = 256;
    cp.n_ubatch = 256;
    cp.n_threads = nThreads;
    cp.n_threads_batch = nThreads;
    g_ctx = llama_init_from_model(g_model, cp);
    if (!g_ctx) { LOG("context init failed"); free_all(); return JNI_FALSE; }
    LOG("model loaded, ctx=%d threads=%d", nCtx, nThreads);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_ghost_launcher_LocalLlm_nativeUnload(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lk(g_mu);
    free_all();
}

extern "C" JNIEXPORT void JNICALL
Java_dev_ghost_launcher_LocalLlm_nativeStop(JNIEnv *, jobject) { g_stop = true; }

// Returns the full reply as UTF-8 bytes (null on error); streams pieces to sink.onPiece(byte[]).
extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_ghost_launcher_LocalLlm_nativeGenerate(JNIEnv *env, jobject, jobjectArray jroles,
                                               jobjectArray jcontents, jint maxTokens,
                                               jfloat temp, jobject sink) {
    std::lock_guard<std::mutex> lk(g_mu);
    if (!g_model || !g_ctx) return nullptr;
    g_stop = false;

    const int n = env->GetArrayLength(jroles);
    std::vector<std::string> roles(n), contents(n);
    std::vector<llama_chat_message> msgs(n);
    for (int i = 0; i < n; i++) {
        auto r = (jstring) env->GetObjectArrayElement(jroles, i);
        auto c = (jstring) env->GetObjectArrayElement(jcontents, i);
        const char *rs = env->GetStringUTFChars(r, nullptr);
        const char *cs = env->GetStringUTFChars(c, nullptr);
        roles[i] = rs; contents[i] = cs;
        env->ReleaseStringUTFChars(r, rs); env->ReleaseStringUTFChars(c, cs);
        env->DeleteLocalRef(r); env->DeleteLocalRef(c);
    }
    for (int i = 0; i < n; i++) msgs[i] = {roles[i].c_str(), contents[i].c_str()};

    const char *tmpl = llama_model_chat_template(g_model, nullptr);
    std::vector<char> buf(16384);
    int len = llama_chat_apply_template(tmpl, msgs.data(), n, true, buf.data(), (int) buf.size());
    if (len > (int) buf.size()) {
        buf.resize(len);
        len = llama_chat_apply_template(tmpl, msgs.data(), n, true, buf.data(), (int) buf.size());
    }
    if (len < 0) { LOG("chat template failed"); return nullptr; }
    std::string prompt(buf.data(), len);

    const llama_vocab *vocab = llama_model_get_vocab(g_model);
    int nTok = -llama_tokenize(vocab, prompt.c_str(), (int) prompt.size(), nullptr, 0, true, true);
    std::vector<llama_token> toks(nTok);
    llama_tokenize(vocab, prompt.c_str(), (int) prompt.size(), toks.data(), nTok, true, true);
    const int nCtx = (int) llama_n_ctx(g_ctx);
    if (nTok + 16 >= nCtx) { LOG("prompt too long: %d", nTok); return nullptr; }
    if (maxTokens > nCtx - nTok - 1) maxTokens = nCtx - nTok - 1;

    // Reuse the longest prefix already in the KV cache (system prompt, earlier turns).
    llama_memory_t mem = llama_get_memory(g_ctx);
    int keep = 0;
    while (keep < (int) g_cached.size() && keep < nTok && g_cached[keep] == toks[keep]) keep++;
    if (keep >= nTok) keep = nTok - 1;  // decode at least one token to get fresh logits
    if (keep == 0 || !llama_memory_seq_rm(mem, 0, keep, -1)) { llama_memory_clear(mem, true); keep = 0; }
    g_cached.assign(toks.begin(), toks.begin() + keep);
    LOG("prompt %d tokens, %d reused", nTok, keep);
    for (int i = keep; i < nTok; i += 256) {
        int m = std::min(256, nTok - i);
        if (llama_decode(g_ctx, llama_batch_get_one(toks.data() + i, m)) != 0) {
            LOG("prompt decode failed"); llama_memory_clear(mem, true); g_cached.clear(); return nullptr;
        }
        g_cached.insert(g_cached.end(), toks.begin() + i, toks.begin() + i + m);
    }

    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, 1.1f, 0.0f, 0.0f));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(20));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.8f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_min_p(0.05f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    jclass cls = env->GetObjectClass(sink);
    jmethodID onPiece = env->GetMethodID(cls, "onPiece", "([B)Z");

    std::string out, pending;
    for (int i = 0; i < maxTokens && !g_stop; i++) {
        llama_token t = llama_sampler_sample(smpl, g_ctx, -1);
        if (llama_vocab_is_eog(vocab, t)) break;
        char piece[256];
        int pl = llama_token_to_piece(vocab, t, piece, sizeof(piece), 0, false);
        if (pl > 0) pending.append(piece, pl);
        size_t ok = utf8_complete(pending);
        if (ok > 0) {
            std::string s = pending.substr(0, ok);
            pending.erase(0, ok);
            out += s;
            jbyteArray jb = env->NewByteArray((jsize) s.size());
            env->SetByteArrayRegion(jb, 0, (jsize) s.size(), (const jbyte *) s.data());
            jboolean go = env->CallBooleanMethod(sink, onPiece, jb);
            env->DeleteLocalRef(jb);
            if (!go) break;
        }
        if (llama_decode(g_ctx, llama_batch_get_one(&t, 1)) != 0) break;
        g_cached.push_back(t);
    }
    llama_sampler_free(smpl);

    jbyteArray res = env->NewByteArray((jsize) out.size());
    env->SetByteArrayRegion(res, 0, (jsize) out.size(), (const jbyte *) out.data());
    return res;
}
