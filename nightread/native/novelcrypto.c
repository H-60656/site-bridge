#include <jni.h>
#include <dlfcn.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <unistd.h>
#include <string.h>
#include <stdlib.h>
#include <stdio.h>
#include <stdarg.h>
#include <errno.h>
#include <android/log.h>
#include <pthread.h>
#include <strings.h>
#include <signal.h>
#include <fcntl.h>
#include <unwind.h>
#include <setjmp.h>
#include <poll.h>
#include <time.h>

#define LOG_TAG "NovelCrypto"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define ERR_NONE 0
#define ERR_LIB 1
#define ERR_CONNECT 2
#define ERR_TLS 3
#define ERR_IO 4
#define ERR_VERIFY 5
#define ERR_ARGS 6

#define SSL_CTRL_SET_TLSEXT_HOSTNAME 55
#define SSL_CTRL_SET_MIN_PROTO_VERSION 123
#define SSL_CTRL_SET_MAX_PROTO_VERSION 124
#define TLS1_3_VERSION 0x0304
#define SSL_VERIFY_PEER 1
#define SSL_ERROR_WANT_READ 2
#define SSL_ERROR_WANT_WRITE 3
#define SSL_ERROR_SYSCALL 5
#define SSL_ERROR_ZERO_RETURN 6
#define TLSEXT_NAMETYPE_HOST_NAME 0
#define MAX_BODY (32 * 1024 * 1024)
#define INITIAL_BODY (64 * 1024)
#define READ_CHUNK 65536

typedef struct ssl_ctx_st SSL_CTX;
typedef struct ssl_st SSL;
typedef struct ssl_method_st SSL_METHOD;

static void *g_ssl_lib = NULL;
static void *g_crypto_lib = NULL;
static unsigned long (*p_ERR_get_error)(void) = NULL;
static void (*p_ERR_error_string_n)(unsigned long, char *, size_t) = NULL;
static SSL_METHOD *(*p_TLS_client_method)(void) = NULL;
static SSL_CTX *(*p_SSL_CTX_new)(const SSL_METHOD *) = NULL;
static void (*p_SSL_CTX_free)(SSL_CTX *) = NULL;
static long (*p_SSL_CTX_ctrl)(SSL_CTX *, int, long, void *) = NULL;
static int (*p_SSL_CTX_load_verify_locations)(SSL_CTX *, const char *, const char *) = NULL;
static void (*p_SSL_CTX_set_verify)(SSL_CTX *, int, void *) = NULL;
static SSL *(*p_SSL_new)(SSL_CTX *) = NULL;
static void (*p_SSL_free)(SSL *) = NULL;
static int (*p_SSL_set_fd)(SSL *, int) = NULL;
static long (*p_SSL_ctrl)(SSL *, int, long, void *) = NULL;
static int (*p_SSL_set1_host)(SSL *, const char *) = NULL;
static int (*p_SSL_set1_ech_config_list)(SSL *, const unsigned char *, size_t) = NULL;
static void (*p_SSL_set_verify)(SSL *, int, void *) = NULL;
static int (*p_SSL_ech_get1_retry_config)(SSL *, unsigned char **, size_t *) = NULL;
static void (*p_CRYPTO_free)(void *, const char *, int) = NULL;
static void (*p_ERR_clear_error)(void) = NULL;
static int (*p_SSL_connect)(SSL *) = NULL;
static int (*p_SSL_read)(SSL *, void *, int) = NULL;
static int (*p_SSL_write)(SSL *, const void *, int) = NULL;
static int (*p_SSL_get_error)(const SSL *, int) = NULL;
static long (*p_SSL_get_verify_result)(const SSL *) = NULL;
static int (*p_SSL_shutdown)(SSL *) = NULL;

static SSL_CTX *g_ctx = NULL;
static char g_last_error[512];
static unsigned char *g_retry_ech = NULL;
static size_t g_retry_ech_len = 0;
// ECH retry config 是按 SNI 分发的：把来源 host 一起存下来，取用时只接受同一个 host，
// 否则会把 A 站点拿到的新配置喂给 B 站点（Java 侧还会把它持久化成 B 的 verifiedEch）。
static char g_retry_host[256];
static pthread_mutex_t g_retry_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_ctx_lock = PTHREAD_MUTEX_INITIALIZER;

static void set_error(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(g_last_error, sizeof(g_last_error), fmt, ap);
    va_end(ap);
}

