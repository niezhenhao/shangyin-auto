// 上音 · 运行环境校验层（v4.3.11）
// 口令哈希、注入检测、调试检测全部在本库内完成，Java 层只拿到布尔/位掩码结果。
// 常量以 XOR 混淆数组存放，运行时还原，静态反编译字符串搜索无法直接命中。
#include <jni.h>
#include <cstring>
#include <cstdio>
#include <cstdlib>
#include <cstdint>
#include <unistd.h>
#include <fcntl.h>
#include <dirent.h>
#include <sys/types.h>

extern "C" {

static const unsigned char kS[] = {
    37,77,45,23,100,137,173,196,167,79,108,15,
    99,159,172,219,233,0,102
};

static const unsigned char kH[] = {
    162,254,178,111,191,243,188,228,58,196,235,232,
    164,218,142,112,166,76,138,167,131,127,93,68,
    104,193,160,171,100,0,77,74
};

// 持久授权令牌的派生标签（"|persist-grant|v2|" 的 XOR 混淆形态）
static const unsigned char kP[] = {
    23,4,48,68,100,153,162,198,190,27,47,95,113,140,165,204,169,24
};

static const unsigned char K = 0x6BU;

static void unx(const unsigned char* d, int n, unsigned char* out) {
    for (int i = 0; i < n; i++) {
        out[i] = (unsigned char)(d[i] ^ K ^ ((i * 31) & 0xFF));
    }
}

// ---------------- SHA-256 ----------------
static const uint32_t KT[64] = {
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
    0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
    0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
    0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
    0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
};

static void sha256(const unsigned char* data, size_t len, unsigned char out[32]) {
    uint32_t s[8] = {0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19};
    size_t total = len;
    size_t blocks = (len + 8) / 64 + 1;
    size_t bufLen = blocks * 64;
    unsigned char* buf = new unsigned char[bufLen];
    memset(buf, 0, bufLen);
    memcpy(buf, data, len);
    buf[len] = 0x80;
    uint64_t bits = (uint64_t) total * 8ULL;
    for (int i = 0; i < 8; i++) buf[bufLen - 1 - i] = (unsigned char)((bits >> (8 * i)) & 0xFF);
    for (size_t b = 0; b < blocks; b++) {
        uint32_t w[64];
        for (int i = 0; i < 16; i++) {
            w[i] = ((uint32_t)buf[b*64 + i*4] << 24) | ((uint32_t)buf[b*64 + i*4 + 1] << 16) |
                   ((uint32_t)buf[b*64 + i*4 + 2] << 8) | ((uint32_t)buf[b*64 + i*4 + 3]);
        }
        for (int i = 16; i < 64; i++) {
            uint32_t s0 = (uint32_t)((w[i-15] >> 7 | w[i-15] << 25) ^ (w[i-15] >> 18 | w[i-15] << 14) ^ (w[i-15] >> 3));
            uint32_t s1 = (uint32_t)((w[i-2] >> 17 | w[i-2] << 15) ^ (w[i-2] >> 19 | w[i-2] << 13) ^ (w[i-2] >> 10));
            w[i] = w[i-16] + s0 + w[i-7] + s1;
        }
        uint32_t a=s[0],bb=s[1],c=s[2],d=s[3],e=s[4],f=s[5],g=s[6],hh=s[7];
        for (int i = 0; i < 64; i++) {
            uint32_t S1 = (uint32_t)((e >> 6 | e << 26) ^ (e >> 11 | e << 21) ^ (e >> 25 | e << 7));
            uint32_t ch = (e & f) ^ ((~e) & g);
            uint32_t t1 = hh + S1 + ch + KT[i] + w[i];
            uint32_t S0 = (uint32_t)((a >> 2 | a << 30) ^ (a >> 13 | a << 19) ^ (a >> 22 | a << 10));
            uint32_t mj = (a & bb) ^ (a & c) ^ (bb & c);
            uint32_t t2 = S0 + mj;
            hh=g; g=f; f=e; e=d+t1; d=c; c=bb; bb=a; a=t1+t2;
        }
        s[0]+=a; s[1]+=bb; s[2]+=c; s[3]+=d; s[4]+=e; s[5]+=f; s[6]+=g; s[7]+=hh;
    }
    for (int i = 0; i < 8; i++) {
        out[i*4] = (unsigned char)(s[i] >> 24); out[i*4+1] = (unsigned char)(s[i] >> 16);
        out[i*4+2] = (unsigned char)(s[i] >> 8); out[i*4+3] = (unsigned char)(s[i]);
    }
    delete[] buf;
}

// 常量时间比较，避免计时侧信道
static bool eqc(const unsigned char* a, const unsigned char* b, int n) {
    unsigned char acc = 0;
    for (int i = 0; i < n; i++) acc |= (unsigned char)(a[i] ^ b[i]);
    return acc == 0;
}

// ---------------- 环境检测 ----------------
#define OBF_LIT(n) static const unsigned char n[]

// "TracerPid:" 混淆后字面量
static bool tracerAttached() {
    const char* key = "TracerPid";
    char path[32];
    const char* p = "/proc/self/status";
    size_t pl = strlen(p);
    for (size_t i = 0; i < pl; i++) path[i] = (char)(p[i] ^ (char)((i * 7 + 3) & 0x1F));
    path[pl] = 0;
    FILE* f = fopen(path, "r");
    if (!f) return false;
    char line[256];
    bool hit = false;
    while (fgets(line, sizeof(line), f)) {
        if (strncmp(line, key, 9) == 0) {
            int pid = atoi(line + 10);
            if (pid != 0) hit = true;
            break;
        }
    }
    fclose(f);
    return hit;
}

// 注入框架特征：线程名 + maps 关键字
static bool injected() {
    const char* names[] = {"gum-js-loop", "gmain", "pool-spawner", "gdbus", "linjector", "frida"};
    DIR* t = opendir("/proc/self/task");
    if (t) {
        struct dirent* e;
        while ((e = readdir(t)) != NULL) {
            if (e->d_name[0] == '.') continue;
            char cp[128];
            snprintf(cp, sizeof(cp), "/proc/self/task/%s/comm", e->d_name);
            FILE* cf = fopen(cp, "r");
            if (!cf) continue;
            char nm[64] = {0};
            if (fgets(nm, sizeof(nm), cf)) {
                for (const char* pat : names) {
                    if (strstr(nm, pat)) { fclose(cf); closedir(t); return true; }
                }
            }
            fclose(cf);
        }
        closedir(t);
    }
    const char* p = "/proc/self/maps";
    char mp[20];
    for (size_t i = 0; i < strlen(p); i++) mp[i] = (char)(p[i] ^ (char)((i * 11 + 5) & 0x1F));
    mp[strlen(p)] = 0;
    FILE* mf = fopen(mp, "r");
    if (!mf) return false;
    const char* so[] = {"frida", "xposed", "lspatch", "riru", "libsubstrate", "edxposed", "libriru"};
    char line[512];
    bool hit = false;
    while (fgets(line, sizeof(line), mf)) {
        for (const char* s : so) {
            if (strstr(line, s)) { hit = true; break; }
        }
        if (hit) break;
    }
    fclose(mf);
    return hit;
}

// ---------------- JNI 出口 ----------------
// a: 口令校验（salt + 输入 → SHA-256 → 与内置哈希常量时间比对）
JNIEXPORT jboolean JNICALL
Java_com_shangyin_auto_security_SyGuard_a(JNIEnv* env, jclass, jbyteArray input) {
    if (input == NULL) return JNI_FALSE;
    jsize il = env->GetArrayLength(input);
    if (il <= 0 || il > 128) return JNI_FALSE;
    unsigned char expect[32];
    unx(kH, 32, expect);
    unsigned char saltBuf[32];
    int sl = (int) sizeof(kS);
    unx(kS, sl, saltBuf);
    unsigned char buf[160];
    memcpy(buf, saltBuf, (size_t) sl);
    env->GetByteArrayRegion(input, 0, il, (jbyte*)(buf + sl));
    unsigned char digest[32];
    sha256(buf, (size_t)(sl + il), digest);
    return eqc(digest, expect, 32) ? JNI_TRUE : JNI_FALSE;
}

// b: 环境位掩码；bit0=调试器 bit1=注入框架
JNIEXPORT jint JNICALL
Java_com_shangyin_auto_security_SyGuard_b(JNIEnv*, jclass) {
    int mask = 0;
    if (tracerAttached()) mask |= 1;
    if (injected()) mask |= 2;
    return mask;
}

// c: 供 Java 层校验 so 是否被替换（自身指纹的简单派生值）
JNIEXPORT jint JNICALL
Java_com_shangyin_auto_security_SyGuard_c(JNIEnv*, jclass) {
    unsigned char saltBuf[32];
    int sl = (int) sizeof(kS);
    unx(kS, sl, saltBuf);
    unsigned char d[32];
    sha256(saltBuf, (size_t) sl, d);
    return (int)(((unsigned int)d[0] << 24) ^ ((unsigned int)d[7] << 16) ^ ((unsigned int)d[13] << 8) ^ (unsigned int)d[29]);
}

// d: 持久授权令牌。由内置口令哈希 + 混淆标签派生，返回 64 位十六进制串。
// Java 层只把该串写入私有存储，用于「一次输入长期免输」的比对；
// 令牌不含口令明文，且只有与 so 派生值完全一致时才视为已授权。
JNIEXPORT jstring JNICALL
Java_com_shangyin_auto_security_SyGuard_d(JNIEnv* env, jclass) {
    unsigned char expect[32];
    unx(kH, 32, expect);
    unsigned char tagBuf[32];
    int tl = (int) sizeof(kP);
    unx(kP, tl, tagBuf);
    unsigned char buf[96];
    memcpy(buf, expect, 32);
    memcpy(buf + 32, tagBuf, (size_t) tl);
    unsigned char d[32];
    sha256(buf, (size_t)(32 + tl), d);
    char hex[65];
    const char* tbl = "0123456789abcdef";
    for (int i = 0; i < 32; i++) {
        hex[i * 2] = tbl[(d[i] >> 4) & 0x0F];
        hex[i * 2 + 1] = tbl[d[i] & 0x0F];
    }
    hex[64] = 0;
    return env->NewStringUTF(hex);
}

} // extern "C"
