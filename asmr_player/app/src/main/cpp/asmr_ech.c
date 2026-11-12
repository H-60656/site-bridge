#include <jni.h>
#include <android/log.h>

#include <openssl/ssl.h>
#include <openssl/err.h>
#include <openssl/x509v3.h>

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <unistd.h>
#include <pthread.h>

#define TAG "AsmrEch"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define MAX_HEADER 16384
#define READ_CHUNK 65536
#define CONNECT_TIMEOUT_MS 8000
#define IO_TIMEOUT_SEC 25

typedef struct {
    int fd;
    SSL *ssl;
    int chunked;
    int eof;
    long remaining;
    char *head;
    size_t head_len;
    size_t head_off;
    int status;
    char content_type[192];
    char content_range[128];
    char content_length[32];
} Conn;

static SSL_CTX *g_ctx = NULL;
static pthread_mutex_t g_ctx_lock = PTHREAD_MUTEX_INITIALIZER;
/* 每线程独立的 last error：open 与 lastError 在同一线程同步调用，避免并发请求互相覆盖。 */
static __thread char tls_last_error[256];
static int g_strict = 0;

static void set_last_error(const char *fmt, ...) {
    va_list args;
    va_start(args, fmt);
    vsnprintf(tls_last_error, sizeof(tls_last_error), fmt, args);
    va_end(args);
}

static void ensure_ctx(void) {
    if (g_ctx) return;
    g_ctx = SSL_CTX_new(TLS_client_method());
    if (!g_ctx) return;
    SSL_CTX_set_min_proto_version(g_ctx, TLS1_2_VERSION);
    static const unsigned char alpn[] = {8, 'h', 't', 't', 'p', '/', '1', '.', '1'};
    SSL_CTX_set_alpn_protos(g_ctx, alpn, sizeof(alpn));
    SSL_CTX_set_mode(g_ctx, SSL_MODE_AUTO_RETRY);
    if (g_strict && SSL_CTX_load_verify_locations(g_ctx, NULL, "/system/etc/security/cacerts") == 1) {
        SSL_CTX_set_verify(g_ctx, SSL_VERIFY_PEER, NULL);
    } else {
        if (g_strict) LOGE("system CA load failed, fallback to encryption only");
        SSL_CTX_set_verify(g_ctx, SSL_VERIFY_NONE, NULL);
    }
}

/* 返回带新增引用的 SSL_CTX：调用方用完必须 SSL_CTX_free。
   g_ctx 的构建与释放由 g_ctx_lock 保护；setStrict 只释放全局引用，
   已 acquire 的请求各自持有引用，因此并发 open 不会 use-after-free。 */
static SSL_CTX *acquire_ctx(int *out_strict) {
    pthread_mutex_lock(&g_ctx_lock);
    ensure_ctx();
    if (out_strict) *out_strict = g_strict;
    SSL_CTX *result = g_ctx;
    if (result && g_strict && SSL_CTX_get_verify_mode(result) == SSL_VERIFY_NONE) {
        set_last_error("strict tls unavailable: system CA store could not be loaded");
        result = NULL;
    }
    if (result && SSL_CTX_up_ref(result) != 1) result = NULL;
    pthread_mutex_unlock(&g_ctx_lock);
    return result;
}

static int b64_decode(const char *in, unsigned char *out, size_t out_cap) {
    size_t len = strlen(in);
    size_t o = 0;
    int val = 0, bits = 0;
    for (size_t i = 0; i < len; i++) {
        char c = in[i];
        int d;
        if (c >= 'A' && c <= 'Z') d = c - 'A';
        else if (c >= 'a' && c <= 'z') d = c - 'a' + 26;
        else if (c >= '0' && c <= '9') d = c - '0' + 52;
        else if (c == '+') d = 62;
        else if (c == '/') d = 63;
        else if (c == '=') break;
        else continue;
        val = (val << 6) | d;
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            if (o < out_cap) out[o++] = (unsigned char) ((val >> bits) & 0xFF);
        }
    }
    return (int) o;
}

static int connect_with_timeout(const char *ip, int port) {
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t) port);
    if (inet_pton(AF_INET, ip, &addr.sin_addr) != 1) return -1;

    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    fcntl(fd, F_SETFL, fcntl(fd, F_GETFL, 0) | O_NONBLOCK);
    int rc = connect(fd, (struct sockaddr *) &addr, sizeof(addr));
    if (rc != 0 && errno != EINPROGRESS) {
        close(fd);
        return -1;
    }
    if (rc != 0) {
        struct pollfd pfd = {fd, POLLOUT, 0};
        if (poll(&pfd, 1, CONNECT_TIMEOUT_MS) <= 0) {
            close(fd);
            return -1;
        }
        int err = 0;
        socklen_t elen = sizeof(err);
        getsockopt(fd, SOL_SOCKET, SO_ERROR, &err, &elen);
        if (err != 0) {
            close(fd);
            return -1;
        }
    }
    fcntl(fd, F_SETFL, fcntl(fd, F_GETFL, 0) & ~O_NONBLOCK);
    struct timeval tv;
    tv.tv_sec = IO_TIMEOUT_SEC;
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    return fd;
}