static int load_ssl_lib(const char *dir) {
    if (g_ssl_lib != NULL) {
        return 1;
    }
    char crypto_path[512];
    char ssl_path[512];
    snprintf(crypto_path, sizeof(crypto_path), "%s/libcrypto.so", dir);
    snprintf(ssl_path, sizeof(ssl_path), "%s/libssl.so", dir);

    void *crypto = dlopen(crypto_path, RTLD_NOW | RTLD_GLOBAL);
    if (crypto == NULL) {
        set_error("libcrypto: %s", dlerror());
        return 0;
    }
    void *ssl = dlopen(ssl_path, RTLD_NOW | RTLD_GLOBAL);
    if (ssl == NULL) {
        set_error("libssl: %s", dlerror());
        // 不关掉已经打开的 libcrypto，重试 nativeLoad 时它会再 dlopen 一次，句柄越攒越多。
        dlclose(crypto);
        return 0;
    }
    g_ssl_lib = ssl;
    g_crypto_lib = crypto;
    p_ERR_get_error = (unsigned long (*)(void))dlsym(crypto, "ERR_get_error");
    p_ERR_error_string_n = (void (*)(unsigned long, char *, size_t))dlsym(crypto, "ERR_error_string_n");

    p_TLS_client_method = (SSL_METHOD *(*)(void))dlsym(ssl, "TLS_client_method");
    p_SSL_CTX_new = (SSL_CTX *(*)(const SSL_METHOD *))dlsym(ssl, "SSL_CTX_new");
    p_SSL_CTX_free = (void (*)(SSL_CTX *))dlsym(ssl, "SSL_CTX_free");
    p_SSL_CTX_ctrl = (long (*)(SSL_CTX *, int, long, void *))dlsym(ssl, "SSL_CTX_ctrl");
    p_SSL_CTX_load_verify_locations = (int (*)(SSL_CTX *, const char *, const char *))dlsym(ssl, "SSL_CTX_load_verify_locations");
    p_SSL_CTX_set_verify = (void (*)(SSL_CTX *, int, void *))dlsym(ssl, "SSL_CTX_set_verify");
    p_SSL_new = (SSL *(*)(SSL_CTX *))dlsym(ssl, "SSL_new");
    p_SSL_free = (void (*)(SSL *))dlsym(ssl, "SSL_free");
    p_SSL_set_fd = (int (*)(SSL *, int))dlsym(ssl, "SSL_set_fd");
    p_SSL_ctrl = (long (*)(SSL *, int, long, void *))dlsym(ssl, "SSL_ctrl");
    p_SSL_set1_host = (int (*)(SSL *, const char *))dlsym(ssl, "SSL_set1_host");
    p_SSL_set1_ech_config_list = (int (*)(SSL *, const unsigned char *, size_t))dlsym(ssl, "SSL_set1_ech_config_list");
    p_SSL_set_verify = (void (*)(SSL *, int, void *))dlsym(ssl, "SSL_set_verify");
    p_SSL_ech_get1_retry_config = (int (*)(SSL *, unsigned char **, size_t *))dlsym(ssl, "SSL_ech_get1_retry_config");
    p_CRYPTO_free = (void (*)(void *, const char *, int))dlsym(crypto, "CRYPTO_free");
    p_ERR_clear_error = (void (*)(void))dlsym(crypto, "ERR_clear_error");
    p_SSL_connect = (int (*)(SSL *))dlsym(ssl, "SSL_connect");
    p_SSL_read = (int (*)(SSL *, void *, int))dlsym(ssl, "SSL_read");
    p_SSL_write = (int (*)(SSL *, const void *, int))dlsym(ssl, "SSL_write");
    p_SSL_get_error = (int (*)(const SSL *, int))dlsym(ssl, "SSL_get_error");
    p_SSL_get_verify_result = (long (*)(const SSL *))dlsym(ssl, "SSL_get_verify_result");
    p_SSL_shutdown = (int (*)(SSL *))dlsym(ssl, "SSL_shutdown");

    // 这些符号在下面都是裸调用（p_SSL_CTX_ctrl / p_SSL_set_fd / p_SSL_get_error /
    // p_SSL_get_verify_result / p_SSL_free / p_SSL_CTX_free ...），缺一个就是 NULL
    // 函数指针调用 → SIGSEGV，而且崩在任何错误上报之前。所以一次判全。
    // p_SSL_set1_host 也在其中：缺它就没法做主机名校验，绝不能"降级为只校验证书链"。
    if (!p_TLS_client_method || !p_SSL_CTX_new || !p_SSL_CTX_free || !p_SSL_CTX_ctrl ||
        !p_SSL_CTX_load_verify_locations || !p_SSL_CTX_set_verify ||
        !p_SSL_new || !p_SSL_free || !p_SSL_set_fd || !p_SSL_ctrl ||
        !p_SSL_set1_host || !p_SSL_connect || !p_SSL_read || !p_SSL_write ||
        !p_SSL_get_error || !p_SSL_get_verify_result) {
        set_error("libssl 缺少必要符号");
        return 0;
    }
    if (!p_SSL_set1_ech_config_list) {
        LOGI("libssl 无 ECH 支持，仅可作普通 TLS 使用");
    }
    return 1;
}

static __thread volatile int g_phase = 0;
static __thread volatile int g_in_ssl_free = 0;
static volatile int g_ssl_free_aborted = 0;
static volatile int g_ssl_leaks = 0;
static volatile int g_ctx_suspect = 0;

static const char *phase_name(int phase) {
    switch (phase) {
        case 1: return "ctx";
        case 2: return "pool_reserve";
        case 3: return "connect";
        case 4: return "ssl_new";
        case 5: return "set_fd";
        case 6: return "sni";
        case 7: return "set1_host";
        case 8: return "ech_set";
        case 9: return "ssl_connect";
        case 10: return "harvest";
        case 11: return "ssl_free";
        case 12: return "write";
        case 13: return "ssl_read";
        case 14: return "cleanup";
        default: return "-";
    }
}

static SSL_CTX *client_context(const char *ca_file) {
    pthread_mutex_lock(&g_ctx_lock);
    if (g_ctx != NULL && !g_ctx_suspect) {
        SSL_CTX *existing = g_ctx;
        pthread_mutex_unlock(&g_ctx_lock);
        return existing;
    }
    g_ctx_suspect = 0;
    SSL_CTX *ctx = p_SSL_CTX_new(p_TLS_client_method());
    if (ctx == NULL) {
        set_error("SSL_CTX_new 失败");
        pthread_mutex_unlock(&g_ctx_lock);
        return NULL;
    }
    p_SSL_CTX_ctrl(ctx, SSL_CTRL_SET_MIN_PROTO_VERSION, TLS1_3_VERSION, NULL);
    p_SSL_CTX_ctrl(ctx, SSL_CTRL_SET_MAX_PROTO_VERSION, TLS1_3_VERSION, NULL);
    if (ca_file == NULL || ca_file[0] == '\0') {
        set_error("缺少 CA 文件，拒绝建立未校验的连接");
        p_SSL_CTX_free(ctx);
        pthread_mutex_unlock(&g_ctx_lock);
        return NULL;
    }
    if (p_SSL_CTX_load_verify_locations(ctx, ca_file, NULL) != 1) {
        set_error("加载 CA 失败: %s", ca_file);
        p_SSL_CTX_free(ctx);
        pthread_mutex_unlock(&g_ctx_lock);
        return NULL;
    }
    p_SSL_CTX_set_verify(ctx, SSL_VERIFY_PEER, NULL);
    g_ctx = ctx;
    pthread_mutex_unlock(&g_ctx_lock);
    return ctx;
}

#define FD_TRACK_MAX 256
static pthread_mutex_t g_fd_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_fd_tracked[FD_TRACK_MAX];

static void fd_track(int fd) {
    if (fd < 0) return;
    pthread_mutex_lock(&g_fd_lock);
    for (int i = 0; i < FD_TRACK_MAX; i++) {
        if (g_fd_tracked[i] == 0) {
            g_fd_tracked[i] = fd + 1;
            break;
        }
    }
    pthread_mutex_unlock(&g_fd_lock);
}

static int fd_untrack(int fd) {
    int found = 0;
    pthread_mutex_lock(&g_fd_lock);
    for (int i = 0; i < FD_TRACK_MAX; i++) {
        if (g_fd_tracked[i] == fd + 1) {
            g_fd_tracked[i] = 0;
            found = 1;
            break;
        }
    }
    pthread_mutex_unlock(&g_fd_lock);
    return found;
}

static void close_tracked(int fd) {
    if (fd < 0) return;
    if (!fd_untrack(fd)) {
        LOGI("跳过非本模块 fd=%d 的 close", fd);
        return;
    }
    close(fd);
}

static int connect_ip(const char *ip, int port, int timeout_ms) {
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port);
    if (inet_pton(AF_INET, ip, &addr.sin_addr) != 1) {
        set_error("非法 IP: %s", ip);
        return -1;
    }
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) {
        set_error("socket 失败: %d", errno);
        return -1;
    }
    fd_track(fd);
    struct timeval tv;
    tv.tv_sec = timeout_ms / 1000;
    tv.tv_usec = (timeout_ms % 1000) * 1000;
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        int err = errno;
        if (err == EINPROGRESS || err == EALREADY) {
            struct pollfd pfd;
            pfd.fd = fd;
            pfd.events = POLLOUT;
            pfd.revents = 0;
            int budget = timeout_ms > 0 ? timeout_ms : 3000;
            int pr = poll(&pfd, 1, budget);
            int settled = 0;
            if (pr > 0) {
                int soerr = 0;
                socklen_t sl = sizeof(soerr);
                if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &soerr, &sl) == 0 && soerr == 0) {
                    settled = 1;
                } else {
                    err = soerr != 0 ? soerr : err;
                }
            } else if (pr == 0) {
                err = ETIMEDOUT;
            } else {
                err = errno;
            }
            if (!settled) {
                set_error("connect %s:%d 失败: %d", ip, port, err);
                close_tracked(fd);
                return -1;
            }
        } else {
            set_error("connect %s:%d 失败: %d", ip, port, err);
            close_tracked(fd);
            return -1;
        }
    }
    tv.tv_sec = timeout_ms / 1000;
    tv.tv_usec = (timeout_ms % 1000) * 1000;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    return fd;
}

static int chunked_complete(const unsigned char *buf, size_t len, size_t start) {
    size_t pos = start;
    while (1) {
        size_t line_end = pos;
        while (line_end + 1 < len && !(buf[line_end] == '\r' && buf[line_end + 1] == '\n')) {
            line_end++;
        }
        if (line_end + 1 >= len) {
            return 0;
        }
        long size = 0;
        int digits = 0;
        for (size_t i = pos; i < line_end; i++) {
            unsigned char c = buf[i];
            if (c == ';') break;
            if (c >= '0' && c <= '9') size = size * 16 + (long)(c - '0');
            else if (c >= 'a' && c <= 'f') size = size * 16 + (long)(c - 'a' + 10);
            else if (c >= 'A' && c <= 'F') size = size * 16 + (long)(c - 'A' + 10);
            else return 0;
            digits++;
        }
        if (digits == 0) {
            return 0;
        }
        pos = line_end + 2;
        if (size == 0) {
            size_t trailer = pos;
            while (trailer + 1 < len && !(buf[trailer] == '\r' && buf[trailer + 1] == '\n')) {
                trailer++;
            }
            return trailer + 1 < len ? 1 : 0;
        }
        if (pos + (size_t)size + 2 > len) {
            return 0;
        }
        pos += (size_t)size + 2;
    }
}