static int ssl_read_into(Conn *c, char *buf, int cap) {
    int n = SSL_read(c->ssl, buf, cap);
    if (n <= 0) {
        int err = SSL_get_error(c->ssl, n);
        if (err == SSL_ERROR_ZERO_RETURN) return 0;
        return -1;
    }
    return n;
}

static int send_all(SSL *ssl, const char *data, size_t len) {
    size_t off = 0;
    while (off < len) {
        int n = SSL_write(ssl, data + off, (int) (len - off));
        if (n <= 0) return -1;
        off += (size_t) n;
    }
    return 0;
}

static char *header_value(const char *head, const char *name, char *out, size_t cap) {
    size_t nlen = strlen(name);
    const char *line = strstr(head, "\r\n");
    while (line) {
        line += 2;
        if (!strncasecmp(line, name, nlen) && line[nlen] == ':') {
            const char *v = line + nlen + 1;
            while (*v == ' ') v++;
            size_t i = 0;
            while (v[i] && v[i] != '\r' && i + 1 < cap) {
                out[i] = v[i];
                i++;
            }
            out[i] = 0;
            return out;
        }
        line = strstr(line, "\r\n");
    }
    return NULL;
}

static void conn_free(Conn *c) {
    if (!c) return;
    if (c->ssl) {
        SSL_shutdown(c->ssl);
        SSL_free(c->ssl);
    }
    if (c->fd >= 0) close(c->fd);
    free(c->head);
    free(c);
}