static int response_complete(const unsigned char *buf, size_t len) {
    const unsigned char *head_end = NULL;
    for (size_t i = 0; i + 3 < len; i++) {
        if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n') {
            head_end = buf + i + 4;
            break;
        }
    }
    if (head_end == NULL) {
        return 0;
    }
    long content_length = -1;
    int chunked = 0;
    const unsigned char *line = buf;
    while (line < head_end) {
        const unsigned char *eol = (const unsigned char *)memmem(line, (size_t)(head_end - line), "\r\n", 2);
        if (eol == NULL) {
            break;
        }
        if ((size_t)(eol - line) >= 15 && strncasecmp((const char *)line, "Content-Length:", 15) == 0) {
            content_length = strtol((const char *)line + 15, NULL, 10);
        }
        if ((size_t)(eol - line) >= 18 && strncasecmp((const char *)line, "Transfer-Encoding:", 18) == 0) {
            if (memmem((const char *)line + 18, (size_t)(eol - line) - 18, "chunked", 7) != NULL) {
                chunked = 1;
            }
        }
        line = eol + 2;
    }
    if (chunked) {
        return chunked_complete(buf, len, (size_t)(head_end - buf));
    }
    if (content_length < 0) {
        return 0;
    }
    return (size_t)(head_end - buf) + (size_t)content_length <= len;
}

/** 单调时钟毫秒数：SO_RCVTIMEO 是按单次 read 计的，不能用来做总截止时间。 */
static long long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + (long long)(ts.tv_nsec / 1000000);
}

static int write_all(SSL *ssl, const unsigned char *data, int len, long long deadline) {
    int offset = 0;
    while (offset < len) {
        if (deadline > 0 && now_ms() > deadline) {
            set_error("写入超时");
            return 0;
        }
        int written = p_SSL_write(ssl, data + offset, len - offset);
        if (written > 0) {
            offset += written;
            continue;
        }
        int code = p_SSL_get_error(ssl, written);
        if (code == SSL_ERROR_WANT_READ || code == SSL_ERROR_WANT_WRITE) {
            continue;
        }
        set_error("SSL_write 失败(code=%d)", code);
        return 0;
    }
    return 1;
}

JNIEXPORT jint JNICALL Java_com_nightread_pixiv_net_EchNative_nativeLoad(JNIEnv *env, jobject thiz, jstring jdir) {
    // GetStringUTFChars 在 OOM 时返回 NULL 并清掉异常：不判空就会把 NULL 当路径
    // 传给 snprintf，再把 NULL 交回 ReleaseStringUTFChars，变成崩溃而不是错误码。
    if (jdir == NULL) {
        set_error("nativeLibraryDir 为空");
        return 0;
    }
    const char *dir = (*env)->GetStringUTFChars(env, jdir, NULL);
    if (dir == NULL) {
        set_error("nativeLibraryDir 无法读取");
        return 0;
    }
    int ok = load_ssl_lib(dir);
    (*env)->ReleaseStringUTFChars(env, jdir, dir);
    return ok ? 1 : 0;
}

JNIEXPORT jboolean JNICALL Java_com_nightread_pixiv_net_EchNative_nativeHasEch(JNIEnv *env, jobject thiz) {
    return (p_SSL_set1_ech_config_list != NULL) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL Java_com_nightread_pixiv_net_EchNative_nativeTakeRetryEch(JNIEnv *env, jobject thiz, jstring jhost) {
    unsigned char *pending = NULL;
    size_t pending_len = 0;
    jbyteArray result = NULL;
    const char *host = jhost != NULL ? (*env)->GetStringUTFChars(env, jhost, NULL) : NULL;

    pthread_mutex_lock(&g_retry_lock);
    // 只返回来源 host 一致的那一份：retry config 是按 SNI 分发的，拿别的站点
    // 的配置去握手必然失败，而且会被上层当成有效配置持久化。
    if (host != NULL && g_retry_ech != NULL && strcasecmp(g_retry_host, host) == 0) {
        pending = g_retry_ech;
        pending_len = g_retry_ech_len;
        g_retry_ech = NULL;
        g_retry_ech_len = 0;
        g_retry_host[0] = '\0';
    }
    pthread_mutex_unlock(&g_retry_lock);
    if (host != NULL) (*env)->ReleaseStringUTFChars(env, jhost, host);
    if (pending == NULL || pending_len == 0) {
        return NULL;
    }
    result = (*env)->NewByteArray(env, (jsize)pending_len);
    if (result != NULL) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize)pending_len, (jbyte *)pending);
    }
    free(pending);
    return result;
}

JNIEXPORT jstring JNICALL Java_com_nightread_pixiv_net_EchNative_nativeLastError(JNIEnv *env, jobject thiz) {
    return (*env)->NewStringUTF(env, g_last_error);
}

static char g_crash_log[512];
static __thread sigjmp_buf g_guard_jmp;
static __thread volatile int g_guard_active = 0;
static __thread volatile int g_guard_slot = -1;


#define POOL_SLOTS 8

typedef struct {
    SSL *ssl;
    int fd;
    char key[320];
    int busy;
} PoolSlot;

static PoolSlot g_pool[POOL_SLOTS];

typedef struct {
    uintptr_t ips[24];
    int count;
} CrashTrace;

static _Unwind_Reason_Code crash_trace_cb(struct _Unwind_Context *ctx, void *arg) {
    CrashTrace *trace = (CrashTrace *)arg;
    uintptr_t ip = (uintptr_t)_Unwind_GetIP(ctx);
    if (ip != 0 && trace->count < 24) {
        trace->ips[trace->count++] = ip;
    }
    return trace->count < 24 ? _URC_NO_REASON : _URC_END_OF_STACK;
}

static void crash_write(int fd, const char *fmt, ...) {
    char buf[256];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    if (n > 0) write(fd, buf, (size_t)n);
}

static void native_crash_handler(int sig, siginfo_t *info, void *ctx) {
    (void)ctx;
    if (g_crash_log[0] != '\0') {
        int fd = open(g_crash_log, O_WRONLY | O_CREAT | O_APPEND, 0600);
        if (fd >= 0) {
            crash_write(fd, "native crash signal=%d addr=%p phase=%s last=%s\n", sig,
                        info != NULL ? info->si_addr : NULL, phase_name(g_phase),
                        g_last_error[0] ? g_last_error : "-");
            CrashTrace trace;
            trace.count = 0;
            _Unwind_Backtrace(crash_trace_cb, &trace);
            for (int i = 0; i < trace.count; i++) {
                Dl_info where;
                if (dladdr((void *)trace.ips[i], &where) != 0 && where.dli_fname != NULL) {
                    crash_write(fd, "  #%d %p %s+0x%lx\n", i, (void *)trace.ips[i], where.dli_fname,
                                (unsigned long)(trace.ips[i] - (uintptr_t)where.dli_fbase));
                } else {
                    crash_write(fd, "  #%d %p\n", i, (void *)trace.ips[i]);
                }
            }
            int busy = 0;
            for (int i = 0; i < POOL_SLOTS; i++) {
                if (g_pool[i].busy) busy++;
            }
            crash_write(fd, "  pool busy=%d\n", busy);
            // 这个 fd 是裸 open 出来的，从来不在 g_fd_tracked 里：close_tracked 会
            // 直接拒掉（"跳过非本模块 fd"），fd 永久泄漏；而且它在信号处理器里
            // 还要抢 mutex，不是 async-signal-safe 的。这里直接 close。
            close(fd);
        }
        if (g_guard_active && sig == SIGABRT) {
            g_guard_active = 0;
            g_ctx_suspect = 1;
            if (g_in_ssl_free) g_ssl_free_aborted = 1;
            siglongjmp(g_guard_jmp, 1);
        }
    }
    signal(sig, SIG_DFL);
    raise(sig);
}

JNIEXPORT void JNICALL Java_com_nightread_pixiv_net_EchNative_nativeInstallCrashLogger(
        JNIEnv *env, jobject thiz, jstring jpath) {
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (path == NULL) return;
    strncpy(g_crash_log, path, sizeof(g_crash_log) - 1);
    g_crash_log[sizeof(g_crash_log) - 1] = '\0';
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = native_crash_handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGSEGV, &sa, NULL);
    sigaction(SIGABRT, &sa, NULL);
    sigaction(SIGBUS, &sa, NULL);
    sigaction(SIGILL, &sa, NULL);
    sigaction(SIGFPE, &sa, NULL);
    (*env)->ReleaseStringUTFChars(env, jpath, path);
}


static int ech_list_ok(const unsigned char *data, size_t len) {
    if (data == NULL || len < 4) return 0;
    size_t declared = ((size_t)data[0] << 8) | (size_t)data[1];
    if (declared + 2 != len) return 0;
    size_t pos = 2;
    while (pos < len) {
        if (pos + 4 > len) return 0;
        if ((((size_t)data[pos] << 8) | (size_t)data[pos + 1]) != 0xfe0d) return 0;
        size_t config_len = ((size_t)data[pos + 2] << 8) | (size_t)data[pos + 3];
        if (pos + 4 + config_len > len) return 0;
        pos += 4 + config_len;
    }
    return pos == len;
}
static pthread_mutex_t g_pool_lock = PTHREAD_MUTEX_INITIALIZER;

static void safe_ssl_free(SSL *ssl) {
    if (ssl == NULL || p_SSL_free == NULL) return;
    g_in_ssl_free = 1;
    p_SSL_free(ssl);
    g_in_ssl_free = 0;
}

static void pool_close_locked(int slot) {
    SSL *held = g_pool[slot].ssl;
    g_pool[slot].ssl = NULL;
    if (held != NULL) {
        if (g_ssl_free_aborted) {
            g_ssl_leaks++;
            set_error("池连接释放曾触发中止，为避免二次释放已弃用");
        } else {
            safe_ssl_free(held);
        }
    }
    if (g_pool[slot].fd >= 0) {
        close_tracked(g_pool[slot].fd);
    }
    g_pool[slot].fd = -1;
    g_pool[slot].busy = 0;
    g_pool[slot].key[0] = '\0';
}

static int pool_reserve(const char *key) {
    int match = -1;
    int idle = -1;
    pthread_mutex_lock(&g_pool_lock);
    for (int i = 0; i < POOL_SLOTS; i++) {
        if (g_pool[i].busy) continue;
        if (g_pool[i].ssl != NULL && strcmp(g_pool[i].key, key) == 0) {
            match = i;
            break;
        }
        if (idle < 0) {
            idle = i;
        }
    }
    int slot = match;
    if (slot < 0) slot = idle;
    if (slot >= 0) {
        if (match < 0) {
            pool_close_locked(slot);
            strncpy(g_pool[slot].key, key, sizeof(g_pool[slot].key) - 1);
            g_pool[slot].key[sizeof(g_pool[slot].key) - 1] = '\0';
        }
        g_pool[slot].busy = 1;
    }
    pthread_mutex_unlock(&g_pool_lock);
    return slot;
}