JNIEXPORT jlong JNICALL
Java_com_asmr_player_data_remote_EchNative_open(
        JNIEnv *env, jobject thiz, jstring jhost, jstring jpath, jstring jip,
        jstring jech, jstring jrange, jstring jua) {
    (void) thiz;
    tls_last_error[0] = '\0';
    int strict_snapshot = 0;
    SSL_CTX *ctx = acquire_ctx(&strict_snapshot);
    if (!ctx) return 0;

    const char *host = (*env)->GetStringUTFChars(env, jhost, NULL);
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    const char *ip = (*env)->GetStringUTFChars(env, jip, NULL);
    const char *ech = (*env)->GetStringUTFChars(env, jech, NULL);
    const char *range = jrange ? (*env)->GetStringUTFChars(env, jrange, NULL) : NULL;
    const char *ua = jua ? (*env)->GetStringUTFChars(env, jua, NULL) : "Mozilla/5.0 (Linux; Android 14) Chrome/124.0 Mobile Safari/537.36";

    Conn *c = NULL;
    if (!host || !path || !ip || !ech || (jrange && !range) || (jua && !ua)) {
        set_last_error("out of memory while reading arguments");
        goto fail;
    }

    c = calloc(1, sizeof(Conn));
    if (!c) goto fail;
    c->fd = -1;

    int rfd = connect_with_timeout(ip, 443);
    if (rfd < 0) {
        LOGE("connect %s failed", ip);
        set_last_error("connect %s failed", ip);
        goto fail;
    }
    c->fd = rfd;

    int verify_enabled = (SSL_CTX_get_verify_mode(ctx) != SSL_VERIFY_NONE);
    int handshake_ok = 0;
    char err_buf[256] = "";
    for (int attempt = 0; attempt < 3 && !handshake_ok; attempt++) {
        if (attempt > 0) {
            if (c->ssl) {
                SSL_free(c->ssl);
                c->ssl = NULL;
            }
            if (c->fd >= 0) close(c->fd);
            c->fd = connect_with_timeout(ip, 443);
            if (c->fd < 0) {
                set_last_error("connect %s failed on retry", ip);
                break;
            }
        }
        c->ssl = SSL_new(ctx);
        if (!c->ssl) break;
        SSL_set_fd(c->ssl, c->fd);
        SSL_set_tlsext_host_name(c->ssl, host);
        int use_ech = (attempt == 0);
        if (use_ech && ech && *ech) {
            unsigned char raw[1024];
            int raw_len = b64_decode(ech, raw, sizeof(raw));
            if (raw_len > 0 && SSL_set1_ech_config_list(c->ssl, raw, (size_t) raw_len) != 1) {
                LOGE("ech config rejected, fallback to plain SNI");
                use_ech = 0;
            }
        }
        // 严格模式：三段回退全程强制校验证书链，不再在最后一段降级为不校验。
        int use_verify = verify_enabled;
        SSL_set_verify(c->ssl, use_verify ? SSL_VERIFY_PEER : SSL_VERIFY_NONE, NULL);
        ERR_clear_error();
        if (SSL_connect(c->ssl) == 1) {
            handshake_ok = 1;
            if (attempt > 0) LOGE("tls handshake recovered on attempt %d (ech=%d verify=%d)",
                                  attempt, use_ech, use_verify);
            break;
        }
        ERR_error_string_n(ERR_get_error(), err_buf, sizeof(err_buf));
        LOGE("tls handshake attempt %d failed: %s (ech=%d verify=%d)",
             attempt, err_buf, use_ech, use_verify);
        if (attempt == 0 && !verify_enabled && !use_ech) break;
    }
    if (!handshake_ok) {
        set_last_error("tls handshake failed: %s", err_buf);
        goto fail;
    }
    {
        X509 *peer = SSL_get_peer_certificate(c->ssl);
        if (!peer) {
            LOGE("no peer certificate for %s", host);
            set_last_error("no peer certificate for %s", host);
            goto fail;
        }
        int host_ok = X509_check_host(peer, host, 0,
                                      X509_CHECK_FLAG_NO_PARTIAL_WILDCARDS, NULL);
        if (host_ok != 1) {
            char subject[256];
            X509_NAME_oneline(X509_get_subject_name(peer), subject, sizeof(subject));
            LOGE("hostname mismatch for %s, cert=%s (strict=%d)", host, subject, strict_snapshot);
            set_last_error("hostname mismatch for %s, cert=%s", host, subject);
            if (strict_snapshot) {
                X509_free(peer);
                goto fail;
            }
        }
        X509_free(peer);
    }

    // 请求头按参数实际长度动态分配，避免超长 path/range 被固定 2048 缓冲截断成畸形请求。
    const char *fmt = (range && *range)
        ? "GET %s HTTP/1.1\r\nHost: %s\r\nUser-Agent: %s\r\nAccept: */*\r\n"
          "Accept-Encoding: identity\r\nConnection: close\r\nRange: %s\r\n\r\n"
        : "GET %s HTTP/1.1\r\nHost: %s\r\nUser-Agent: %s\r\nAccept: */*\r\n"
          "Accept-Encoding: identity\r\nConnection: close\r\n\r\n";
    int need = (range && *range)
        ? snprintf(NULL, 0, fmt, path, host, ua, range)
        : snprintf(NULL, 0, fmt, path, host, ua);
    if (need < 0) {
        set_last_error("request format error");
        goto fail;
    }
    size_t req_cap = (size_t) need + 1;
    char *req = malloc(req_cap);
    if (!req) {
        set_last_error("out of memory building request");
        goto fail;
    }
    if (range && *range) {
        snprintf(req, req_cap, fmt, path, host, ua, range);
    } else {
        snprintf(req, req_cap, fmt, path, host, ua);
    }
    set_last_error("request send failed");
    int send_rc = send_all(c->ssl, req, strlen(req));
    free(req);
    if (send_rc != 0) goto fail;

    set_last_error("response header read failed");
    c->head = calloc(1, MAX_HEADER);
    if (!c->head) goto fail;
    while (c->head_len < MAX_HEADER - 1) {
        int n = ssl_read_into(c, c->head + c->head_len, (int) (MAX_HEADER - 1 - c->head_len));
        if (n < 0) goto fail;
        if (n == 0) break;
        c->head_len += (size_t) n;
        c->head[c->head_len] = 0;
        if (strstr(c->head, "\r\n\r\n")) break;
    }
    char *sep = strstr(c->head, "\r\n\r\n");
    if (!sep) goto fail;
    c->head_off = (size_t) (sep + 4 - c->head);

    sscanf(c->head, "HTTP/%*d.%*d %d", &c->status);

    char tmp[192];
    if (header_value(c->head, "Transfer-Encoding", tmp, sizeof(tmp))) {
        c->chunked = strstr(tmp, "chunked") != NULL;
    } else {
        c->chunked = 0;
    }
    if (header_value(c->head, "Content-Length", c->content_length, sizeof(c->content_length))) {
        c->remaining = atol(c->content_length);
    } else {
        c->remaining = -1;
    }
    header_value(c->head, "Content-Type", c->content_type, sizeof(c->content_type));
    header_value(c->head, "Content-Range", c->content_range, sizeof(c->content_range));

    if (host) (*env)->ReleaseStringUTFChars(env, jhost, host);
    if (path) (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (ip) (*env)->ReleaseStringUTFChars(env, jip, ip);
    if (ech) (*env)->ReleaseStringUTFChars(env, jech, ech);
    if (range) (*env)->ReleaseStringUTFChars(env, jrange, range);
    if (jua && ua) (*env)->ReleaseStringUTFChars(env, jua, ua);
    SSL_CTX_free(ctx);
    return (jlong) (intptr_t) c;

fail:
    conn_free(c);
    if (host) (*env)->ReleaseStringUTFChars(env, jhost, host);
    if (path) (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (ip) (*env)->ReleaseStringUTFChars(env, jip, ip);
    if (ech) (*env)->ReleaseStringUTFChars(env, jech, ech);
    if (range) (*env)->ReleaseStringUTFChars(env, jrange, range);
    if (jua && ua) (*env)->ReleaseStringUTFChars(env, jua, ua);
    SSL_CTX_free(ctx);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_asmr_player_data_remote_EchNative_setStrict(JNIEnv *env, jobject thiz, jboolean strict) {
    (void) env; (void) thiz;
    int next = strict ? 1 : 0;
    pthread_mutex_lock(&g_ctx_lock);
    if (next != g_strict) {
        g_strict = next;
        // 只释放全局引用；并发 open 已通过 acquire_ctx 持有各自引用，不受影响。
        if (g_ctx) {
            SSL_CTX_free(g_ctx);
            g_ctx = NULL;
        }
    }
    pthread_mutex_unlock(&g_ctx_lock);
}

JNIEXPORT jint JNICALL
Java_com_asmr_player_data_remote_EchNative_status(JNIEnv *env, jobject thiz, jlong h) {
    (void) env; (void) thiz;
    Conn *c = (Conn *) (intptr_t) h;
    return c ? c->status : 0;
}

JNIEXPORT jstring JNICALL
Java_com_asmr_player_data_remote_EchNative_header(JNIEnv *env, jobject thiz, jlong h, jstring jname) {
    (void) thiz;
    Conn *c = (Conn *) (intptr_t) h;
    if (!c) return NULL;
    const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
    if (!name) return NULL;
    char out[192];
    char *found = NULL;
    if (!strcasecmp(name, "content-type")) {
        found = c->content_type[0] ? c->content_type : NULL;
    } else if (!strcasecmp(name, "content-range")) {
        found = c->content_range[0] ? c->content_range : NULL;
    } else if (!strcasecmp(name, "content-length")) {
        found = c->content_length[0] ? c->content_length : NULL;
    }
    if (!found) found = header_value(c->head, name, out, sizeof(out));
    (*env)->ReleaseStringUTFChars(env, jname, name);
    return found ? (*env)->NewStringUTF(env, found) : NULL;
}

static int read_body(Conn *c, char *out, int cap) {
    if (c->eof) return -1;
    if (c->remaining == 0 && !c->chunked) return -1;

    if (c->head_off < c->head_len) {
        int avail = (int) (c->head_len - c->head_off);
        int take = avail < cap ? avail : cap;
        memcpy(out, c->head + c->head_off, (size_t) take);
        c->head_off += (size_t) take;
        if (c->remaining > 0) c->remaining -= take;
        return take;
    }

    int n = ssl_read_into(c, out, cap);
    if (n <= 0) {
        c->eof = 1;
        return -1;
    }
    if (c->remaining > 0) c->remaining -= n;
    return n;
}

JNIEXPORT jint JNICALL
Java_com_asmr_player_data_remote_EchNative_read(JNIEnv *env, jobject thiz, jlong h, jbyteArray jbuf) {
    (void) thiz;
    Conn *c = (Conn *) (intptr_t) h;
    if (!c) return -1;
    jint cap = (*env)->GetArrayLength(env, jbuf);
    if (cap <= 0) return 0;
    char *buf = malloc((size_t) cap);
    if (!buf) return -1;

    int total = 0;
    while (total < cap) {
        int n = read_body(c, buf + total, cap - total);
        if (n <= 0) break;
        total += n;
        if (!c->chunked) break;
    }
    if (total > 0) {
        (*env)->SetByteArrayRegion(env, jbuf, 0, total, (jbyte *) buf);
    }
    free(buf);
    return total > 0 ? total : -1;
}

JNIEXPORT void JNICALL
Java_com_asmr_player_data_remote_EchNative_close(JNIEnv *env, jobject thiz, jlong h) {
    (void) env; (void) thiz;
    Conn *c = (Conn *) (intptr_t) h;
    conn_free(c);
}

JNIEXPORT jstring JNICALL
Java_com_asmr_player_data_remote_EchNative_lastError(JNIEnv *env, jobject thiz) {
    (void) thiz;
    if (tls_last_error[0] == '\0') return NULL;
    return (*env)->NewStringUTF(env, tls_last_error);
}