static void pool_release(int slot, int keep) {
    pthread_mutex_lock(&g_pool_lock);
    if (keep) {
        g_pool[slot].busy = 0;
    } else {
        pool_close_locked(slot);
    }
    pthread_mutex_unlock(&g_pool_lock);
}

static int server_close_requested(const unsigned char *buf, size_t len) {
    const unsigned char *head_end = NULL;
    for (size_t i = 0; i + 3 < len; i++) {
        if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n') {
            head_end = buf + i;
            break;
        }
    }
    if (head_end == NULL) {
        return 0;
    }
    const unsigned char *line = buf;
    while (line < head_end) {
        const unsigned char *eol = (const unsigned char *)memmem(line, (size_t)(head_end - line), "\r\n", 2);
        if (eol == NULL) break;
        if ((size_t)(eol - line) >= 12 && strncasecmp((const char *)line, "Connection:", 11) == 0) {
            const char *value = (const char *)line + 11;
            while (*value == ' ') value++;
            if (strncasecmp(value, "close", 5) == 0) return 1;
        }
        line = eol + 2;
    }
    return 0;
}

static void harvest_retry_ech(SSL *ssl, const char *host) {
    unsigned char *rt = NULL;
    size_t rtlen = 0;

    if (p_SSL_ech_get1_retry_config == NULL || p_CRYPTO_free == NULL) {
        return;
    }
    if (p_SSL_ech_get1_retry_config(ssl, &rt, &rtlen) != 1 || rt == NULL) {
        if (rt != NULL && p_CRYPTO_free != NULL) {
            p_CRYPTO_free(rt, __FILE__, __LINE__);
        }
        if (p_ERR_clear_error != NULL) {
            p_ERR_clear_error();
        }
        return;
    }
    if (rtlen > 0 && rtlen <= 3600) {
        unsigned char *copy = (unsigned char *)malloc(rtlen);
        if (copy != NULL) {
            memcpy(copy, rt, rtlen);
            pthread_mutex_lock(&g_retry_lock);
            if (g_retry_ech != NULL) {
                free(g_retry_ech);
            }
            g_retry_ech = copy;
            g_retry_ech_len = rtlen;
            snprintf(g_retry_host, sizeof(g_retry_host), "%s", host != NULL ? host : "");
            pthread_mutex_unlock(&g_retry_lock);
            set_error("边缘回传新的 ECH 配置（%zu 字节）", rtlen);
        }
    }
    p_CRYPTO_free(rt, __FILE__, __LINE__);
    if (p_ERR_clear_error != NULL) {
        p_ERR_clear_error();
    }
}

#define REQ_FLAG_NO_SNI 1
#define REQ_FLAG_INSECURE 2

static int pool_open(int slot, SSL_CTX *ctx, const char *ip, int port, const char *sni,
                     const char *host, const unsigned char *ech, size_t ech_len, int timeout_ms,
                     int flags) {
    g_phase = 3;
    int fd = connect_ip(ip, port, timeout_ms);
    if (fd < 0) {
        g_phase = 0;
        return ERR_CONNECT;
    }
    g_phase = 4;
    SSL *ssl = p_SSL_new(ctx);
    if (ssl == NULL) {
        close_tracked(fd);
        set_error("SSL_new 失败");
        return ERR_TLS;
    }
    g_phase = 5;
    if (p_SSL_set_fd(ssl, fd) != 1) {
        safe_ssl_free(ssl);
        close_tracked(fd);
        set_error("SSL_set_fd 失败");
        return ERR_TLS;
    }
    if ((flags & REQ_FLAG_INSECURE) && p_SSL_set_verify != NULL) {
        p_SSL_set_verify(ssl, 0, NULL);
    }
    g_phase = 6;
    if (!(flags & REQ_FLAG_NO_SNI) && sni != NULL && sni[0] != '\0') {
        if (p_SSL_ctrl(ssl, SSL_CTRL_SET_TLSEXT_HOSTNAME, TLSEXT_NAMETYPE_HOST_NAME, (void *)sni) != 1) {
            safe_ssl_free(ssl);
            close_tracked(fd);
            set_error("设置 SNI 失败");
            return ERR_TLS;
        }
    }
    g_phase = 7;
    if (!(flags & REQ_FLAG_INSECURE) && host != NULL && host[0] != '\0') {
        // 以前这里写成 `&& p_SSL_set1_host != NULL`：符号缺失时静默跳过主机名校验，
        // 只校验证书链，任何域名的合法证书都能通过。现在缺失即加载期失败，
        // 这里再判一次只是防线，不通过就直接报错。
        if (p_SSL_set1_host == NULL) {
            safe_ssl_free(ssl);
            close_tracked(fd);
            set_error("libssl 缺少 SSL_set1_host，拒绝建立不校验域名的连接");
            return ERR_TLS;
        }
        if (p_SSL_set1_host(ssl, host) != 1) {
            safe_ssl_free(ssl);
            close_tracked(fd);
            set_error("设置校验域名失败");
            return ERR_TLS;
        }
    }
    g_phase = 8;
    if (ech != NULL && ech_len > 0) {
        if (!ech_list_ok(ech, ech_len)) {
            safe_ssl_free(ssl);
            close_tracked(fd);
            set_error("ECH 配置结构不合法，已跳过");
            return ERR_TLS;
        }
        if (p_SSL_set1_ech_config_list == NULL) {
            safe_ssl_free(ssl);
            close_tracked(fd);
            set_error("当前 libssl 不支持 ECH");
            return ERR_TLS;
        }
        if (p_SSL_set1_ech_config_list(ssl, ech, ech_len) != 1) {
            safe_ssl_free(ssl);
            close_tracked(fd);
            set_error("应用 ECH 配置失败");
            return ERR_TLS;
        }
    }
    g_phase = 9;
    if (p_ERR_clear_error != NULL) p_ERR_clear_error();
    int rc = p_SSL_connect(ssl);
    if (rc != 1) {
        // SSL_get_error 必须拿到失败调用的返回值；原来这里传 0，取回来的是
        // ZERO_RETURN/SYSCALL 之类的假码，日志和 Java 侧"ECH 被拒"的启发式都不可靠。
        int code = p_SSL_get_error(ssl, rc);
        unsigned long reason = p_ERR_get_error ? p_ERR_get_error() : 0;
        char detail[256];
        detail[0] = '\0';
        if (reason != 0 && p_ERR_error_string_n != NULL) {
            p_ERR_error_string_n(reason, detail, sizeof(detail));
        }
        if (ech != NULL && ech_len > 0 && strcasestr(detail, "ech") != NULL) {
            g_phase = 10;
            harvest_retry_ech(ssl, host);
        }
        g_phase = 11;
        safe_ssl_free(ssl);
        close_tracked(fd);
        if (detail[0] != '\0') {
            set_error("TLS 握手失败(code=%d): %s", code, detail);
        } else {
            set_error("TLS 握手失败(code=%d)", code);
        }
        return ERR_TLS;
    }
    g_phase = 0;
    long verify = (flags & REQ_FLAG_INSECURE) ? 0 : p_SSL_get_verify_result(ssl);
    if (verify != 0) {
        safe_ssl_free(ssl);
        close_tracked(fd);
        set_error("证书校验失败(%ld)", verify);
        return ERR_VERIFY;
    }
    // 成功路径也要采集：边缘接受 ECH 时，新的 retry config 正是在
    // 握手成功后的 EncryptedExtensions 里下发的（原来只在失败路径采集，等于漏掉主路径）。
    if (ech != NULL && ech_len > 0) {
        harvest_retry_ech(ssl, host);
    }
    pthread_mutex_lock(&g_pool_lock);
    g_pool[slot].ssl = ssl;
    g_pool[slot].fd = fd;
    pthread_mutex_unlock(&g_pool_lock);
    return ERR_NONE;
}

static int exchange(int slot, const unsigned char *req, int req_len, unsigned char **out_io,
                    size_t *cap_io, size_t *used_out, int *keep, int timeout_ms) {
    SSL *ssl = g_pool[slot].ssl;
    int fd = g_pool[slot].fd;
    struct timeval tv;
    tv.tv_sec = timeout_ms / 1000;
    tv.tv_usec = (timeout_ms % 1000) * 1000;
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    // SO_RCVTIMEO 只管"单次 read 不返回"，每读一块就重新计时：慢慢滴数据的服务端
    // 能把整个请求拖到远超 timeout_ms。这里另记一个单调截止时间兜住总量。
    long long deadline = now_ms() + (long long)timeout_ms;
    g_phase = 12;
    if (!write_all(ssl, req, req_len, deadline)) {
        return ERR_IO;
    }
    g_phase = 13;
    size_t used = 0;
    int completed = 0;
    *keep = 0;
    while (!completed) {
        if (now_ms() > deadline) {
            set_error("读取超时");
            return ERR_IO;
        }
        if (used + READ_CHUNK > *cap_io) {
            size_t next = (*cap_io) * 2;
            if (next > MAX_BODY) next = MAX_BODY;
            if (used + READ_CHUNK > next) {
                set_error("响应超过上限");
                return ERR_IO;
            }
            unsigned char *grown = (unsigned char *)realloc(*out_io, next);
            if (grown == NULL) {
                set_error("内存不足");
                return ERR_IO;
            }
            *out_io = grown;
            *cap_io = next;
        }
        int n = p_SSL_read(ssl, (*out_io) + used, READ_CHUNK);
        if (n > 0) {
            used += (size_t)n;
            if (response_complete(*out_io, used)) {
                completed = 1;
                *keep = !server_close_requested(*out_io, used);
            }
            continue;
        }
        int code = p_SSL_get_error(ssl, n);
        if (code == SSL_ERROR_ZERO_RETURN) {
            completed = 1;
            break;
        }
        if (code == SSL_ERROR_SYSCALL) {
            if (n == 0 || errno != EAGAIN && errno != EWOULDBLOCK) {
                completed = 1;
                break;
            }
            set_error("读取超时");
            return ERR_IO;
        }
        if (code == SSL_ERROR_WANT_READ || code == SSL_ERROR_WANT_WRITE) {
            continue;
        }
        set_error("SSL_read 失败(code=%d)", code);
        return ERR_IO;
    }
    if (used == 0) {
        set_error("连接被对端关闭");
        return ERR_IO;
    }
    *used_out = used;
    return ERR_NONE;
}

JNIEXPORT jbyteArray JNICALL Java_com_nightread_pixiv_net_EchNative_nativeRequest(
        JNIEnv *env, jobject thiz,
        jstring jip, jint jport, jstring jsni, jstring jhost,
        jbyteArray jech, jstring jca, jbyteArray jreq, jint jtimeout, jintArray jerr, jint jflags) {

    int err = ERR_NONE;
    jbyteArray result = NULL;
    unsigned char *out = NULL;
    size_t out_cap = INITIAL_BODY;
    unsigned char *req = NULL;
    unsigned char *ech = NULL;
    char key[320];

    const char *ip = jip != NULL ? (*env)->GetStringUTFChars(env, jip, NULL) : NULL;
    const char *sni = jsni != NULL ? (*env)->GetStringUTFChars(env, jsni, NULL) : NULL;
    const char *host = jhost != NULL ? (*env)->GetStringUTFChars(env, jhost, NULL) : NULL;
    const char *ca = jca != NULL ? (*env)->GetStringUTFChars(env, jca, NULL) : NULL;

    if (ip == NULL || sni == NULL || host == NULL || ca == NULL || jreq == NULL) {
        err = ERR_ARGS;
        set_error("参数不完整");
        goto done;
    }

    jsize req_len = (*env)->GetArrayLength(env, jreq);
    if (req_len <= 0) {
        err = ERR_ARGS;
        set_error("请求为空");
        goto done;
    }
    req = (unsigned char *)malloc((size_t)req_len);
    if (req == NULL) {
        err = ERR_IO;
        set_error("内存不足");
        goto done;
    }
    (*env)->GetByteArrayRegion(env, jreq, 0, req_len, (jbyte *)req);

    jsize ech_len = 0;
    if (jech != NULL) {
        ech_len = (*env)->GetArrayLength(env, jech);
        if (ech_len > 0) {
            ech = (unsigned char *)malloc((size_t)ech_len);
            if (ech == NULL) {
                err = ERR_IO;
                set_error("内存不足");
                goto done;
            }
            (*env)->GetByteArrayRegion(env, jech, 0, ech_len, (jbyte *)ech);
        }
    }

    if (g_ssl_lib == NULL) {
        err = ERR_LIB;
        set_error("未加载 OpenSSL");
        goto done;
    }

    g_phase = 1;
    SSL_CTX *ctx = client_context(ca);
    g_phase = 0;
    if (ctx == NULL) {
        err = ERR_TLS;
        goto done;
    }

    snprintf(key, sizeof(key), "%s:%d|%s|f%d", ip, (int)jport, sni, (int)jflags);
    out = (unsigned char *)malloc(INITIAL_BODY);
    if (out == NULL) {
        err = ERR_IO;
        set_error("内存不足");
        goto done;
    }

    g_guard_active = 1;
    g_guard_slot = -1;
    if (sigsetjmp(g_guard_jmp, 1) != 0) {
        if (g_guard_slot >= 0) {
            pthread_mutex_lock(&g_pool_lock);
            int broken_fd = g_pool[g_guard_slot].fd;
            g_pool[g_guard_slot].ssl = NULL;
            g_pool[g_guard_slot].fd = -1;
            g_pool[g_guard_slot].busy = 0;
            g_pool[g_guard_slot].key[0] = '\0';
            pthread_mutex_unlock(&g_pool_lock);
            if (broken_fd >= 0) close_tracked(broken_fd);
            g_guard_slot = -1;
        }
        err = ERR_TLS;
        if (g_ssl_free_aborted) {
            set_error("原生 SSL_free 触发中止，已泄漏该连接并弃用上下文");
        } else {
            set_error("原生握手被信号中断，已隔离本次请求");
        }
        goto done;
    }

    for (int attempt = 0; attempt < 2; attempt++) {
        int slot = pool_reserve(key);
        g_guard_slot = slot;
        if (slot < 0) {
            err = ERR_TLS;
            set_error("连接池已满");
            break;
        }
        pthread_mutex_lock(&g_pool_lock);
        int need_open = (g_pool[slot].ssl == NULL);
        pthread_mutex_unlock(&g_pool_lock);
        if (need_open) {
            int opened = pool_open(slot, ctx, ip, (int)jport, sni, host, ech, (size_t)ech_len, jtimeout, (int)jflags);
            if (opened != ERR_NONE) {
                pool_release(slot, 0);
                err = opened;
                if (attempt == 0) {
                    err = ERR_NONE;
                    continue;
                }
                break;
            }
        }
        size_t used = 0;
        int keep = 0;
        int rc = exchange(slot, req, req_len, &out, &out_cap, &used, &keep, jtimeout);
        if (rc == ERR_NONE) {
            result = (*env)->NewByteArray(env, (jsize)used);
            if (result == NULL) {
                pool_release(slot, 0);
                err = ERR_IO;
                set_error("响应分配失败");
                break;
            }
            (*env)->SetByteArrayRegion(env, result, 0, (jsize)used, (jbyte *)out);
            pool_release(slot, keep);
            err = ERR_NONE;
            break;
        }
        pool_release(slot, 0);
        g_guard_slot = -1;
        err = rc;
        if (attempt == 0) {
            err = ERR_NONE;
            continue;
        }
        break;
    }

done:
    g_phase = 14;
    g_guard_active = 0;
    g_guard_slot = -1;
    if (jerr != NULL && (*env)->GetArrayLength(env, jerr) >= 1) {
        jint code = (jint)err;
        (*env)->SetIntArrayRegion(env, jerr, 0, 1, &code);
    }
    if (out != NULL) free(out);
    if (req != NULL) free(req);
    if (ech != NULL) free(ech);
    if (ip != NULL) (*env)->ReleaseStringUTFChars(env, jip, ip);
    if (sni != NULL) (*env)->ReleaseStringUTFChars(env, jsni, sni);
    if (host != NULL) (*env)->ReleaseStringUTFChars(env, jhost, host);
    if (ca != NULL) (*env)->ReleaseStringUTFChars(env, jca, ca);
    return result;
}
