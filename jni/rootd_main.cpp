// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

#include "rootd_protocol.h"

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <csignal>
#include <cstdarg>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <memory>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <vector>

#include <dirent.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/fs.h>
#include <linux/loop.h>
#include <poll.h>
#include <sched.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/file.h>
#include <sys/inotify.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <unistd.h>

#if defined(__ANDROID__) && !defined(AVIUM_ROOTD_STATIC)
#include <android/log.h>
#endif

extern char** environ;

namespace {

using namespace avium::rootd;

constexpr const char* kLogTag = "avium_rootd";
constexpr int kMaxConcurrentWorkers = 8;
constexpr uint32_t kMaxReadFileBytes = 12u * 1024u * 1024u;
constexpr int64_t kMaxSuperHeaderBytes = 8LL * 1024LL * 1024LL;
constexpr size_t kMaxExecOutputBytes = 4u * 1024u * 1024u;
constexpr size_t kCopyBufferBytes = 256u * 1024u;

bool g_foreground = false;
uid_t g_expected_uid = 0;
uint64_t g_start_wall_ms = 0;
uint64_t g_start_mono_ms = 0;

std::atomic<bool> g_shutdown_requested{false};
std::atomic<int> g_shutdown_eventfd{-1};
std::atomic<uint32_t> g_active_clients{0};
std::atomic<uint32_t> g_active_jobs{0};

std::mutex g_clients_mu;
std::set<int> g_active_client_fds;

enum class LogLevel { Info, Warn, Error };

void log_msg(LogLevel level, const char* fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
#if defined(__ANDROID__) && !defined(AVIUM_ROOTD_STATIC)
    int prio = ANDROID_LOG_INFO;
    if (level == LogLevel::Warn) prio = ANDROID_LOG_WARN;
    else if (level == LogLevel::Error) prio = ANDROID_LOG_ERROR;
    __android_log_vprint(prio, kLogTag, fmt, ap);
#else
    if (g_foreground) {
        const char* prefix = "I";
        if (level == LogLevel::Warn) prefix = "W";
        else if (level == LogLevel::Error) prefix = "E";
        std::fprintf(stderr, "[%s/%s] ", prefix, kLogTag);
        std::vfprintf(stderr, fmt, ap);
        std::fputc('\n', stderr);
    }
#endif
    va_end(ap);
}

uint64_t now_wall_ms() {
    using namespace std::chrono;
    return static_cast<uint64_t>(
        duration_cast<milliseconds>(system_clock::now().time_since_epoch()).count());
}

uint64_t now_mono_ms() {
    using namespace std::chrono;
    return static_cast<uint64_t>(
        duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
}

void signal_shutdown_eventfd() {
    int efd = g_shutdown_eventfd.load(std::memory_order_acquire);
    if (efd >= 0) {
        uint64_t one = 1;
        ssize_t ignored = ::write(efd, &one, sizeof(one));
        (void)ignored;
    }
}

void on_term_signal(int /*sig*/) {
    g_shutdown_requested.store(true, std::memory_order_release);
    signal_shutdown_eventfd();
}

void request_shutdown() {
    g_shutdown_requested.store(true, std::memory_order_release);
    signal_shutdown_eventfd();
    std::lock_guard<std::mutex> lk(g_clients_mu);
    for (int fd : g_active_client_fds) {
        ::shutdown(fd, SHUT_RDWR);
    }
}

// ============================================================================
// Low-level I/O & string helpers
// ============================================================================

bool read_exact(int fd, uint8_t* buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t r = ::read(fd, buf + off, len - off);
        if (r > 0) {
            off += static_cast<size_t>(r);
        } else if (r == 0) {
            return false;
        } else {
            if (errno == EINTR) continue;
            return false;
        }
    }
    return true;
}

bool write_exact(int fd, const uint8_t* buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t w = ::write(fd, buf + off, len - off);
        if (w > 0) {
            off += static_cast<size_t>(w);
        } else if (w < 0) {
            if (errno == EINTR) continue;
            return false;
        } else {
            return false;
        }
    }
    return true;
}

int write_exact_errno(int fd, const uint8_t* buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t w = ::write(fd, buf + off, len - off);
        if (w > 0) {
            off += static_cast<size_t>(w);
        } else if (w < 0) {
            if (errno == EINTR) continue;
            return errno;
        } else {
            return EIO;
        }
    }
    return 0;
}

std::string trim_trailing(std::string s) {
    while (!s.empty()) {
        char c = s.back();
        if (c == '\0' || c == '\n' || c == '\r' || c == ' ' || c == '\t') {
            s.pop_back();
        } else {
            break;
        }
    }
    return s;
}

std::string read_small_text_file(const char* path, size_t max_bytes = 4096) {
    int fd = ::open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return "";
    std::string out;
    out.resize(max_bytes);
    size_t total = 0;
    while (total < max_bytes) {
        ssize_t r = ::read(fd, out.data() + total, max_bytes - total);
        if (r > 0) {
            total += static_cast<size_t>(r);
        } else if (r == 0) {
            break;
        } else {
            if (errno == EINTR) continue;
            break;
        }
    }
    ::close(fd);
    out.resize(total);
    return out;
}

std::string read_selinux_context() {
    return trim_trailing(read_small_text_file("/proc/self/attr/current", 512));
}

std::string resolve_realpath(const std::string& path) {
    char buf[PATH_MAX];
    if (::realpath(path.c_str(), buf) != nullptr) {
        return std::string(buf);
    }
    return path;
}

std::string path_basename(const std::string& path) {
    auto pos = path.find_last_of('/');
    if (pos == std::string::npos) return path;
    return path.substr(pos + 1);
}

bool starts_with(const std::string& s, const char* prefix) {
    size_t n = std::strlen(prefix);
    return s.size() >= n && std::memcmp(s.data(), prefix, n) == 0;
}

bool is_all_digits(const std::string& s) {
    if (s.empty()) return false;
    for (char c : s) {
        if (c < '0' || c > '9') return false;
    }
    return true;
}

std::string resolve_lower_fs_path(const std::string& path) {
    if (path.empty()) return path;

    auto exists_candidate = [](const std::string& cand) -> bool {
        struct stat st{};
        return ::lstat(cand.c_str(), &st) == 0;
    };

    // 1. /sdcard or /sdcard/... -> /data/media/0[/...]
    if (path == "/sdcard") {
        std::string cand = "/data/media/0";
        if (exists_candidate(cand)) return cand;
    } else if (path.compare(0, 8, "/sdcard/") == 0) {
        std::string cand = "/data/media/0" + path.substr(7);
        if (exists_candidate(cand)) return cand;
    }

    // 2. /storage/self/primary or /storage/self/primary/... -> /data/media/0[/...]
    constexpr const char* kSelfPrimary = "/storage/self/primary";
    constexpr size_t kSelfPrimaryLen = 21;
    if (path == kSelfPrimary) {
        std::string cand = "/data/media/0";
        if (exists_candidate(cand)) return cand;
    } else if (path.size() > kSelfPrimaryLen &&
               path.compare(0, kSelfPrimaryLen, kSelfPrimary) == 0 &&
               path[kSelfPrimaryLen] == '/') {
        std::string cand = "/data/media/0" + path.substr(kSelfPrimaryLen);
        if (exists_candidate(cand)) return cand;
    }

    // 3. /storage/emulated/<digits>[/...] -> /data/media/<digits>[/...]
    constexpr const char* kEmulatedPrefix = "/storage/emulated/";
    constexpr size_t kEmulatedPrefixLen = 18;
    if (path.size() > kEmulatedPrefixLen &&
        path.compare(0, kEmulatedPrefixLen, kEmulatedPrefix) == 0) {
        size_t slash = path.find('/', kEmulatedPrefixLen);
        std::string user_id = (slash == std::string::npos)
            ? path.substr(kEmulatedPrefixLen)
            : path.substr(kEmulatedPrefixLen, slash - kEmulatedPrefixLen);
        if (is_all_digits(user_id)) {
            std::string tail = (slash == std::string::npos) ? std::string() : path.substr(slash);
            std::string cand = "/data/media/" + user_id + tail;
            if (exists_candidate(cand)) return cand;
        }
    }

    // 4. /storage/<uuid>[/...] (uuid != "emulated" && uuid != "self")
    //    -> /mnt/media_rw/<uuid>[/...] (fallback: /mnt/pass_through/0/<uuid>[/...])
    constexpr const char* kStoragePrefix = "/storage/";
    constexpr size_t kStoragePrefixLen = 9;
    if (path.size() > kStoragePrefixLen &&
        path.compare(0, kStoragePrefixLen, kStoragePrefix) == 0) {
        size_t slash = path.find('/', kStoragePrefixLen);
        std::string vol = (slash == std::string::npos)
            ? path.substr(kStoragePrefixLen)
            : path.substr(kStoragePrefixLen, slash - kStoragePrefixLen);
        if (!vol.empty() && vol != "emulated" && vol != "self") {
            std::string tail = (slash == std::string::npos) ? std::string() : path.substr(slash);
            std::string cand1 = "/mnt/media_rw/" + vol + tail;
            if (exists_candidate(cand1)) return cand1;
            std::string cand2 = "/mnt/pass_through/0/" + vol + tail;
            if (exists_candidate(cand2)) return cand2;
        }
    }

    return path;
}

std::string resolve_lower_fs_path_for_create(const std::string& path) {
    if (path.empty()) return path;
    std::string direct = resolve_lower_fs_path(path);
    if (direct != path) return direct;

    std::string trimmed = path;
    while (trimmed.size() > 1 && trimmed.back() == '/') {
        trimmed.pop_back();
    }

    std::string cur = trimmed;
    std::string suffix;
    while (true) {
        auto slash = cur.find_last_of('/');
        if (slash == std::string::npos || slash == 0) break;
        std::string base = cur.substr(slash + 1);
        std::string parent = cur.substr(0, slash);
        suffix = "/" + base + suffix;

        std::string lower_parent = resolve_lower_fs_path(parent);
        if (lower_parent != parent) {
            struct stat st{};
            if (::stat(lower_parent.c_str(), &st) == 0 && S_ISDIR(st.st_mode)) {
                return lower_parent + suffix;
            }
        }
        cur = parent;
    }
    return path;
}

// ============================================================================
// Block device, /proc/mounts, and filesystem magic probing
// ============================================================================

int64_t get_block_dev_size_fd(int fd, const std::string& real_path) {
    std::string base = path_basename(real_path);
    if (!base.empty()) {
        std::string sys_path = "/sys/class/block/" + base + "/size";
        std::string text = trim_trailing(read_small_text_file(sys_path.c_str(), 128));
        if (!text.empty()) {
            char* end = nullptr;
            unsigned long long sectors = std::strtoull(text.c_str(), &end, 10);
            if (end != text.c_str() && sectors > 0) {
                return static_cast<int64_t>(sectors) * 512LL;
            }
        }
    }
    if (fd >= 0) {
        uint64_t bytes = 0;
        if (::ioctl(fd, BLKGETSIZE64, &bytes) == 0 && bytes > 0) {
            return static_cast<int64_t>(bytes);
        }
    }
    return 0;
}

int64_t get_block_dev_size(const std::string& real_path) {
    int64_t sz = get_block_dev_size_fd(-1, real_path);
    if (sz > 0) return sz;
    int fd = ::open(real_path.c_str(), O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return 0;
    uint64_t bytes = 0;
    if (::ioctl(fd, BLKGETSIZE64, &bytes) == 0) {
        sz = static_cast<int64_t>(bytes);
    }
    ::close(fd);
    return sz;
}

std::string unescape_mount_field(const std::string& in) {
    std::string out;
    out.reserve(in.size());
    for (size_t i = 0; i < in.size(); ++i) {
        if (in[i] == '\\' && i + 3 < in.size() &&
            in[i + 1] >= '0' && in[i + 1] <= '7' &&
            in[i + 2] >= '0' && in[i + 2] <= '7' &&
            in[i + 3] >= '0' && in[i + 3] <= '7') {
            int val = ((in[i + 1] - '0') << 6) |
                      ((in[i + 2] - '0') << 3) |
                      (in[i + 3] - '0');
            out.push_back(static_cast<char>(val));
            i += 3;
        } else {
            out.push_back(in[i]);
        }
    }
    return out;
}

struct MountInfo {
    std::string mount_point;
    std::string fs_type;
    bool read_only = false;
};

bool parse_mount_ro(const std::string& opts) {
    size_t start = 0;
    while (start <= opts.size()) {
        size_t comma = opts.find(',', start);
        std::string tok = (comma == std::string::npos)
                              ? opts.substr(start)
                              : opts.substr(start, comma - start);
        if (tok == "ro") return true;
        if (tok == "rw") return false;
        if (comma == std::string::npos) break;
        start = comma + 1;
    }
    return false;
}

std::unordered_map<std::string, MountInfo> parse_proc_mounts() {
    std::unordered_map<std::string, MountInfo> map;
    std::string content = read_small_text_file("/proc/mounts", 512 * 1024);
    size_t pos = 0;
    while (pos < content.size()) {
        size_t nl = content.find('\n', pos);
        std::string line = (nl == std::string::npos)
                               ? content.substr(pos)
                               : content.substr(pos, nl - pos);
        pos = (nl == std::string::npos) ? content.size() : nl + 1;
        if (line.empty()) continue;

        size_t s1 = line.find(' ');
        if (s1 == std::string::npos) continue;
        size_t s2 = line.find(' ', s1 + 1);
        if (s2 == std::string::npos) continue;
        size_t s3 = line.find(' ', s2 + 1);
        if (s3 == std::string::npos) continue;
        size_t s4 = line.find(' ', s3 + 1);

        std::string src = unescape_mount_field(line.substr(0, s1));
        std::string mnt = unescape_mount_field(line.substr(s1 + 1, s2 - s1 - 1));
        std::string fstype = unescape_mount_field(line.substr(s2 + 1, s3 - s2 - 1));
        std::string opts = (s4 == std::string::npos)
                               ? line.substr(s3 + 1)
                               : line.substr(s3 + 1, s4 - s3 - 1);

        if (src.empty() || src[0] != '/') continue;
        MountInfo info{mnt, fstype, parse_mount_ro(opts)};

        auto insert_or_prefer = [&](const std::string& key) {
            auto it = map.find(key);
            if (it == map.end() || mnt.size() < it->second.mount_point.size()) {
                map[key] = info;
            }
        };
        insert_or_prefer(src);
        std::string resolved = resolve_realpath(src);
        if (resolved != src) {
            insert_or_prefer(resolved);
        }
    }
    return map;
}

std::string detect_fs_type(const std::string& dev_path) {
    int fd = ::open(dev_path.c_str(), O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return "";

    constexpr size_t kProbeSize = 68u * 1024u;  // 0x11000, covers btrfs at 0x10040
    std::vector<uint8_t> buf(kProbeSize);
    size_t got = 0;
    while (got < kProbeSize) {
        ssize_t r = ::pread(fd, buf.data() + got, kProbeSize - got, static_cast<off_t>(got));
        if (r > 0) {
            got += static_cast<size_t>(r);
        } else if (r == 0) {
            break;
        } else {
            if (errno == EINTR) continue;
            break;
        }
    }
    ::close(fd);

    const uint8_t* p = buf.data();
    if (got == 0) return "";

    // btrfs: "_BHRfS_M" at 0x10040
    if (got >= 0x10048u && std::memcmp(p + 0x10040u, "_BHRfS_M", 8) == 0) {
        return "btrfs";
    }
    // ext2/3/4: 0xEF53 LE at 0x438
    if (got >= 0x464u && decode_u16_le(p + 0x438u) == 0xEF53u) {
        uint32_t compat = decode_u32_le(p + 0x45Cu);
        uint32_t incompat = decode_u32_le(p + 0x460u);
        constexpr uint32_t kExt4Incompat = 0x0040u | 0x0080u | 0x0200u;  // EXTENTS | 64BIT | FLEX_BG
        constexpr uint32_t kExt3CompatJournal = 0x0004u;
        if ((incompat & kExt4Incompat) != 0) return "ext4";
        if ((compat & kExt3CompatJournal) != 0) return "ext3";
        return "ext2";
    }
    // f2fs: 0xF2F52010 LE at 0x400
    if (got >= 0x404u && decode_u32_le(p + 0x400u) == 0xF2F52010u) {
        return "f2fs";
    }
    // erofs: 0xE0F5E1E2 LE at 0x400
    if (got >= 0x404u && decode_u32_le(p + 0x400u) == 0xE0F5E1E2u) {
        return "erofs";
    }
    // squashfs: "hsqs" or "sqsh" at 0x0
    if (got >= 4u && (std::memcmp(p, "hsqs", 4) == 0 || std::memcmp(p, "sqsh", 4) == 0)) {
        return "squashfs";
    }
    // exfat: "EXFAT   " at 0x3
    if (got >= 11u && std::memcmp(p + 3u, "EXFAT   ", 8) == 0) {
        return "exfat";
    }
    // ntfs: "NTFS    " at 0x3
    if (got >= 11u && std::memcmp(p + 3u, "NTFS    ", 8) == 0) {
        return "ntfs";
    }
    // vfat: FAT32 at 0x52 or FAT16/12/FAT at 0x36
    if ((got >= 0x5Au && std::memcmp(p + 0x52u, "FAT32   ", 8) == 0) ||
        (got >= 0x3Eu && (std::memcmp(p + 0x36u, "FAT16   ", 8) == 0 ||
                          std::memcmp(p + 0x36u, "FAT12   ", 8) == 0 ||
                          std::memcmp(p + 0x36u, "FAT     ", 8) == 0))) {
        return "vfat";
    }
    // android-sparse: 0xED26FF3A LE at 0x0
    if (got >= 4u && decode_u32_le(p) == 0xED26FF3Au) {
        return "android-sparse";
    }
    // Android logical partition super geometry: 0x616C4467 LE at 0x1000
    if (got >= 0x1004u && decode_u32_le(p + 0x1000u) == 0x616C4467u) {
        return "lp_super";
    }
    // iso9660: "CD001" at 0x8001
    if (got >= 0x8006u && std::memcmp(p + 0x8001u, "CD001", 5) == 0) {
        return "iso9660";
    }

    return "";
}

// ============================================================================
// Client Connection & Cancellation State
// ============================================================================

struct JobCancelState {
    std::atomic<bool> cancelled{false};
    std::atomic<pid_t> child_pgid{0};

    void cancel() {
        cancelled.store(true, std::memory_order_release);
        pid_t pgid = child_pgid.load(std::memory_order_acquire);
        if (pgid > 0) {
            ::kill(-pgid, SIGKILL);
        }
    }
};

struct ClientConn {
    int fd;
    std::mutex send_mu;
    std::atomic<bool> closed{false};

    std::mutex jobs_mu;
    std::unordered_map<uint32_t, std::shared_ptr<JobCancelState>> jobs;

    std::mutex worker_mu;
    std::condition_variable worker_cv;
    int active_workers = 0;

    explicit ClientConn(int sock_fd) : fd(sock_fd) {}

    ~ClientConn() {
        if (fd >= 0) {
            ::close(fd);
            fd = -1;
        }
    }

    bool send_frame(uint32_t req_id, uint16_t opcode, uint16_t flags,
                    const uint8_t* payload, size_t len) {
        if (closed.load(std::memory_order_acquire)) return false;
        if (len > ROOTD_MAX_PAYLOAD) {
            if ((flags & FLAG_ERROR) == 0) {
                return send_error(req_id, opcode, EMSGSIZE,
                                  "Response exceeds 16 MiB frame limit");
            }
            return false;
        }
        FrameHeader hdr;
        hdr.magic = ROOTD_MAGIC;
        hdr.req_id = req_id;
        hdr.opcode = opcode;
        hdr.flags = flags;
        hdr.payload_len = static_cast<uint32_t>(len);

        uint8_t hbuf[ROOTD_HEADER_SIZE];
        encode_frame_header(hdr, hbuf);

        std::lock_guard<std::mutex> lk(send_mu);
        if (closed.load(std::memory_order_acquire)) return false;
        if (!write_exact(fd, hbuf, ROOTD_HEADER_SIZE)) return false;
        if (len > 0 && payload != nullptr) {
            if (!write_exact(fd, payload, len)) return false;
        }
        return true;
    }

    bool send_frame(uint32_t req_id, uint16_t opcode, uint16_t flags,
                    const std::vector<uint8_t>& payload) {
        return send_frame(req_id, opcode, flags, payload.data(), payload.size());
    }

    bool send_error(uint32_t req_id, uint16_t opcode, int32_t errno_val, const std::string& msg) {
        auto err_payload = make_error_payload(errno_val, msg);
        return send_frame(req_id, opcode, FLAG_ERROR | FLAG_FINAL, err_payload);
    }

    void cancel_all_jobs() {
        std::vector<std::shared_ptr<JobCancelState>> snapshot;
        {
            std::lock_guard<std::mutex> lk(jobs_mu);
            snapshot.reserve(jobs.size());
            for (auto& kv : jobs) {
                snapshot.push_back(kv.second);
            }
        }
        for (auto& st : snapshot) {
            st->cancel();
        }
    }
};

// ============================================================================
// Opcode Handlers
// ============================================================================

void handle_list_dir(const std::shared_ptr<ClientConn>& conn, uint32_t req_id,
                     const std::vector<uint8_t>& payload) {
    BinReader r(payload);
    std::string path;
    uint8_t include_hidden = 0;
    if (!r.read_str(path) || !r.read_u8(include_hidden)) {
        conn->send_error(req_id, OP_LIST_DIR, EINVAL, "Malformed OP_LIST_DIR request");
        return;
    }

    std::string target_path = resolve_lower_fs_path(path);
    int dirfd = ::open(target_path.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dirfd < 0 && target_path != path) {
        dirfd = ::open(path.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    }
    if (dirfd < 0) {
        int e = errno;
        conn->send_error(req_id, OP_LIST_DIR, e, std::strerror(e));
        return;
    }

    DIR* dir = ::fdopendir(dirfd);
    if (!dir) {
        int e = errno;
        ::close(dirfd);
        conn->send_error(req_id, OP_LIST_DIR, e, std::strerror(e));
        return;
    }

    struct Entry {
        std::string name;
        uint8_t is_dir = 0;
        uint8_t is_symlink = 0;
        uint8_t symlink_target_is_dir = 0;
        int64_t size = 0;
        int64_t mtime_sec = 0;
        uint32_t mode = 0;
        uint32_t uid = 0;
        uint32_t gid = 0;
        std::string symlink_target;
    };

    std::vector<Entry> entries;
    char linkbuf[PATH_MAX + 1];
    struct dirent* de = nullptr;
    while ((de = ::readdir(dir)) != nullptr) {
        const char* name = de->d_name;
        if (name[0] == '.' && (name[1] == '\0' || (name[1] == '.' && name[2] == '\0'))) {
            continue;
        }
        if (!include_hidden && name[0] == '.') {
            continue;
        }

        struct stat st{};
        if (::fstatat(dirfd, name, &st, AT_SYMLINK_NOFOLLOW) != 0) {
            continue;
        }

        Entry e;
        e.name = name;
        e.is_dir = S_ISDIR(st.st_mode) ? 1u : 0u;
        e.is_symlink = S_ISLNK(st.st_mode) ? 1u : 0u;
        e.size = static_cast<int64_t>(st.st_size);
        e.mtime_sec = static_cast<int64_t>(st.st_mtime);
        e.mode = static_cast<uint32_t>(st.st_mode);
        e.uid = static_cast<uint32_t>(st.st_uid);
        e.gid = static_cast<uint32_t>(st.st_gid);

        if (e.is_symlink) {
            ssize_t n = ::readlinkat(dirfd, name, linkbuf, PATH_MAX);
            if (n >= 0) {
                e.symlink_target.assign(linkbuf, static_cast<size_t>(n));
            }
            struct stat tst{};
            if (::fstatat(dirfd, name, &tst, 0) == 0) {
                e.symlink_target_is_dir = S_ISDIR(tst.st_mode) ? 1u : 0u;
                if (!e.symlink_target_is_dir) {
                    e.size = static_cast<int64_t>(tst.st_size);
                }
            }
        }
        entries.push_back(std::move(e));
    }
    ::closedir(dir);

    BinWriter w(4 + entries.size() * 64);
    w.write_u32(static_cast<uint32_t>(entries.size()));
    for (const auto& e : entries) {
        w.write_str(e.name);
        w.write_u8(e.is_dir);
        w.write_u8(e.is_symlink);
        w.write_u8(e.symlink_target_is_dir);
        w.write_i64(e.size);
        w.write_i64(e.mtime_sec);
        w.write_u32(e.mode);
        w.write_u32(e.uid);
        w.write_u32(e.gid);
        w.write_str(e.symlink_target);
    }
    conn->send_frame(req_id, OP_LIST_DIR, FLAG_FINAL, w.bytes());
}

void handle_stat(const std::shared_ptr<ClientConn>& conn, uint32_t req_id,
                 const std::vector<uint8_t>& payload) {
    BinReader r(payload);
    std::string path;
    if (!r.read_str(path)) {
        conn->send_error(req_id, OP_STAT, EINVAL, "Malformed OP_STAT request");
        return;
    }

    std::string target_path = resolve_lower_fs_path(path);
    struct stat st{};
    if (::lstat(target_path.c_str(), &st) != 0) {
        if (target_path != path && ::lstat(path.c_str(), &st) == 0) {
            target_path = path;
        } else {
            int e = errno;
            if (e == ENOENT || e == ENOTDIR) {
                BinWriter w(64);
                w.write_u8(0);  // exists
                w.write_u8(0);  // isDir
                w.write_u8(0);  // isSymlink
                w.write_u8(0);  // isBlockDev
                w.write_i64(0);
                w.write_i64(0);
                w.write_u32(0);
                w.write_u32(0);
                w.write_u32(0);
                w.write_str("");
                conn->send_frame(req_id, OP_STAT, FLAG_FINAL, w.bytes());
                return;
            }
            conn->send_error(req_id, OP_STAT, e, std::strerror(e));
            return;
        }
    }

    std::string real_path = resolve_realpath(target_path);
    uint8_t is_dir = S_ISDIR(st.st_mode) ? 1u : 0u;
    uint8_t is_symlink = S_ISLNK(st.st_mode) ? 1u : 0u;
    uint8_t is_block_dev = S_ISBLK(st.st_mode) ? 1u : 0u;
    int64_t size = static_cast<int64_t>(st.st_size);

    if (is_block_dev) {
        size = get_block_dev_size(real_path);
    } else if (is_symlink) {
        struct stat tst{};
        if (::stat(target_path.c_str(), &tst) == 0) {
            if (S_ISDIR(tst.st_mode)) {
                is_dir = 1u;
            } else if (S_ISBLK(tst.st_mode)) {
                is_block_dev = 1u;
                size = get_block_dev_size(real_path);
            } else {
                size = static_cast<int64_t>(tst.st_size);
            }
        }
    }

    BinWriter w(64 + real_path.size());
    w.write_u8(1u);
    w.write_u8(is_dir);
    w.write_u8(is_symlink);
    w.write_u8(is_block_dev);
    w.write_i64(size);
    w.write_i64(static_cast<int64_t>(st.st_mtime));
    w.write_u32(static_cast<uint32_t>(st.st_mode));
    w.write_u32(static_cast<uint32_t>(st.st_uid));
    w.write_u32(static_cast<uint32_t>(st.st_gid));
    w.write_str(real_path);
    conn->send_frame(req_id, OP_STAT, FLAG_FINAL, w.bytes());
}

void handle_read_file(const std::shared_ptr<ClientConn>& conn, uint32_t req_id,
                      const std::vector<uint8_t>& payload) {
    BinReader r(payload);
    std::string path;
    int64_t offset = 0;
    uint32_t max_bytes = 0;
    if (!r.read_str(path) || !r.read_i64(offset) || !r.read_u32(max_bytes) || offset < 0) {
        conn->send_error(req_id, OP_READ_FILE, EINVAL, "Malformed OP_READ_FILE request");
        return;
    }

    uint32_t limit = std::min(max_bytes, kMaxReadFileBytes);
    std::string target_path = resolve_lower_fs_path(path);
    int fd = ::open(target_path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0 && target_path != path) {
        fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
        if (fd >= 0) target_path = path;
    }
    if (fd < 0) {
        int e = errno;
        conn->send_error(req_id, OP_READ_FILE, e, std::strerror(e));
        return;
    }

    struct stat st{};
    if (::fstat(fd, &st) != 0) {
        int e = errno;
        ::close(fd);
        conn->send_error(req_id, OP_READ_FILE, e, std::strerror(e));
        return;
    }

    int64_t total_size = S_ISBLK(st.st_mode)
                             ? get_block_dev_size_fd(fd, resolve_realpath(target_path))
                             : static_cast<int64_t>(st.st_size);

    std::vector<uint8_t> data;
    uint8_t truncated = 0;

    if (total_size > 0) {
        if (offset < total_size) {
            int64_t avail = total_size - offset;
            size_t to_read = static_cast<size_t>(std::min<int64_t>(limit, avail));
            data.resize(to_read);
            size_t got = 0;
            while (got < to_read) {
                ssize_t n = ::pread(fd, data.data() + got, to_read - got,
                                    static_cast<off_t>(offset + static_cast<int64_t>(got)));
                if (n > 0) {
                    got += static_cast<size_t>(n);
                } else if (n == 0) {
                    break;
                } else {
                    if (errno == EINTR) continue;
                    int e = errno;
                    ::close(fd);
                    conn->send_error(req_id, OP_READ_FILE, e, std::strerror(e));
                    return;
                }
            }
            data.resize(got);
            if (offset + static_cast<int64_t>(got) < total_size) {
                truncated = 1u;
            }
        }
    } else {
        // Pseudo-files (/proc, /sys) or empty regular files: read up to limit + 1.
        size_t probe_cap = static_cast<size_t>(limit) + 1u;
        data.resize(probe_cap);
        size_t got = 0;
        while (got < probe_cap) {
            ssize_t n = (offset > 0)
                            ? ::pread(fd, data.data() + got, probe_cap - got,
                                      static_cast<off_t>(offset + static_cast<int64_t>(got)))
                            : ::read(fd, data.data() + got, probe_cap - got);
            if (n > 0) {
                got += static_cast<size_t>(n);
            } else if (n == 0) {
                break;
            } else {
                if (errno == EINTR) continue;
                int e = errno;
                ::close(fd);
                conn->send_error(req_id, OP_READ_FILE, e, std::strerror(e));
                return;
            }
        }
        if (got > limit) {
            truncated = 1u;
            data.resize(limit);
            total_size = offset + static_cast<int64_t>(got);
        } else {
            data.resize(got);
            total_size = offset + static_cast<int64_t>(got);
        }
    }

    ::close(fd);

    BinWriter w(16 + data.size());
    w.write_i64(total_size);
    w.write_u8(truncated);
    w.write_bytes(data);
    conn->send_frame(req_id, OP_READ_FILE, FLAG_FINAL, w.bytes());
}

void handle_copy_file(const std::shared_ptr<ClientConn>& conn, uint32_t req_id,
                      const std::vector<uint8_t>& payload,
                      const std::shared_ptr<JobCancelState>& cancel) {
    BinReader r(payload);
    std::string src_path;
    std::string dst_path;
    int64_t src_offset = 0;
    int64_t length = -1;
    uint32_t chmod_mode = 0;
    int32_t chown_uid = -1;
    int32_t chown_gid = -1;
    if (!r.read_str(src_path) || !r.read_str(dst_path) ||
        !r.read_i64(src_offset) || !r.read_i64(length) ||
        !r.read_u32(chmod_mode) || !r.read_i32(chown_uid) || !r.read_i32(chown_gid) ||
        src_offset < 0) {
        conn->send_error(req_id, OP_COPY_FILE, EINVAL, "Malformed OP_COPY_FILE request");
        return;
    }

    std::string resolved_src = resolve_lower_fs_path(src_path);
    std::string resolved_dst = resolve_lower_fs_path_for_create(dst_path);

    int sfd = ::open(resolved_src.c_str(), O_RDONLY | O_CLOEXEC);
    if (sfd < 0 && resolved_src != src_path) {
        sfd = ::open(src_path.c_str(), O_RDONLY | O_CLOEXEC);
        if (sfd >= 0) resolved_src = src_path;
    }
    if (sfd < 0) {
        int e = errno;
        conn->send_error(req_id, OP_COPY_FILE, e, std::strerror(e));
        return;
    }

    struct stat sst{};
    if (::fstat(sfd, &sst) != 0) {
        int e = errno;
        ::close(sfd);
        conn->send_error(req_id, OP_COPY_FILE, e, std::strerror(e));
        return;
    }

    // Refuse copying a regular file onto itself before O_TRUNC destroys it.
    struct stat dst_pre{};
    if (::stat(resolved_dst.c_str(), &dst_pre) == 0 &&
        S_ISREG(sst.st_mode) && S_ISREG(dst_pre.st_mode) &&
        sst.st_dev == dst_pre.st_dev && sst.st_ino == dst_pre.st_ino) {
        ::close(sfd);
        conn->send_error(req_id, OP_COPY_FILE, EINVAL, "Source and destination are identical");
        return;
    }

    int64_t src_total = S_ISBLK(sst.st_mode)
                            ? get_block_dev_size_fd(sfd, resolve_realpath(resolved_src))
                            : static_cast<int64_t>(sst.st_size);

    int64_t bytes_to_copy = -1;
    if (length < 0) {
        if (src_total > 0) {
            bytes_to_copy = (src_offset < src_total) ? (src_total - src_offset) : 0;
        } else {
            bytes_to_copy = -1;  // unknown size (e.g. /proc): read until EOF
        }
    } else {
        bytes_to_copy = length;
        if (src_total > 0) {
            int64_t max_avail = (src_offset < src_total) ? (src_total - src_offset) : 0;
            if (bytes_to_copy > max_avail) bytes_to_copy = max_avail;
        }
    }

    int dfd = ::open(resolved_dst.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (dfd < 0 && resolved_dst != dst_path) {
        dfd = ::open(dst_path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
        if (dfd >= 0) resolved_dst = dst_path;
    }
    if (dfd < 0) {
        int e = errno;
        ::close(sfd);
        conn->send_error(req_id, OP_COPY_FILE, e, std::strerror(e));
        return;
    }

    std::vector<uint8_t> buf(kCopyBufferBytes);
    int64_t copied = 0;
    int64_t reported_total = (bytes_to_copy >= 0) ? bytes_to_copy : src_total;
    uint64_t last_progress_ms = now_mono_ms();
    bool use_stream_read = (src_total == 0 && bytes_to_copy < 0 && src_offset == 0);

    while (true) {
        if (cancel->cancelled.load(std::memory_order_acquire) ||
            conn->closed.load(std::memory_order_acquire)) {
            ::close(dfd);
            ::close(sfd);
            conn->send_error(req_id, OP_COPY_FILE, ECANCELED, "Cancelled");
            return;
        }

        size_t want = buf.size();
        if (bytes_to_copy >= 0) {
            int64_t rem = bytes_to_copy - copied;
            if (rem <= 0) break;
            if (rem < static_cast<int64_t>(want)) want = static_cast<size_t>(rem);
        }

        ssize_t n = use_stream_read
                        ? ::read(sfd, buf.data(), want)
                        : ::pread(sfd, buf.data(), want, static_cast<off_t>(src_offset + copied));
        if (n < 0 && errno == ESPIPE && !use_stream_read && src_offset == 0 && copied == 0) {
            use_stream_read = true;
            n = ::read(sfd, buf.data(), want);
        }
        if (n == 0) {
            break;
        }
        if (n < 0) {
            if (errno == EINTR) continue;
            int e = errno;
            ::close(dfd);
            ::close(sfd);
            conn->send_error(req_id, OP_COPY_FILE, e, std::strerror(e));
            return;
        }

        size_t woff = 0;
        size_t to_write = static_cast<size_t>(n);
        while (woff < to_write) {
            ssize_t wn = ::write(dfd, buf.data() + woff, to_write - woff);
            if (wn > 0) {
                woff += static_cast<size_t>(wn);
            } else if (wn < 0) {
                if (errno == EINTR) continue;
                int e = errno;
                ::close(dfd);
                ::close(sfd);
                conn->send_error(req_id, OP_COPY_FILE, e, std::strerror(e));
                return;
            } else {
                ::close(dfd);
                ::close(sfd);
                conn->send_error(req_id, OP_COPY_FILE, EIO, "Short write");
                return;
            }
        }

        copied += static_cast<int64_t>(to_write);
        uint64_t now = now_mono_ms();
        if (now - last_progress_ms >= 100u) {
            BinWriter pw(16);
            pw.write_i64(copied);
            pw.write_i64(reported_total > 0 ? reported_total : copied);
            if (!conn->send_frame(req_id, OP_COPY_FILE, FLAG_STREAM_CHUNK, pw.bytes())) {
                ::close(dfd);
                ::close(sfd);
                return;
            }
            last_progress_ms = now;
        }
    }

    if (chmod_mode != 0) {
        ::fchmod(dfd, static_cast<mode_t>(chmod_mode));
    }
    if (chown_uid >= 0 && chown_gid >= 0) {
        if (::fchown(dfd, static_cast<uid_t>(chown_uid), static_cast<gid_t>(chown_gid)) != 0) {
            log_msg(LogLevel::Warn, "fchown failed on %s: %s", resolved_dst.c_str(), std::strerror(errno));
        }
    }
    ::fsync(dfd);
    ::close(dfd);
    ::close(sfd);

    BinWriter fw(16);
    fw.write_i64(copied);
    fw.write_i64(reported_total > 0 ? reported_total : copied);
    conn->send_frame(req_id, OP_COPY_FILE, FLAG_FINAL, fw.bytes());
}

int mkdir_p_impl(const std::string& path, mode_t mode) {
    if (path.empty()) return EINVAL;
    std::string cur;
    cur.reserve(path.size());
    size_t i = 0;
    if (path[0] == '/') {
        cur.push_back('/');
        i = 1;
    }
    while (i <= path.size()) {
        size_t slash = path.find('/', i);
        std::string part = (slash == std::string::npos)
                               ? path.substr(i)
                               : path.substr(i, slash - i);
        if (!part.empty()) {
            if (!cur.empty() && cur.back() != '/') cur.push_back('/');
            cur += part;
            if (::mkdir(cur.c_str(), mode) != 0) {
                int e = errno;
                if (e == EEXIST) {
                    struct stat st{};
                    if (::stat(cur.c_str(), &st) != 0 || !S_ISDIR(st.st_mode)) {
                        return ENOTDIR;
                    }
                } else {
                    return e;
                }
            }
        }
        if (slash == std::string::npos) break;
        i = slash + 1;
    }
    return 0;
}

int delete_recursive_dirfd(int dirfd, int depth) {
    if (depth > 128) return ELOOP;
    int dupfd = ::fcntl(dirfd, F_DUPFD_CLOEXEC, 0);
    if (dupfd < 0) return errno;
    DIR* dir = ::fdopendir(dupfd);
    if (!dir) {
        int e = errno;
        ::close(dupfd);
        return e;
    }

    int err = 0;
    struct dirent* de = nullptr;
    while ((de = ::readdir(dir)) != nullptr) {
        const char* name = de->d_name;
        if (name[0] == '.' && (name[1] == '\0' || (name[1] == '.' && name[2] == '\0'))) {
            continue;
        }
        struct stat st{};
        if (::fstatat(dirfd, name, &st, AT_SYMLINK_NOFOLLOW) != 0) {
            if (errno == ENOENT) continue;
            err = errno;
            break;
        }
        if (S_ISDIR(st.st_mode)) {
            int child_fd = ::openat(dirfd, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (child_fd < 0) {
                err = errno;
                break;
            }
            err = delete_recursive_dirfd(child_fd, depth + 1);
            ::close(child_fd);
            if (err != 0) break;
            if (::unlinkat(dirfd, name, AT_REMOVEDIR) != 0) {
                err = errno;
                break;
            }
        } else {
            if (::unlinkat(dirfd, name, 0) != 0) {
                err = errno;
                break;
            }
        }
    }
    ::closedir(dir);
    return err;
}

int delete_recursive_path(const std::string& raw_path) {
    std::string path = raw_path;
    while (path.size() > 1 && path.back() == '/') {
        path.pop_back();
    }
    if (path.empty() || path == "/" || path == "." || path == "..") {
        return EINVAL;
    }

    struct stat st{};
    if (::lstat(path.c_str(), &st) != 0) {
        return errno;
    }
    if (!S_ISDIR(st.st_mode)) {
        return (::unlink(path.c_str()) == 0) ? 0 : errno;
    }

    int dirfd = ::open(path.c_str(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (dirfd < 0) return errno;
    int err = delete_recursive_dirfd(dirfd, 0);
    ::close(dirfd);
    if (err != 0) return err;
    return (::rmdir(path.c_str()) == 0) ? 0 : errno;
}

int chmod_recursive_dirfd(int dirfd, mode_t mode, int depth) {
    if (depth > 128) return ELOOP;
    int dupfd = ::fcntl(dirfd, F_DUPFD_CLOEXEC, 0);
    if (dupfd < 0) return errno;
    DIR* dir = ::fdopendir(dupfd);
    if (!dir) {
        int e = errno;
        ::close(dupfd);
        return e;
    }

    int err = 0;
    struct dirent* de = nullptr;
    while ((de = ::readdir(dir)) != nullptr) {
        const char* name = de->d_name;
        if (name[0] == '.' && (name[1] == '\0' || (name[1] == '.' && name[2] == '\0'))) {
            continue;
        }
        struct stat st{};
        if (::fstatat(dirfd, name, &st, AT_SYMLINK_NOFOLLOW) != 0) {
            if (errno == ENOENT) continue;
            err = errno;
            break;
        }
        if (S_ISLNK(st.st_mode)) {
            continue;  // Never follow symlinks
        }
        if (S_ISDIR(st.st_mode)) {
            int child_fd = ::openat(dirfd, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (child_fd < 0) {
                err = errno;
                break;
            }
            err = chmod_recursive_dirfd(child_fd, mode, depth + 1);
            if (err == 0 && ::fchmod(child_fd, mode) != 0) {
                err = errno;
            }
            ::close(child_fd);
            if (err != 0) break;
        } else {
            if (::fchmodat(dirfd, name, mode, 0) != 0) {
                err = errno;
                break;
            }
        }
    }
    ::closedir(dir);
    return err;
}

int chmod_recursive_path(const std::string& path, mode_t mode) {
    if (path.empty()) return EINVAL;
    struct stat st{};
    if (::lstat(path.c_str(), &st) != 0) {
        return errno;
    }
    if (S_ISLNK(st.st_mode)) {
        return 0;  // Never follow symlinks
    }
    if (!S_ISDIR(st.st_mode)) {
        return (::chmod(path.c_str(), mode) == 0) ? 0 : errno;
    }
    int dirfd = ::open(path.c_str(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (dirfd < 0) return errno;
    int err = chmod_recursive_dirfd(dirfd, mode, 0);
    if (err == 0 && ::fchmod(dirfd, mode) != 0) {
        err = errno;
    }
    ::close(dirfd);
    return err;
}

int chown_recursive_dirfd(int dirfd, uid_t uid, gid_t gid, int depth) {
    if (depth > 128) return ELOOP;
    int dupfd = ::fcntl(dirfd, F_DUPFD_CLOEXEC, 0);
    if (dupfd < 0) return errno;
    DIR* dir = ::fdopendir(dupfd);
    if (!dir) {
        int e = errno;
        ::close(dupfd);
        return e;
    }

    int err = 0;
    struct dirent* de = nullptr;
    while ((de = ::readdir(dir)) != nullptr) {
        const char* name = de->d_name;
        if (name[0] == '.' && (name[1] == '\0' || (name[1] == '.' && name[2] == '\0'))) {
            continue;
        }
        struct stat st{};
        if (::fstatat(dirfd, name, &st, AT_SYMLINK_NOFOLLOW) != 0) {
            if (errno == ENOENT) continue;
            err = errno;
            break;
        }
        if (S_ISDIR(st.st_mode)) {
            int child_fd = ::openat(dirfd, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (child_fd < 0) {
                err = errno;
                break;
            }
            err = chown_recursive_dirfd(child_fd, uid, gid, depth + 1);
            if (err == 0 && ::fchown(child_fd, uid, gid) != 0) {
                err = errno;
            }
            ::close(child_fd);
            if (err != 0) break;
        } else {
            if (::fchownat(dirfd, name, uid, gid, AT_SYMLINK_NOFOLLOW) != 0) {
                err = errno;
                break;
            }
        }
    }
    ::closedir(dir);
    return err;
}

void handle_file_op(const std::shared_ptr<ClientConn>& conn, uint32_t req_id,
                    const std::vector<uint8_t>& payload) {
    BinReader r(payload);
    uint8_t sub_op = 0;
    std::string path1;
    std::string path2;
    uint32_t mode = 0;
    if (!r.read_u8(sub_op) || !r.read_str(path1) || !r.read_str(path2) || !r.read_u32(mode)) {
        conn->send_error(req_id, OP_FILE_OP, EINVAL, "Malformed OP_FILE_OP request");
        return;
    }

    int err = 0;
    switch (sub_op) {
        case FILE_OP_MKDIR_P: {
            std::string target1 = resolve_lower_fs_path_for_create(path1);
            mode_t m = mode != 0 ? static_cast<mode_t>(mode) : static_cast<mode_t>(0755);
            err = mkdir_p_impl(target1, m);
            break;
        }
        case FILE_OP_DELETE_RECURSIVE: {
            std::string target1 = resolve_lower_fs_path(path1);
            err = delete_recursive_path(target1);
            break;
        }
        case FILE_OP_RENAME: {
            if (path1.empty() || path2.empty()) {
                err = EINVAL;
            } else {
                std::string target1 = resolve_lower_fs_path(path1);
                std::string target2 = resolve_lower_fs_path_for_create(path2);
                if (::rename(target1.c_str(), target2.c_str()) != 0) {
                    err = errno;
                }
            }
            break;
        }
        case FILE_OP_CHMOD: {
            if (path1.empty()) {
                err = EINVAL;
            } else {
                std::string target1 = resolve_lower_fs_path(path1);
                if (::chmod(target1.c_str(), static_cast<mode_t>(mode)) != 0) {
                    err = errno;
                }
            }
            break;
        }
        case FILE_OP_CHMOD_RECURSIVE: {
            if (path1.empty()) {
                err = EINVAL;
            } else {
                std::string target1 = resolve_lower_fs_path(path1);
                err = chmod_recursive_path(target1, static_cast<mode_t>(mode));
            }
            break;
        }
        case FILE_OP_SET_SELINUX: {
            if (path1.empty() || path2.empty()) {
                err = EINVAL;
            } else {
                std::string target1 = resolve_lower_fs_path(path1);
                if (::lsetxattr(target1.c_str(), "security.selinux",
                                path2.c_str(), path2.size() + 1, 0) != 0) {
                    err = errno;
                }
            }
            break;
        }
        default:
            conn->send_error(req_id, OP_FILE_OP, EINVAL, "Unknown OP_FILE_OP sub-opcode");
            return;
    }

    if (err != 0) {
        conn->send_error(req_id, OP_FILE_OP, err, std::strerror(err));
        return;
    }
    conn->send_frame(req_id, OP_FILE_OP, FLAG_FINAL, nullptr, 0);
}

void handle_write_file(const std::shared_ptr<ClientConn>& conn, uint32_t req_id,
                       const std::vector<uint8_t>& payload) {
    BinReader r(payload);
    std::string path;
    std::vector<uint8_t> data;
    uint32_t chmod_mode = 0;
    int32_t chown_uid = -1;
    int32_t chown_gid = -1;
    if (!r.read_str(path) || !r.read_bytes(data) ||
        !r.read_u32(chmod_mode) || !r.read_i32(chown_uid) || !r.read_i32(chown_gid) ||
        path.empty()) {
        conn->send_error(req_id, OP_WRITE_FILE, EINVAL, "Malformed OP_WRITE_FILE request");
        return;
    }

    std::string target_path = resolve_lower_fs_path_for_create(path);

    struct stat existing_st{};
    bool existed = (::stat(target_path.c_str(), &existing_st) == 0);

    mode_t final_mode = (chmod_mode != 0)
                            ? static_cast<mode_t>(chmod_mode)
                            : (existed ? (existing_st.st_mode & 07777) : static_cast<mode_t>(0644));
    bool want_chown = (chown_uid >= 0 || chown_gid >= 0 || existed);
    uid_t final_uid = (chown_uid >= 0)
                          ? static_cast<uid_t>(chown_uid)
                          : (existed ? existing_st.st_uid : static_cast<uid_t>(-1));
    gid_t final_gid = (chown_gid >= 0)
                          ? static_cast<gid_t>(chown_gid)
                          : (existed ? existing_st.st_gid : static_cast<gid_t>(-1));

    // Preserve existing SELinux context across atomic rename if present.
    std::string existing_selinux;
    if (existed) {
        char ctx_buf[512];
        ssize_t ctx_len = ::lgetxattr(target_path.c_str(), "security.selinux", ctx_buf, sizeof(ctx_buf));
        if (ctx_len > 0) {
            existing_selinux.assign(ctx_buf, static_cast<size_t>(ctx_len));
        }
    }

    bool is_special = starts_with(target_path, "/proc/") ||
                      starts_with(target_path, "/sys/") ||
                      starts_with(target_path, "/dev/") ||
                      (existed && !S_ISREG(existing_st.st_mode));

    bool atomic_done = false;
    if (!is_special) {
        auto slash = target_path.find_last_of('/');
        std::string parent_dir = (slash == std::string::npos)
                                     ? "."
                                     : (slash == 0 ? "/" : target_path.substr(0, slash));
        std::string tmp_path = parent_dir + "/.avium_write_" +
                               std::to_string(::getpid()) + "_" +
                               std::to_string(req_id) + "_" +
                               std::to_string(now_mono_ms()) + ".tmp";
        int tfd = ::open(tmp_path.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, final_mode);
        if (tfd >= 0) {
            int werr = data.empty() ? 0 : write_exact_errno(tfd, data.data(), data.size());
            if (werr != 0) {
                ::close(tfd);
                ::unlink(tmp_path.c_str());
                conn->send_error(req_id, OP_WRITE_FILE, werr, std::strerror(werr));
                return;
            }
            ::fchmod(tfd, final_mode);
            if (want_chown) {
                if (::fchown(tfd, final_uid, final_gid) != 0) {
                    log_msg(LogLevel::Warn, "fchown failed on %s: %s",
                            tmp_path.c_str(), std::strerror(errno));
                }
            }
            if (!existing_selinux.empty()) {
                ::fsetxattr(tfd, "security.selinux",
                            existing_selinux.data(), existing_selinux.size(), 0);
            }
            ::fsync(tfd);
            ::close(tfd);
            if (::rename(tmp_path.c_str(), target_path.c_str()) == 0) {
                atomic_done = true;
            } else {
                int rerr = errno;
                ::unlink(tmp_path.c_str());
                if (rerr != EROFS && rerr != EACCES && rerr != EPERM && rerr != EXDEV && rerr != EBUSY) {
                    conn->send_error(req_id, OP_WRITE_FILE, rerr, std::strerror(rerr));
                    return;
                }
            }
        }
    }

    if (!atomic_done) {
        int fd = ::open(target_path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, final_mode);
        if (fd < 0 && (is_special || existed)) {
            fd = ::open(target_path.c_str(), O_WRONLY | O_TRUNC | O_CLOEXEC);
        }
        if (fd < 0 && (is_special || existed)) {
            fd = ::open(target_path.c_str(), O_WRONLY | O_CLOEXEC);
        }
        if (fd < 0 && target_path != path) {
            fd = ::open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, final_mode);
        }
        if (fd < 0) {
            int e = errno;
            conn->send_error(req_id, OP_WRITE_FILE, e, std::strerror(e));
            return;
        }
        int werr = data.empty() ? 0 : write_exact_errno(fd, data.data(), data.size());
        if (werr != 0) {
            ::close(fd);
            conn->send_error(req_id, OP_WRITE_FILE, werr, std::strerror(werr));
            return;
        }
        if (!is_special) {
            if (chmod_mode != 0 || !existed) {
                ::fchmod(fd, final_mode);
            }
            if (chown_uid >= 0 || chown_gid >= 0) {
                if (::fchown(fd, final_uid, final_gid) != 0) {
                    log_msg(LogLevel::Warn, "fchown failed on %s: %s",
                            target_path.c_str(), std::strerror(errno));
                }
            }
            ::fsync(fd);
        }
        ::close(fd);
    }

    BinWriter w(8);
    w.write_i64(static_cast<int64_t>(data.size()));
    conn->send_frame(req_id, OP_WRITE_FILE, FLAG_FINAL, w.bytes());
}

void handle_chown(const std::shared_ptr<ClientConn>& conn, uint32_t req_id,
                  const std::vector<uint8_t>& payload) {
    BinReader r(payload);
    std::string path;
    int32_t uid = -1;
    int32_t gid = -1;
    uint8_t recursive = 0;
    if (!r.read_str(path) || !r.read_i32(uid) || !r.read_i32(gid) || !r.read_u8(recursive) ||
        path.empty()) {
        conn->send_error(req_id, OP_CHOWN, EINVAL, "Malformed OP_CHOWN request");
        return;
    }

    std::string target = resolve_lower_fs_path(path);
    uid_t u = (uid < 0) ? static_cast<uid_t>(-1) : static_cast<uid_t>(uid);
    gid_t g = (gid < 0) ? static_cast<gid_t>(-1) : static_cast<gid_t>(gid);

    int err = 0;
    if (!recursive) {
        if (::lchown(target.c_str(), u, g) != 0) {
            err = errno;
        }
    } else {
        struct stat st{};
        if (::lstat(target.c_str(), &st) != 0) {
            err = errno;
        } else if (!S_ISDIR(st.st_mode)) {
            if (::lchown(target.c_str(), u, g) != 0) {
                err = errno;
            }
        } else {
            int dirfd = ::open(target.c_str(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (dirfd < 0) {
                err = errno;
            } else {
                err = chown_recursive_dirfd(dirfd, u, g, 0);
                if (err == 0 && ::fchown(dirfd, u, g) != 0) {
                    err = errno;
                }
                ::close(dirfd);
            }
        }
    }

    if (err != 0) {
        conn->send_error(req_id, OP_CHOWN, err, std::strerror(err));
        return;
    }
    conn->send_frame(req_id, OP_CHOWN, FLAG_FINAL, nullptr, 0);
}

void handle_symlink(const std::shared_ptr<ClientConn>& conn, uint32_t req_id,
                    const std::vector<uint8_t>& payload) {
    BinReader r(payload);
    std::string target;
    std::string link_path;
    if (!r.read_str(target) || !r.read_str(link_path) ||
        target.empty() || link_path.empty()) {
        conn->send_error(req_id, OP_SYMLINK, EINVAL, "Malformed OP_SYMLINK request");
        return;
    }

    std::string resolved_link = resolve_lower_fs_path_for_create(link_path);
    if (::symlink(target.c_str(), resolved_link.c_str()) != 0) {
        int e = errno;
        conn->send_error(req_id, OP_SYMLINK, e, std::strerror(e));
        return;
    }
    conn->send_frame(req_id, OP_SYMLINK, FLAG_FINAL, nullptr, 0);
}

bool is_ignored_block_name(const std::string& base) {
    return starts_with(base, "ram") || starts_with(base, "zram") || starts_with(base, "loop");
}

void handle_list_partitions(const std::shared_ptr<ClientConn>& conn, uint32_t req_id) {
    auto mounts = parse_proc_mounts();

    struct PartEntry {
        std::string name;
        std::string by_name_path;
        std::string real_path;
        int64_t size_bytes = 0;
        std::string mount_point;
        std::string fs_type;
        uint8_t read_only = 0;
    };

    const char* scan_dirs[] = {
        "/dev/block/by-name",
        "/dev/block/bootdevice/by-name",
        "/dev/block/mapper",
    };

    std::unordered_set<std::string> seen_real;
    std::vector<PartEntry> entries;

    for (const char* dir_path : scan_dirs) {
        DIR* dir = ::opendir(dir_path);
        if (!dir) continue;
        struct dirent* de = nullptr;
        while ((de = ::readdir(dir)) != nullptr) {
            const char* name = de->d_name;
            if (name[0] == '.' && (name[1] == '\0' || (name[1] == '.' && name[2] == '\0'))) {
                continue;
            }
            if (std::strcmp(name, "control") == 0) continue;

            std::string full_path = std::string(dir_path) + "/" + name;
            struct stat st{};
            if (::stat(full_path.c_str(), &st) != 0 || !S_ISBLK(st.st_mode)) {
                continue;
            }

            std::string real_path = resolve_realpath(full_path);
            std::string real_base = path_basename(real_path);
            if (is_ignored_block_name(real_base) || is_ignored_block_name(name)) {
                continue;
            }
            if (!seen_real.insert(real_path).second) {
                continue;
            }

            PartEntry pe;
            pe.name = name;
            pe.by_name_path = full_path;
            pe.real_path = real_path;
            pe.size_bytes = get_block_dev_size(real_path);

            auto mit = mounts.find(real_path);
            if (mit == mounts.end()) mit = mounts.find(full_path);
            if (mit != mounts.end()) {
                pe.mount_point = mit->second.mount_point;
                pe.fs_type = mit->second.fs_type;
                pe.read_only = mit->second.read_only ? 1u : 0u;
            }
            if (pe.fs_type.empty() && pe.size_bytes >= 4096) {
                pe.fs_type = detect_fs_type(real_path);
            }
            entries.push_back(std::move(pe));
        }
        ::closedir(dir);
    }

    std::sort(entries.begin(), entries.end(),
              [](const PartEntry& a, const PartEntry& b) { return a.name < b.name; });

    BinWriter w(4 + entries.size() * 96);
    w.write_u32(static_cast<uint32_t>(entries.size()));
    for (const auto& e : entries) {
        w.write_str(e.name);
        w.write_str(e.by_name_path);
        w.write_str(e.real_path);
        w.write_i64(e.size_bytes);
        w.write_str(e.mount_point);
        w.write_str(e.fs_type);
        w.write_u8(e.read_only);
    }
    conn->send_frame(req_id, OP_LIST_PARTITIONS, FLAG_FINAL, w.bytes());
}

bool ends_with(const std::string& s, const std::string& suffix) {
    return s.size() >= suffix.size() &&
           s.compare(s.size() - suffix.size(), suffix.size(), suffix) == 0;
}

std::unordered_map<std::string, std::string> find_loop_backing_mounts(
    const std::unordered_map<std::string, MountInfo>& mounts) {
    std::unordered_map<std::string, std::string> backing_to_dev;
    DIR* dir = ::opendir("/sys/block");
    if (!dir) return backing_to_dev;
    struct dirent* de = nullptr;
    while ((de = ::readdir(dir)) != nullptr) {
        std::string name = de->d_name;
        if (name.compare(0, 4, "loop") != 0) continue;
        std::string bf_path = "/sys/block/" + name + "/loop/backing_file";
        std::string backing = trim_trailing(read_small_text_file(bf_path.c_str(), PATH_MAX));
        if (backing.empty()) continue;
        std::string dev1 = "/dev/block/" + name;
        std::string dev2 = "/dev/" + name;
        std::string matched_dev;
        if (mounts.find(dev1) != mounts.end()) matched_dev = dev1;
        else if (mounts.find(dev2) != mounts.end()) matched_dev = dev2;
        if (!matched_dev.empty()) {
            backing_to_dev[backing] = matched_dev;
            std::string real_backing = resolve_realpath(backing);
            if (!real_backing.empty() && real_backing != backing) {
                backing_to_dev[real_backing] = matched_dev;
            }
        }
    }
    ::closedir(dir);
    return backing_to_dev;
}

void handle_list_dsu(const std::shared_ptr<ClientConn>& conn, uint32_t req_id) {
    auto mounts = parse_proc_mounts();
    auto loop_backing = find_loop_backing_mounts(mounts);

    std::unordered_map<std::string, MountInfo> mounts_by_point;
    for (const auto& kv : mounts) {
        if (!kv.second.mount_point.empty()) {
            mounts_by_point[kv.second.mount_point] = kv.second;
        }
    }

    struct DsuEntry {
        std::string name;
        std::string device_path;
        std::string real_path;
        int64_t size_bytes = 0;
        std::string fs_type;
        std::string mount_point;
        uint8_t read_only = 0;
    };

    std::vector<DsuEntry> entries;
    std::unordered_set<std::string> seen_real_paths;

    // 1. Live mapped DSU devices under /dev/block/mapper/*_gsi*
    DIR* dir = ::opendir("/dev/block/mapper");
    if (dir) {
        struct dirent* de = nullptr;
        while ((de = ::readdir(dir)) != nullptr) {
            std::string name = de->d_name;
            if (name == "." || name == ".." || name == "control") continue;
            if (name.find("_gsi") == std::string::npos) continue;

            std::string dev_path = "/dev/block/mapper/" + name;
            struct stat st{};
            if (::stat(dev_path.c_str(), &st) != 0 || !S_ISBLK(st.st_mode)) {
                continue;
            }

            std::string real_path = resolve_realpath(dev_path);
            DsuEntry entry;
            entry.name = name;
            entry.device_path = dev_path;
            entry.real_path = real_path;
            entry.size_bytes = get_block_dev_size(real_path);

            auto mit = mounts.find(real_path);
            if (mit == mounts.end()) mit = mounts.find(dev_path);
            if (mit != mounts.end()) {
                entry.mount_point = mit->second.mount_point;
                entry.fs_type = mit->second.fs_type;
                entry.read_only = mit->second.read_only ? 1u : 0u;
            }
            if (entry.fs_type.empty()) {
                entry.fs_type = detect_fs_type(real_path);
            }
            seen_real_paths.insert(real_path);
            entries.push_back(std::move(entry));
        }
        ::closedir(dir);
    }

    // 2. Installed DSU slots & backing images on disk (/metadata/gsi/dsu & /data/gsi/dsu)
    std::set<std::string> slot_names;
    const char* dsu_roots[] = {"/metadata/gsi/dsu", "/data/gsi/dsu"};
    for (const char* root : dsu_roots) {
        DIR* rdir = ::opendir(root);
        if (!rdir) continue;
        struct dirent* rde = nullptr;
        while ((rde = ::readdir(rdir)) != nullptr) {
            std::string sname = rde->d_name;
            if (sname == "." || sname == "..") continue;
            std::string full = std::string(root) + "/" + sname;
            struct stat st{};
            if (::stat(full.c_str(), &st) == 0 && S_ISDIR(st.st_mode)) {
                slot_names.insert(sname);
            }
        }
        ::closedir(rdir);
    }

    constexpr int64_t kMinDsuImageBytes = 1024LL * 1024LL;  // 1 MiB
    for (const auto& slot : slot_names) {
        std::string meta_install_dir_file = "/metadata/gsi/dsu/" + slot + "/install_dir";
        std::string install_dir = trim_trailing(read_small_text_file(meta_install_dir_file.c_str(), PATH_MAX));
        while (install_dir.size() > 1 && install_dir.back() == '/') {
            install_dir.pop_back();
        }
        if (install_dir.empty()) {
            install_dir = "/data/gsi/dsu/" + slot;
        }

        DIR* idir = ::opendir(install_dir.c_str());
        if (!idir) continue;
        struct dirent* ide = nullptr;
        while ((ide = ::readdir(idir)) != nullptr) {
            std::string fname = ide->d_name;
            if (fname == "." || fname == "..") continue;
            if (ends_with(fname, ".tmp") ||
                fname == "install_status" ||
                fname == "lp_metadata" ||
                fname == "boot_complete") {
                continue;
            }
            auto is_numbered_img = [](const std::string& n) -> bool {
                size_t pos = n.rfind(".img.");
                if (pos == std::string::npos || pos + 5 >= n.size()) return false;
                for (size_t i = pos + 5; i < n.size(); ++i) {
                    if (n[i] < '0' || n[i] > '9') return false;
                }
                return true;
            };
            if (!ends_with(fname, "_gsi") &&
                !ends_with(fname, "_gsi.img") &&
                !ends_with(fname, ".img") &&
                !is_numbered_img(fname)) {
                continue;
            }

            std::string backing_path = install_dir + "/" + fname;
            struct stat fst{};
            if (::stat(backing_path.c_str(), &fst) != 0 || !S_ISREG(fst.st_mode)) {
                continue;
            }
            int64_t fsize = static_cast<int64_t>(fst.st_size);
            if (fsize < kMinDsuImageBytes) {
                continue;
            }

            std::string part_name = fname;
            if (ends_with(part_name, ".img") && part_name.size() > 4) {
                part_name.resize(part_name.size() - 4);
            }

            std::string real_path = resolve_realpath(backing_path);
            if (!seen_real_paths.insert(real_path).second) {
                continue;
            }

            DsuEntry entry;
            entry.name = slot + "/" + part_name;
            entry.device_path = backing_path;
            entry.real_path = real_path;
            entry.size_bytes = fsize;
            entry.read_only = 1u;

            // Check if mounted via Avium loop mountpoint or any loop device backed by this file
            std::string expected_mnt = "/data/local/tmp/avium_mounts/dsu_" + slot + "_" + part_name;
            auto mpit = mounts_by_point.find(expected_mnt);
            if (mpit != mounts_by_point.end()) {
                entry.mount_point = mpit->second.mount_point;
                entry.fs_type = mpit->second.fs_type;
                entry.read_only = mpit->second.read_only ? 1u : 0u;
            } else {
                auto lbit = loop_backing.find(real_path);
                if (lbit == loop_backing.end()) lbit = loop_backing.find(backing_path);
                if (lbit != loop_backing.end()) {
                    auto lmit = mounts.find(lbit->second);
                    if (lmit != mounts.end()) {
                        entry.mount_point = lmit->second.mount_point;
                        entry.fs_type = lmit->second.fs_type;
                        entry.read_only = lmit->second.read_only ? 1u : 0u;
                    }
                }
            }

            if (entry.fs_type.empty()) {
                entry.fs_type = detect_fs_type(real_path);
            }
            entries.push_back(std::move(entry));
        }
        ::closedir(idir);
    }

    std::sort(entries.begin(), entries.end(),
              [](const DsuEntry& a, const DsuEntry& b) { return a.name < b.name; });

    BinWriter w(4 + entries.size() * 96);
    w.write_u32(static_cast<uint32_t>(entries.size()));
    for (const auto& e : entries) {
        w.write_str(e.name);
        w.write_str(e.device_path);
        w.write_str(e.real_path);
        w.write_i64(e.size_bytes);
        w.write_str(e.fs_type);
        w.write_str(e.mount_point);
        w.write_u8(e.read_only);
    }
    conn->send_frame(req_id, OP_LIST_DSU, FLAG_FINAL, w.bytes());
}

void handle_probe_super(const std::shared_ptr<ClientConn>& conn, uint32_t req_id,
                        const std::vector<uint8_t>& payload,
                        const std::shared_ptr<JobCancelState>& cancel) {
    BinReader r(payload);
    std::string super_dev_path;
    int64_t header_read_bytes = 0;
    if (!r.read_str(super_dev_path) || !r.read_i64(header_read_bytes) ||
        super_dev_path.empty() || header_read_bytes < 0) {
        conn->send_error(req_id, OP_PROBE_SUPER, EINVAL, "Malformed OP_PROBE_SUPER request");
        return;
    }

    char rbuf[PATH_MAX];
    if (::realpath(super_dev_path.c_str(), rbuf) == nullptr) {
        int e = errno;
        conn->send_error(req_id, OP_PROBE_SUPER, e, std::strerror(e));
        return;
    }
    std::string resolved_dev(rbuf);

    int fd = ::open(resolved_dev.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        int e = errno;
        conn->send_error(req_id, OP_PROBE_SUPER, e, std::strerror(e));
        return;
    }

    struct stat st{};
    int64_t dev_size = 0;
    if (::fstat(fd, &st) == 0) {
        dev_size = S_ISBLK(st.st_mode)
                       ? get_block_dev_size_fd(fd, resolved_dev)
                       : static_cast<int64_t>(st.st_size);
    }

    int64_t to_read = std::min<int64_t>(header_read_bytes, kMaxSuperHeaderBytes);
    if (dev_size > 0 && to_read > dev_size) {
        to_read = dev_size;
    }

    std::vector<uint8_t> header_bytes(static_cast<size_t>(to_read));
    size_t got = 0;
    while (got < header_bytes.size()) {
        if (cancel->cancelled.load(std::memory_order_acquire)) {
            ::close(fd);
            conn->send_error(req_id, OP_PROBE_SUPER, ECANCELED, "Cancelled");
            return;
        }
        ssize_t n = ::pread(fd, header_bytes.data() + got, header_bytes.size() - got,
                            static_cast<off_t>(got));
        if (n > 0) {
            got += static_cast<size_t>(n);
        } else if (n == 0) {
            break;
        } else {
            if (errno == EINTR) continue;
            int e = errno;
            ::close(fd);
            conn->send_error(req_id, OP_PROBE_SUPER, e, std::strerror(e));
            return;
        }
    }
    ::close(fd);
    header_bytes.resize(got);

    auto mounts = parse_proc_mounts();
    struct MapperEntry {
        std::string name;
        std::string real_path;
        int64_t size_bytes = 0;
        std::string fs_type;
        std::string mount_point;
    };
    std::vector<MapperEntry> mappers;

    DIR* dir = ::opendir("/dev/block/mapper");
    if (dir) {
        struct dirent* de = nullptr;
        while ((de = ::readdir(dir)) != nullptr) {
            if (cancel->cancelled.load(std::memory_order_acquire)) {
                ::closedir(dir);
                conn->send_error(req_id, OP_PROBE_SUPER, ECANCELED, "Cancelled");
                return;
            }
            std::string name = de->d_name;
            if (name == "." || name == ".." || name == "control") continue;

            std::string dev_path = "/dev/block/mapper/" + name;
            struct stat mst{};
            if (::stat(dev_path.c_str(), &mst) != 0 || !S_ISBLK(mst.st_mode)) {
                continue;
            }
            std::string mreal = resolve_realpath(dev_path);
            MapperEntry me;
            me.name = name;
            me.real_path = mreal;
            me.size_bytes = get_block_dev_size(mreal);

            auto mit = mounts.find(mreal);
            if (mit == mounts.end()) mit = mounts.find(dev_path);
            if (mit != mounts.end()) {
                me.mount_point = mit->second.mount_point;
                me.fs_type = mit->second.fs_type;
            }
            if (me.fs_type.empty()) {
                me.fs_type = detect_fs_type(mreal);
            }
            mappers.push_back(std::move(me));
        }
        ::closedir(dir);
    }

    std::sort(mappers.begin(), mappers.end(),
              [](const MapperEntry& a, const MapperEntry& b) { return a.name < b.name; });

    BinWriter w(32 + resolved_dev.size() + header_bytes.size() + mappers.size() * 80);
    w.write_str(resolved_dev);
    w.write_i64(dev_size);
    w.write_bytes(header_bytes);
    w.write_u32(static_cast<uint32_t>(mappers.size()));
    for (const auto& m : mappers) {
        w.write_str(m.name);
        w.write_str(m.real_path);
        w.write_i64(m.size_bytes);
        w.write_str(m.fs_type);
        w.write_str(m.mount_point);
    }
    conn->send_frame(req_id, OP_PROBE_SUPER, FLAG_FINAL, w.bytes());
}

int read_exact_errno(int fd, uint8_t* buf, size_t len, bool& eof_hit) {
    eof_hit = false;
    size_t off = 0;
    while (off < len) {
        ssize_t r = ::read(fd, buf + off, len - off);
        if (r > 0) {
            off += static_cast<size_t>(r);
        } else if (r == 0) {
            eof_hit = true;
            return EINVAL;
        } else {
            if (errno == EINTR) continue;
            return errno;
        }
    }
    return 0;
}

int skip_fd_bytes(int fd, uint64_t count, std::vector<uint8_t>& scratch) {
    if (count == 0) return 0;
    if (count <= static_cast<uint64_t>(std::numeric_limits<off_t>::max())) {
        if (::lseek(fd, static_cast<off_t>(count), SEEK_CUR) >= 0) {
            return 0;
        }
        if (errno != ESPIPE) {
            return errno;
        }
    }
    uint64_t rem = count;
    while (rem > 0) {
        size_t chunk = static_cast<size_t>(std::min<uint64_t>(rem, scratch.size()));
        bool eof_hit = false;
        int err = read_exact_errno(fd, scratch.data(), chunk, eof_hit);
        if (err != 0) return err;
        rem -= chunk;
    }
    return 0;
}

void handle_unsparse_image(const std::shared_ptr<ClientConn>& conn, uint32_t req_id,
                           const std::vector<uint8_t>& payload,
                           const std::shared_ptr<JobCancelState>& cancel) {
    BinReader r(payload);
    std::string src_path;
    std::string dst_path;
    uint32_t chmod_mode = 0;
    int32_t chown_uid = -1;
    int32_t chown_gid = -1;
    if (!r.read_str(src_path) || !r.read_str(dst_path) ||
        !r.read_u32(chmod_mode) || !r.read_i32(chown_uid) || !r.read_i32(chown_gid) ||
        src_path.empty() || dst_path.empty()) {
        conn->send_error(req_id, OP_UNSPARSE_IMAGE, EINVAL, "Malformed OP_UNSPARSE_IMAGE request");
        return;
    }

    std::string resolved_src = resolve_lower_fs_path(src_path);
    std::string resolved_dst = resolve_lower_fs_path_for_create(dst_path);

    int sfd = ::open(resolved_src.c_str(), O_RDONLY | O_CLOEXEC);
    if (sfd < 0 && resolved_src != src_path) {
        sfd = ::open(src_path.c_str(), O_RDONLY | O_CLOEXEC);
    }
    if (sfd < 0) {
        int e = errno;
        conn->send_error(req_id, OP_UNSPARSE_IMAGE, e, std::strerror(e));
        return;
    }

    struct stat sst{};
    if (::fstat(sfd, &sst) != 0) {
        int e = errno;
        ::close(sfd);
        conn->send_error(req_id, OP_UNSPARSE_IMAGE, e, std::strerror(e));
        return;
    }

    struct stat dst_pre{};
    if (::stat(resolved_dst.c_str(), &dst_pre) == 0 &&
        S_ISREG(sst.st_mode) && S_ISREG(dst_pre.st_mode) &&
        sst.st_dev == dst_pre.st_dev && sst.st_ino == dst_pre.st_ino) {
        ::close(sfd);
        conn->send_error(req_id, OP_UNSPARSE_IMAGE, EINVAL, "Source and destination are identical");
        return;
    }

    uint8_t fhdr[28];
    bool eof_hit = false;
    int hdr_err = read_exact_errno(sfd, fhdr, sizeof(fhdr), eof_hit);
    if (hdr_err != 0) {
        ::close(sfd);
        conn->send_error(req_id, OP_UNSPARSE_IMAGE, hdr_err,
                         eof_hit ? "Truncated sparse image header" : std::strerror(hdr_err));
        return;
    }

    constexpr uint32_t kSparseMagic = 0xED26FF3Au;
    constexpr uint16_t kChunkRaw = 0xCAC1u;
    constexpr uint16_t kChunkFill = 0xCAC2u;
    constexpr uint16_t kChunkDontCare = 0xCAC3u;
    constexpr uint16_t kChunkCrc32 = 0xCAC4u;

    uint32_t magic = decode_u32_le(fhdr + 0);
    uint16_t major_ver = decode_u16_le(fhdr + 4);
    uint16_t minor_ver = decode_u16_le(fhdr + 6);
    uint16_t file_hdr_sz = decode_u16_le(fhdr + 8);
    uint16_t chunk_hdr_sz = decode_u16_le(fhdr + 10);
    uint32_t blk_sz = decode_u32_le(fhdr + 12);
    uint32_t total_blks = decode_u32_le(fhdr + 16);
    uint32_t total_chunks = decode_u32_le(fhdr + 20);
    uint32_t image_checksum = decode_u32_le(fhdr + 24);
    (void)minor_ver;
    (void)image_checksum;

    if (magic != kSparseMagic || major_ver != 1u ||
        file_hdr_sz < 28u || chunk_hdr_sz < 12u ||
        blk_sz == 0u || (blk_sz % 4u) != 0u) {
        ::close(sfd);
        conn->send_error(req_id, OP_UNSPARSE_IMAGE, EINVAL, "Invalid Android sparse image header");
        return;
    }

    uint64_t total_raw_u64 = static_cast<uint64_t>(total_blks) * static_cast<uint64_t>(blk_sz);
    if (total_raw_u64 > static_cast<uint64_t>(std::numeric_limits<int64_t>::max())) {
        ::close(sfd);
        conn->send_error(req_id, OP_UNSPARSE_IMAGE, EOVERFLOW, "Sparse image raw size overflow");
        return;
    }
    int64_t total_raw_bytes = static_cast<int64_t>(total_raw_u64);

    std::vector<uint8_t> buf(kCopyBufferBytes);
    if (file_hdr_sz > 28u) {
        int skip_err = skip_fd_bytes(sfd, static_cast<uint64_t>(file_hdr_sz - 28u), buf);
        if (skip_err != 0) {
            ::close(sfd);
            conn->send_error(req_id, OP_UNSPARSE_IMAGE, skip_err, std::strerror(skip_err));
            return;
        }
    }

    int dfd = ::open(resolved_dst.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (dfd < 0 && resolved_dst != dst_path) {
        dfd = ::open(dst_path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
        if (dfd >= 0) resolved_dst = dst_path;
    }
    if (dfd < 0) {
        int e = errno;
        ::close(sfd);
        conn->send_error(req_id, OP_UNSPARSE_IMAGE, e, std::strerror(e));
        return;
    }

    auto fail_cleanup = [&](int err, const char* msg) {
        ::close(dfd);
        ::close(sfd);
        ::unlink(resolved_dst.c_str());
        conn->send_error(req_id, OP_UNSPARSE_IMAGE, err, msg);
    };

    uint64_t last_progress_ms = now_mono_ms();
    int64_t written_bytes = 0;

    auto emit_progress_if_due = [&](int64_t cur_written) -> bool {
        uint64_t now = now_mono_ms();
        if (now - last_progress_ms < 100u) return true;
        last_progress_ms = now;
        BinWriter pw(16);
        pw.write_i64(cur_written);
        pw.write_i64(total_raw_bytes);
        return conn->send_frame(req_id, OP_UNSPARSE_IMAGE, FLAG_STREAM_CHUNK, pw.bytes());
    };

    for (uint32_t ci = 0; ci < total_chunks; ++ci) {
        if (cancel->cancelled.load(std::memory_order_acquire) ||
            conn->closed.load(std::memory_order_acquire)) {
            fail_cleanup(ECANCELED, "Cancelled");
            return;
        }

        uint8_t chdr[12];
        bool chunk_eof = false;
        int cerr = read_exact_errno(sfd, chdr, sizeof(chdr), chunk_eof);
        if (cerr != 0) {
            fail_cleanup(cerr, chunk_eof ? "Truncated sparse chunk header" : std::strerror(cerr));
            return;
        }

        uint16_t chunk_type = decode_u16_le(chdr + 0);
        uint16_t reserved = decode_u16_le(chdr + 2);
        uint32_t chunk_sz = decode_u32_le(chdr + 4);
        uint32_t total_sz = decode_u32_le(chdr + 8);
        (void)reserved;

        if (total_sz < chunk_hdr_sz) {
            fail_cleanup(EINVAL, "Malformed sparse chunk total_sz");
            return;
        }
        if (chunk_hdr_sz > 12u) {
            int skip_err = skip_fd_bytes(sfd, static_cast<uint64_t>(chunk_hdr_sz - 12u), buf);
            if (skip_err != 0) {
                fail_cleanup(skip_err, std::strerror(skip_err));
                return;
            }
        }

        uint64_t data_sz = static_cast<uint64_t>(total_sz) - static_cast<uint64_t>(chunk_hdr_sz);
        uint64_t chunk_out_u64 = static_cast<uint64_t>(chunk_sz) * static_cast<uint64_t>(blk_sz);
        if (chunk_out_u64 > static_cast<uint64_t>(std::numeric_limits<int64_t>::max()) -
                                static_cast<uint64_t>(written_bytes)) {
            fail_cleanup(EOVERFLOW, "Sparse chunk output overflow");
            return;
        }
        int64_t chunk_out_bytes = static_cast<int64_t>(chunk_out_u64);

        switch (chunk_type) {
            case kChunkRaw: {
                if (data_sz != chunk_out_u64) {
                    fail_cleanup(EINVAL, "Sparse RAW chunk size mismatch");
                    return;
                }
                int64_t rem = chunk_out_bytes;
                while (rem > 0) {
                    if (cancel->cancelled.load(std::memory_order_acquire) ||
                        conn->closed.load(std::memory_order_acquire)) {
                        fail_cleanup(ECANCELED, "Cancelled");
                        return;
                    }
                    size_t want = static_cast<size_t>(std::min<int64_t>(rem, static_cast<int64_t>(buf.size())));
                    bool data_eof = false;
                    int rerr = read_exact_errno(sfd, buf.data(), want, data_eof);
                    if (rerr != 0) {
                        fail_cleanup(rerr, data_eof ? "Truncated sparse RAW chunk" : std::strerror(rerr));
                        return;
                    }
                    int werr = write_exact_errno(dfd, buf.data(), want);
                    if (werr != 0) {
                        fail_cleanup(werr, std::strerror(werr));
                        return;
                    }
                    rem -= static_cast<int64_t>(want);
                    written_bytes += static_cast<int64_t>(want);
                    if (!emit_progress_if_due(written_bytes)) {
                        ::close(dfd);
                        ::close(sfd);
                        ::unlink(resolved_dst.c_str());
                        return;
                    }
                }
                break;
            }
            case kChunkFill: {
                if (data_sz != 4u) {
                    fail_cleanup(EINVAL, "Sparse FILL chunk data size must be 4");
                    return;
                }
                uint8_t fill_bytes[4];
                bool fill_eof = false;
                int ferr = read_exact_errno(sfd, fill_bytes, sizeof(fill_bytes), fill_eof);
                if (ferr != 0) {
                    fail_cleanup(ferr, fill_eof ? "Truncated sparse FILL chunk" : std::strerror(ferr));
                    return;
                }
                uint32_t fill_val = decode_u32_le(fill_bytes);
                if (fill_val == 0u) {
                    if (chunk_out_bytes > 0) {
                        if (::lseek(dfd, static_cast<off_t>(chunk_out_bytes), SEEK_CUR) < 0) {
                            fail_cleanup(errno, std::strerror(errno));
                            return;
                        }
                    }
                    written_bytes += chunk_out_bytes;
                    if (!emit_progress_if_due(written_bytes)) {
                        ::close(dfd);
                        ::close(sfd);
                        ::unlink(resolved_dst.c_str());
                        return;
                    }
                } else {
                    for (size_t off = 0; off + 4u <= buf.size(); off += 4u) {
                        std::memcpy(buf.data() + off, fill_bytes, 4u);
                    }
                    int64_t rem = chunk_out_bytes;
                    while (rem > 0) {
                        if (cancel->cancelled.load(std::memory_order_acquire) ||
                            conn->closed.load(std::memory_order_acquire)) {
                            fail_cleanup(ECANCELED, "Cancelled");
                            return;
                        }
                        size_t want = static_cast<size_t>(std::min<int64_t>(rem, static_cast<int64_t>(buf.size())));
                        int werr = write_exact_errno(dfd, buf.data(), want);
                        if (werr != 0) {
                            fail_cleanup(werr, std::strerror(werr));
                            return;
                        }
                        rem -= static_cast<int64_t>(want);
                        written_bytes += static_cast<int64_t>(want);
                        if (!emit_progress_if_due(written_bytes)) {
                            ::close(dfd);
                            ::close(sfd);
                            ::unlink(resolved_dst.c_str());
                            return;
                        }
                    }
                }
                break;
            }
            case kChunkDontCare: {
                if (data_sz > 0) {
                    int skip_err = skip_fd_bytes(sfd, data_sz, buf);
                    if (skip_err != 0) {
                        fail_cleanup(skip_err, std::strerror(skip_err));
                        return;
                    }
                }
                if (chunk_out_bytes > 0) {
                    if (::lseek(dfd, static_cast<off_t>(chunk_out_bytes), SEEK_CUR) < 0) {
                        fail_cleanup(errno, std::strerror(errno));
                        return;
                    }
                }
                written_bytes += chunk_out_bytes;
                if (!emit_progress_if_due(written_bytes)) {
                    ::close(dfd);
                    ::close(sfd);
                    ::unlink(resolved_dst.c_str());
                    return;
                }
                break;
            }
            case kChunkCrc32: {
                if (data_sz > 0) {
                    int skip_err = skip_fd_bytes(sfd, data_sz, buf);
                    if (skip_err != 0) {
                        fail_cleanup(skip_err, std::strerror(skip_err));
                        return;
                    }
                }
                break;
            }
            default:
                fail_cleanup(EINVAL, "Unknown Android sparse chunk type");
                return;
        }
    }

    if (::ftruncate(dfd, static_cast<off_t>(total_raw_bytes)) != 0) {
        fail_cleanup(errno, std::strerror(errno));
        return;
    }
    if (chmod_mode != 0) {
        ::fchmod(dfd, static_cast<mode_t>(chmod_mode));
    }
    if (chown_uid >= 0 && chown_gid >= 0) {
        if (::fchown(dfd, static_cast<uid_t>(chown_uid), static_cast<gid_t>(chown_gid)) != 0) {
            log_msg(LogLevel::Warn, "fchown failed on %s: %s", resolved_dst.c_str(), std::strerror(errno));
        }
    }
    ::fsync(dfd);
    ::close(dfd);
    ::close(sfd);

    std::string detected_fs_type = detect_fs_type(resolved_dst);
    uint8_t is_lp_super = (detected_fs_type == "lp_super") ? 1u : 0u;

    BinWriter fw(16 + detected_fs_type.size());
    fw.write_i64(total_raw_bytes);
    fw.write_str(detected_fs_type);
    fw.write_u8(is_lp_super);
    conn->send_frame(req_id, OP_UNSPARSE_IMAGE, FLAG_FINAL, fw.bytes());
}

bool make_cloexec_pipe(int fds[2]) {
    if (::pipe2(fds, O_CLOEXEC) == 0) return true;
    return false;
}

#ifndef LOOP_CONFIGURE
#define LOOP_CONFIGURE 0x4C0A
#endif

struct avium_loop_config {
    uint32_t fd;
    uint32_t block_size;
    struct loop_info64 info;
    uint64_t init_flags[8];
};

void handle_attach_loop(const std::shared_ptr<ClientConn>& conn, uint32_t req_id,
                        const std::vector<uint8_t>& payload) {
    BinReader r(payload);
    std::string file_path;
    uint64_t offset_bytes = 0;
    uint64_t size_limit_bytes = 0;
    uint8_t read_only = 1;
    if (!r.read_str(file_path) || !r.read_u64(offset_bytes) ||
        !r.read_u64(size_limit_bytes) || !r.read_u8(read_only) ||
        file_path.empty()) {
        conn->send_error(req_id, OP_ATTACH_LOOP, EINVAL, "Malformed OP_ATTACH_LOOP request");
        return;
    }

    std::string lower = resolve_lower_fs_path(file_path);

    auto open_backing = [&](const std::string& p) -> int {
        return ::open(p.c_str(), (read_only != 0 ? O_RDONLY : O_RDWR) | O_CLOEXEC);
    };

    int backing_fd = open_backing(lower);
    if (backing_fd < 0 && lower != file_path) {
        int alt_fd = open_backing(file_path);
        if (alt_fd >= 0) {
            backing_fd = alt_fd;
            lower = file_path;
        }
    }
    if (backing_fd < 0) {
        int e = errno;
        conn->send_error(req_id, OP_ATTACH_LOOP, e,
                         std::string("Failed to open backing image ") + lower + ": " + std::strerror(e));
        return;
    }

    int ctl_fd = ::open("/dev/loop-control", O_RDWR | O_CLOEXEC);
    if (ctl_fd < 0) {
        int e = errno;
        ::close(backing_fd);
        conn->send_error(req_id, OP_ATTACH_LOOP, e,
                         std::string("Failed to open /dev/loop-control: ") + std::strerror(e));
        return;
    }

    struct loop_info64 info{};
    info.lo_offset = offset_bytes;
    info.lo_sizelimit = size_limit_bytes;
    // Do NOT set LO_FLAGS_AUTOCLEAR because rootd closes loop_fd on return;
    // AUTOCLEAR would immediately detach the loop device upon close().
    info.lo_flags = (read_only != 0) ? LO_FLAGS_READ_ONLY : 0u;
    size_t copy_len = std::min(lower.size(), static_cast<size_t>(LO_NAME_SIZE - 1));
    std::memcpy(info.lo_file_name, lower.data(), copy_len);
    info.lo_file_name[copy_len] = '\0';

    auto read_sysfs_loop_dev = [](int idx, dev_t& out_dev) -> bool {
        std::string sys_path = "/sys/block/loop" + std::to_string(idx) + "/dev";
        std::string txt = trim_trailing(read_small_text_file(sys_path.c_str(), 64));
        if (txt.empty()) return false;
        unsigned int maj = 0, min = 0;
        if (std::sscanf(txt.c_str(), "%u:%u", &maj, &min) != 2) return false;
        out_dev = makedev(maj, min);
        return true;
    };

    auto compute_fallback_loop_dev = [](int idx) -> dev_t {
        std::string mp = trim_trailing(read_small_text_file("/sys/module/loop/parameters/max_part", 32));
        unsigned int step = 1u;
        if (!mp.empty()) {
            char* endp = nullptr;
            unsigned long max_part = std::strtoul(mp.c_str(), &endp, 10);
            if (endp != mp.c_str() && max_part > 0 && max_part < 256) {
                // Kernel loop driver rounds (max_part + 1) up to power of 2 for part_shift.
                unsigned int need = static_cast<unsigned int>(max_part + 1);
                while (step < need && step < 256u) step <<= 1;
            }
        }
        return makedev(7u, static_cast<unsigned int>(idx) * step);
    };

    // Wait for ueventd and verify/self-heal /dev/block/loop<idx> st_rdev against /sys/block/loop<idx>/dev.
    // On Android kernels with max_part=7, loopN has minor N*8 (NOT N); a wrong minor collides with
    // another busy APEX loop device and causes infinite EBUSY / EMFILE loops.
    auto resolve_loop_node = [&](int idx, std::string& out_dev, int& out_err) -> bool {
        const std::string dev_block = "/dev/block/loop" + std::to_string(idx);
        const std::string dev_plain = "/dev/loop" + std::to_string(idx);

        dev_t expected_dev = 0;
        bool has_expected = false;
        for (int wait_i = 0; wait_i < 25; ++wait_i) {
            if (!has_expected) {
                has_expected = read_sysfs_loop_dev(idx, expected_dev);
            }
            struct stat st{};
            if (::stat(dev_block.c_str(), &st) == 0) {
                if (S_ISBLK(st.st_mode) && (!has_expected || st.st_rdev == expected_dev)) {
                    out_dev = dev_block;
                    return true;
                }
                if (has_expected) {
                    // Existing node has corrupt major/minor (e.g. from wrong mknod); break immediately to repair.
                    break;
                }
            } else if (::stat(dev_plain.c_str(), &st) == 0) {
                if (S_ISBLK(st.st_mode) && (!has_expected || st.st_rdev == expected_dev)) {
                    out_dev = dev_plain;
                    return true;
                }
                if (has_expected) {
                    break;
                }
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(20));
        }

        if (!has_expected) {
            has_expected = read_sysfs_loop_dev(idx, expected_dev);
        }
        dev_t target_rdev = has_expected ? expected_dev : compute_fallback_loop_dev(idx);

        // Self-heal mismatched node or create missing node with true major:minor.
        auto ensure_node = [&](const std::string& path) -> bool {
            struct stat st{};
            if (::stat(path.c_str(), &st) == 0) {
                if (S_ISBLK(st.st_mode) && st.st_rdev == target_rdev) {
                    return true;
                }
                ::unlink(path.c_str());
            }
            if (::mknod(path.c_str(), S_IFBLK | 0600, target_rdev) == 0) {
                return true;
            }
            if (errno == EEXIST) {
                if (::stat(path.c_str(), &st) == 0 && S_ISBLK(st.st_mode) && st.st_rdev == target_rdev) {
                    return true;
                }
            }
            out_err = errno;
            return false;
        };

        struct stat dir_st{};
        if (::stat("/dev/block", &dir_st) == 0 && S_ISDIR(dir_st.st_mode)) {
            if (ensure_node(dev_block)) {
                out_dev = dev_block;
                return true;
            }
        }
        if (ensure_node(dev_plain)) {
            out_dev = dev_plain;
            return true;
        }
        return false;
    };

    auto try_attach_dev = [&](const std::string& loop_dev, int& out_err, bool& status_fatal) -> bool {
        status_fatal = false;
        int loop_fd = ::open(loop_dev.c_str(), O_RDWR | O_CLOEXEC);
        if (loop_fd < 0 && read_only != 0 && (errno == EROFS || errno == EACCES)) {
            loop_fd = ::open(loop_dev.c_str(), O_RDONLY | O_CLOEXEC);
        }
        if (loop_fd < 0) {
            out_err = errno;
            return false;
        }

        // 1. Prefer atomic LOOP_CONFIGURE (Linux 5.8+) to avoid SET_FD/SET_STATUS64 races.
        avium_loop_config cfg{};
        cfg.fd = static_cast<uint32_t>(backing_fd);
        cfg.block_size = 0;
        cfg.info = info;
        if (::ioctl(loop_fd, LOOP_CONFIGURE, &cfg) == 0) {
            ::close(loop_fd);
            return true;
        }
        int cfg_err = errno;
        if (cfg_err == EBUSY) {
            out_err = cfg_err;
            ::close(loop_fd);
            return false;
        }
        if (cfg_err != EINVAL && cfg_err != ENOTTY && cfg_err != ENOSYS) {
            out_err = cfg_err;
            ::close(loop_fd);
            return false;
        }

        // 2. Fallback to LOOP_SET_FD + LOOP_SET_STATUS64 with EAGAIN/EBUSY retries.
        if (::ioctl(loop_fd, LOOP_SET_FD, backing_fd) < 0) {
            out_err = errno;
            ::close(loop_fd);
            return false;
        }

        int status_err = 0;
        bool status_ok = false;
        for (int retry = 0; retry < 6; ++retry) {
            if (::ioctl(loop_fd, LOOP_SET_STATUS64, &info) == 0) {
                status_ok = true;
                break;
            }
            status_err = errno;
            if (status_err == EAGAIN || status_err == EBUSY) {
                std::this_thread::sleep_for(std::chrono::milliseconds(25));
                continue;
            }
            break;
        }
        if (!status_ok) {
            ::ioctl(loop_fd, LOOP_CLR_FD, 0);
            ::close(loop_fd);
            out_err = status_err;
            status_fatal = true;
            return false;
        }

        ::close(loop_fd);
        return true;
    };

    int last_err = EBUSY;
    std::string attached_dev;
    std::unordered_set<int> failed_indices;
    for (int attempt = 0; attempt < 8; ++attempt) {
        int idx = ::ioctl(ctl_fd, LOOP_CTL_GET_FREE);
        if (idx < 0) {
            last_err = errno;
            break;
        }

        std::string loop_dev;
        if (!resolve_loop_node(idx, loop_dev, last_err)) {
            if (!failed_indices.insert(idx).second) break;
            continue;
        }

        bool status_fatal = false;
        if (try_attach_dev(loop_dev, last_err, status_fatal)) {
            attached_dev = std::move(loop_dev);
            break;
        }
        if (status_fatal) {
            ::close(ctl_fd);
            ::close(backing_fd);
            conn->send_error(req_id, OP_ATTACH_LOOP, last_err,
                             std::string("LOOP_SET_STATUS64 failed on ") + loop_dev + ": " + std::strerror(last_err));
            return;
        }
        if (!failed_indices.insert(idx).second) {
            // Kernel keeps handing back the same unattachable index; break to explicit scan fallback.
            break;
        }
        if (last_err != EBUSY && last_err != EAGAIN && last_err != ENXIO) {
            break;
        }
    }

    // Fallback: scan /sys/block/loop* for any unbacked loop device and explicitly allocate if needed.
    if (attached_dev.empty()) {
        int max_idx = -1;
        DIR* sb = ::opendir("/sys/block");
        if (sb) {
            std::vector<int> free_candidates;
            struct dirent* de = nullptr;
            while ((de = ::readdir(sb)) != nullptr) {
                if (std::strncmp(de->d_name, "loop", 4) != 0) continue;
                const char* num_s = de->d_name + 4;
                if (*num_s < '0' || *num_s > '9') continue;
                char* endp = nullptr;
                long v = std::strtol(num_s, &endp, 10);
                if (!endp || *endp != '\0' || v < 0 || v > 1024) continue;
                int idx = static_cast<int>(v);
                if (idx > max_idx) max_idx = idx;
                if (failed_indices.count(idx)) continue;
                std::string bf = "/sys/block/loop" + std::to_string(idx) + "/loop/backing_file";
                if (::access(bf.c_str(), F_OK) != 0) {
                    free_candidates.push_back(idx);
                }
            }
            ::closedir(sb);
            std::sort(free_candidates.begin(), free_candidates.end());
            for (int idx : free_candidates) {
                std::string loop_dev;
                int err = 0;
                if (!resolve_loop_node(idx, loop_dev, err)) continue;
                bool status_fatal = false;
                if (try_attach_dev(loop_dev, err, status_fatal)) {
                    attached_dev = std::move(loop_dev);
                    break;
                }
                last_err = err;
                if (status_fatal) break;
            }
        }
        // Last resort: explicitly add a fresh loop device index via LOOP_CTL_ADD.
        if (attached_dev.empty() && max_idx >= 0 && max_idx < 1020) {
            for (int next_idx = max_idx + 1; next_idx <= max_idx + 4; ++next_idx) {
                if (::ioctl(ctl_fd, LOOP_CTL_ADD, next_idx) < 0 && errno != EEXIST) {
                    last_err = errno;
                    break;
                }
                std::string loop_dev;
                int err = 0;
                if (!resolve_loop_node(next_idx, loop_dev, err)) {
                    last_err = err;
                    continue;
                }
                bool status_fatal = false;
                if (try_attach_dev(loop_dev, err, status_fatal)) {
                    attached_dev = std::move(loop_dev);
                    break;
                }
                last_err = err;
                if (status_fatal) break;
            }
        }
    }

    ::close(ctl_fd);
    ::close(backing_fd);

    if (attached_dev.empty()) {
        conn->send_error(req_id, OP_ATTACH_LOOP, last_err,
                         std::string("Failed to attach loop device for ") + lower + ": " + std::strerror(last_err));
        return;
    }

    BinWriter w(16 + attached_dev.size() + lower.size());
    w.write_str(attached_dev);
    w.write_str(lower);
    conn->send_frame(req_id, OP_ATTACH_LOOP, FLAG_FINAL, w.bytes());
}

void handle_detach_loop(const std::shared_ptr<ClientConn>& conn, uint32_t req_id,
                        const std::vector<uint8_t>& payload) {
    BinReader r(payload);
    std::string loop_dev;
    if (!r.read_str(loop_dev) || loop_dev.empty()) {
        conn->send_error(req_id, OP_DETACH_LOOP, EINVAL, "Malformed OP_DETACH_LOOP request");
        return;
    }

    int fd = ::open(loop_dev.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        int e = errno;
        if (e == ENOENT || e == ENXIO) {
            conn->send_frame(req_id, OP_DETACH_LOOP, FLAG_FINAL, nullptr, 0);
            return;
        }
        conn->send_error(req_id, OP_DETACH_LOOP, e,
                         std::string("Failed to open loop device ") + loop_dev + ": " + std::strerror(e));
        return;
    }

    int rc = ::ioctl(fd, LOOP_CLR_FD, 0);
    int e = errno;
    ::close(fd);
    if (rc < 0 && e != ENXIO) {
        conn->send_error(req_id, OP_DETACH_LOOP, e,
                         std::string("LOOP_CLR_FD failed on ") + loop_dev + ": " + std::strerror(e));
        return;
    }

    conn->send_frame(req_id, OP_DETACH_LOOP, FLAG_FINAL, nullptr, 0);
}

void handle_list_mounts(const std::shared_ptr<ClientConn>& conn, uint32_t req_id) {
    struct MountRow {
        std::string source;
        std::string mount_point;
        std::string fs_type;
        std::string options;
        uint8_t read_only = 0;
        std::string loop_backing_file;
    };

    std::vector<MountRow> rows;
    std::string content = read_small_text_file("/proc/mounts", 512 * 1024);
    size_t pos = 0;
    while (pos < content.size()) {
        size_t nl = content.find('\n', pos);
        std::string line = (nl == std::string::npos)
                               ? content.substr(pos)
                               : content.substr(pos, nl - pos);
        pos = (nl == std::string::npos) ? content.size() : nl + 1;
        if (line.empty()) continue;

        size_t s1 = line.find(' ');
        if (s1 == std::string::npos) continue;
        size_t s2 = line.find(' ', s1 + 1);
        if (s2 == std::string::npos) continue;
        size_t s3 = line.find(' ', s2 + 1);
        if (s3 == std::string::npos) continue;
        size_t s4 = line.find(' ', s3 + 1);

        MountRow row;
        row.source = unescape_mount_field(line.substr(0, s1));
        row.mount_point = unescape_mount_field(line.substr(s1 + 1, s2 - s1 - 1));
        row.fs_type = unescape_mount_field(line.substr(s2 + 1, s3 - s2 - 1));
        row.options = unescape_mount_field(
            (s4 == std::string::npos) ? line.substr(s3 + 1) : line.substr(s3 + 1, s4 - s3 - 1));
        row.read_only = parse_mount_ro(row.options) ? 1u : 0u;

        std::string loop_name;
        if (starts_with(row.source, "/dev/block/loop")) {
            loop_name = row.source.substr(11);  // "loopN"
        } else if (starts_with(row.source, "/dev/loop")) {
            loop_name = row.source.substr(5);  // "loopN"
        }
        if (loop_name.size() > 4 && is_all_digits(loop_name.substr(4))) {
            std::string bf_path = "/sys/block/" + loop_name + "/loop/backing_file";
            row.loop_backing_file = trim_trailing(read_small_text_file(bf_path.c_str(), PATH_MAX));
        }

        rows.push_back(std::move(row));
    }

    BinWriter w(4 + rows.size() * 128);
    w.write_u32(static_cast<uint32_t>(rows.size()));
    for (const auto& row : rows) {
        w.write_str(row.source);
        w.write_str(row.mount_point);
        w.write_str(row.fs_type);
        w.write_str(row.options);
        w.write_u8(row.read_only);
        w.write_str(row.loop_backing_file);
    }
    conn->send_frame(req_id, OP_LIST_MOUNTS, FLAG_FINAL, w.bytes());
}

void handle_exec(const std::shared_ptr<ClientConn>& conn, uint32_t req_id,
                 const std::vector<uint8_t>& payload,
                 const std::shared_ptr<JobCancelState>& cancel) {
    BinReader r(payload);
    std::string command;
    uint32_t timeout_sec = 0;
    if (!r.read_str(command) || !r.read_u32(timeout_sec)) {
        conn->send_error(req_id, OP_EXEC, EINVAL, "Malformed OP_EXEC request");
        return;
    }

    uint64_t timeout_ms = static_cast<uint64_t>(timeout_sec == 0 ? 60u : timeout_sec) * 1000ULL;

    int out_pipe[2] = {-1, -1};
    int err_pipe[2] = {-1, -1};
    if (!make_cloexec_pipe(out_pipe)) {
        int e = errno;
        conn->send_error(req_id, OP_EXEC, e, std::strerror(e));
        return;
    }
    if (!make_cloexec_pipe(err_pipe)) {
        int e = errno;
        ::close(out_pipe[0]);
        ::close(out_pipe[1]);
        conn->send_error(req_id, OP_EXEC, e, std::strerror(e));
        return;
    }

    pid_t pid = ::fork();
    if (pid < 0) {
        int e = errno;
        ::close(out_pipe[0]);
        ::close(out_pipe[1]);
        ::close(err_pipe[0]);
        ::close(err_pipe[1]);
        conn->send_error(req_id, OP_EXEC, e, std::strerror(e));
        return;
    }

    if (pid == 0) {
        ::setpgid(0, 0);
        ::signal(SIGPIPE, SIG_DFL);
        ::signal(SIGTERM, SIG_DFL);
        ::signal(SIGINT, SIG_DFL);

        int devnull = ::open("/dev/null", O_RDONLY);
        if (devnull >= 0) {
            ::dup2(devnull, STDIN_FILENO);
            if (devnull > 2) ::close(devnull);
        }
        ::dup2(out_pipe[1], STDOUT_FILENO);
        ::dup2(err_pipe[1], STDERR_FILENO);

        ::close(out_pipe[0]);
        ::close(out_pipe[1]);
        ::close(err_pipe[0]);
        ::close(err_pipe[1]);

        const char* argv[] = {"sh", "-c", command.c_str(), nullptr};
        ::execve("/system/bin/sh", const_cast<char* const*>(argv), environ);
        ::execve("/bin/sh", const_cast<char* const*>(argv), environ);
        ::_exit(127);
    }

    // Parent
    ::setpgid(pid, pid);
    ::close(out_pipe[1]);
    ::close(err_pipe[1]);

    ::fcntl(out_pipe[0], F_SETFL, O_NONBLOCK);
    ::fcntl(err_pipe[0], F_SETFL, O_NONBLOCK);

    cancel->child_pgid.store(pid, std::memory_order_release);
    if (cancel->cancelled.load(std::memory_order_acquire)) {
        ::kill(-pid, SIGKILL);
    }

    std::string stdout_str;
    std::string stderr_str;
    char tmp[8192];

    bool out_open = true;
    bool err_open = true;
    bool timed_out = false;
    bool was_cancelled = false;
    uint64_t start_ms = now_mono_ms();

    auto drain_pipe = [&](int fd, std::string& dst, bool& is_open) {
        while (true) {
            ssize_t n = ::read(fd, tmp, sizeof(tmp));
            if (n > 0) {
                if (dst.size() < kMaxExecOutputBytes) {
                    size_t take = std::min<size_t>(static_cast<size_t>(n),
                                                   kMaxExecOutputBytes - dst.size());
                    dst.append(tmp, take);
                }
            } else if (n == 0) {
                is_open = false;
                break;
            } else {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                is_open = false;
                break;
            }
        }
    };

    while (out_open || err_open) {
        if (cancel->cancelled.load(std::memory_order_acquire) ||
            conn->closed.load(std::memory_order_acquire)) {
            was_cancelled = true;
            ::kill(-pid, SIGKILL);
            break;
        }
        uint64_t elapsed = now_mono_ms() - start_ms;
        if (elapsed >= timeout_ms) {
            timed_out = true;
            ::kill(-pid, SIGKILL);
            break;
        }

        struct pollfd pfds[2];
        nfds_t nfds = 0;
        int out_idx = -1;
        int err_idx = -1;
        if (out_open) {
            out_idx = static_cast<int>(nfds);
            pfds[nfds].fd = out_pipe[0];
            pfds[nfds].events = POLLIN;
            pfds[nfds].revents = 0;
            ++nfds;
        }
        if (err_open) {
            err_idx = static_cast<int>(nfds);
            pfds[nfds].fd = err_pipe[0];
            pfds[nfds].events = POLLIN;
            pfds[nfds].revents = 0;
            ++nfds;
        }

        int pr = ::poll(pfds, nfds, 50);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr > 0) {
            if (out_idx >= 0 && (pfds[out_idx].revents & (POLLIN | POLLHUP | POLLERR))) {
                drain_pipe(out_pipe[0], stdout_str, out_open);
            }
            if (err_idx >= 0 && (pfds[err_idx].revents & (POLLIN | POLLHUP | POLLERR))) {
                drain_pipe(err_pipe[0], stderr_str, err_open);
            }
        }
    }

    ::close(out_pipe[0]);
    ::close(err_pipe[0]);

    int status = 0;
    while (::waitpid(pid, &status, 0) < 0 && errno == EINTR) {
    }
    cancel->child_pgid.store(0, std::memory_order_release);

    if (was_cancelled || cancel->cancelled.load(std::memory_order_acquire)) {
        conn->send_error(req_id, OP_EXEC, ECANCELED, "Cancelled");
        return;
    }

    int32_t exit_code = -1;
    if (!timed_out) {
        if (WIFEXITED(status)) {
            exit_code = WEXITSTATUS(status);
        } else if (WIFSIGNALED(status)) {
            exit_code = 128 + WTERMSIG(status);
        }
    }

    BinWriter w(16 + stdout_str.size() + stderr_str.size());
    w.write_i32(exit_code);
    w.write_str(stdout_str);
    w.write_str(stderr_str);
    conn->send_frame(req_id, OP_EXEC, FLAG_FINAL, w.bytes());
}

// ============================================================================
// Per-Client Multiplexed Reader Loop
// ============================================================================

void dispatch_worker_request(const std::shared_ptr<ClientConn>& conn,
                             uint32_t req_id, uint16_t opcode,
                             std::vector<uint8_t> payload,
                             const std::shared_ptr<JobCancelState>& cancel) {
    switch (opcode) {
        case OP_LIST_DIR:
            handle_list_dir(conn, req_id, payload);
            break;
        case OP_STAT:
            handle_stat(conn, req_id, payload);
            break;
        case OP_READ_FILE:
            handle_read_file(conn, req_id, payload);
            break;
        case OP_COPY_FILE:
            handle_copy_file(conn, req_id, payload, cancel);
            break;
        case OP_FILE_OP:
            handle_file_op(conn, req_id, payload);
            break;
        case OP_WRITE_FILE:
            handle_write_file(conn, req_id, payload);
            break;
        case OP_CHOWN:
            handle_chown(conn, req_id, payload);
            break;
        case OP_SYMLINK:
            handle_symlink(conn, req_id, payload);
            break;
        case OP_LIST_PARTITIONS:
            handle_list_partitions(conn, req_id);
            break;
        case OP_LIST_DSU:
            handle_list_dsu(conn, req_id);
            break;
        case OP_PROBE_SUPER:
            handle_probe_super(conn, req_id, payload, cancel);
            break;
        case OP_UNSPARSE_IMAGE:
            handle_unsparse_image(conn, req_id, payload, cancel);
            break;
        case OP_ATTACH_LOOP:
            handle_attach_loop(conn, req_id, payload);
            break;
        case OP_DETACH_LOOP:
            handle_detach_loop(conn, req_id, payload);
            break;
        case OP_LIST_MOUNTS:
            handle_list_mounts(conn, req_id);
            break;
        case OP_EXEC:
            handle_exec(conn, req_id, payload, cancel);
            break;
        default:
            conn->send_error(req_id, opcode, ENOSYS, "Unsupported opcode");
            break;
    }
}

void handle_client(std::shared_ptr<ClientConn> conn) {
    uint8_t hbuf[ROOTD_HEADER_SIZE];
    while (!g_shutdown_requested.load(std::memory_order_acquire)) {
        if (!read_exact(conn->fd, hbuf, ROOTD_HEADER_SIZE)) {
            break;
        }
        FrameHeader hdr;
        decode_frame_header(hbuf, hdr);
        if (hdr.magic != ROOTD_MAGIC || hdr.payload_len > ROOTD_MAX_PAYLOAD) {
            log_msg(LogLevel::Warn, "Invalid frame header: magic=0x%08x len=%u",
                    hdr.magic, hdr.payload_len);
            break;
        }

        std::vector<uint8_t> payload(hdr.payload_len);
        if (hdr.payload_len > 0 && !read_exact(conn->fd, payload.data(), hdr.payload_len)) {
            break;
        }

        // Control opcodes execute inline so they are never blocked by long-running jobs.
        if (hdr.opcode == OP_PING) {
            BinWriter w(16);
            w.write_u32(static_cast<uint32_t>(::getpid()));
            w.write_u64(now_mono_ms() - g_start_mono_ms);
            w.write_u32(g_active_jobs.load(std::memory_order_acquire));
            if (!conn->send_frame(hdr.req_id, OP_PING, FLAG_FINAL, w.bytes())) break;
            continue;
        }

        if (hdr.opcode == OP_CANCEL) {
            BinReader r(payload);
            uint32_t target_req_id = 0;
            if (!r.read_u32(target_req_id)) {
                conn->send_error(hdr.req_id, OP_CANCEL, EINVAL, "Malformed OP_CANCEL");
                continue;
            }
            std::shared_ptr<JobCancelState> target;
            {
                std::lock_guard<std::mutex> lk(conn->jobs_mu);
                auto it = conn->jobs.find(target_req_id);
                if (it != conn->jobs.end()) {
                    target = it->second;
                }
            }
            uint8_t found = 0;
            if (target) {
                target->cancel();
                found = 1;
            }
            BinWriter w(1);
            w.write_u8(found);
            if (!conn->send_frame(hdr.req_id, OP_CANCEL, FLAG_FINAL, w.bytes())) break;
            continue;
        }

        if (hdr.opcode == OP_SHUTDOWN) {
            conn->cancel_all_jobs();
            conn->send_frame(hdr.req_id, OP_SHUTDOWN, FLAG_FINAL, nullptr, 0);
            request_shutdown();
            break;
        }

        // Worker-backed opcodes (capped at kMaxConcurrentWorkers per client).
        {
            std::unique_lock<std::mutex> lk(conn->worker_mu);
            conn->worker_cv.wait(lk, [&]() {
                return conn->active_workers < kMaxConcurrentWorkers ||
                       conn->closed.load(std::memory_order_acquire) ||
                       g_shutdown_requested.load(std::memory_order_acquire);
            });
            if (conn->closed.load(std::memory_order_acquire) ||
                g_shutdown_requested.load(std::memory_order_acquire)) {
                break;
            }
            ++conn->active_workers;
        }

        auto cancel_state = std::make_shared<JobCancelState>();
        {
            std::lock_guard<std::mutex> lk(conn->jobs_mu);
            conn->jobs[hdr.req_id] = cancel_state;
        }
        g_active_jobs.fetch_add(1, std::memory_order_acq_rel);

        uint32_t req_id = hdr.req_id;
        uint16_t opcode = hdr.opcode;
        std::thread([conn, req_id, opcode, payload = std::move(payload), cancel_state]() mutable {
            dispatch_worker_request(conn, req_id, opcode, std::move(payload), cancel_state);
            {
                std::lock_guard<std::mutex> lk(conn->jobs_mu);
                conn->jobs.erase(req_id);
            }
            g_active_jobs.fetch_sub(1, std::memory_order_acq_rel);
            {
                std::lock_guard<std::mutex> lk(conn->worker_mu);
                --conn->active_workers;
            }
            conn->worker_cv.notify_one();
        }).detach();
    }

    conn->closed.store(true, std::memory_order_release);
    conn->cancel_all_jobs();
    conn->worker_cv.notify_all();
    {
        std::lock_guard<std::mutex> lk(g_clients_mu);
        g_active_client_fds.erase(conn->fd);
    }
    ::shutdown(conn->fd, SHUT_RDWR);
    g_active_clients.fetch_sub(1, std::memory_order_acq_rel);
}

// ============================================================================
// Reverse-Connect & attach.req Handling
// ============================================================================

bool connect_to_client(const std::string& abstract_name, const std::string& token,
                       int max_retries) {
    if (abstract_name.empty()) return false;
    struct sockaddr_un addr{};
    if (abstract_name.size() > sizeof(addr.sun_path) - 1) {
        log_msg(LogLevel::Error, "Abstract socket name too long (%zu)", abstract_name.size());
        return false;
    }

    addr.sun_family = AF_UNIX;
    addr.sun_path[0] = '\0';
    std::memcpy(addr.sun_path + 1, abstract_name.data(), abstract_name.size());
    socklen_t addrlen =
        static_cast<socklen_t>(offsetof(struct sockaddr_un, sun_path) + 1 + abstract_name.size());

    int sock = -1;
    int last_errno = 0;
    for (int attempt = 0; attempt < max_retries; ++attempt) {
        sock = ::socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (sock < 0) {
            log_msg(LogLevel::Error, "socket() failed: %s", std::strerror(errno));
            return false;
        }
        if (::connect(sock, reinterpret_cast<struct sockaddr*>(&addr), addrlen) == 0) {
            break;
        }
        last_errno = errno;
        ::close(sock);
        sock = -1;
        if (last_errno == ECONNREFUSED || last_errno == ENOENT ||
            last_errno == EAGAIN || last_errno == EINTR) {
            std::this_thread::sleep_for(std::chrono::milliseconds(15));
            continue;
        }
        break;
    }

    if (sock < 0) {
        log_msg(LogLevel::Warn, "connect(@%s) failed: %s",
                abstract_name.c_str(), std::strerror(last_errno));
        return false;
    }

    // Verify peer UID via kernel SO_PEERCRED before trusting the socket.
    struct ucred cred{};
    socklen_t clen = sizeof(cred);
    if (::getsockopt(sock, SOL_SOCKET, SO_PEERCRED, &cred, &clen) != 0) {
        log_msg(LogLevel::Error, "SO_PEERCRED failed: %s", std::strerror(errno));
        ::close(sock);
        return false;
    }
    if (cred.uid != g_expected_uid) {
        log_msg(LogLevel::Error, "Peer UID mismatch: got %u expected %u; rejecting",
                static_cast<unsigned>(cred.uid), static_cast<unsigned>(g_expected_uid));
        ::close(sock);
        return false;
    }

    std::string selinux_ctx = read_selinux_context();
    BinWriter hello(32 + token.size() + selinux_ctx.size());
    hello.write_u32(ROOTD_VERSION);
    hello.write_u32(static_cast<uint32_t>(::getpid()));
    hello.write_u32(static_cast<uint32_t>(::getuid()));
    hello.write_str(token);
    hello.write_str(selinux_ctx);
    hello.write_u64(g_start_wall_ms);

    auto conn = std::make_shared<ClientConn>(sock);
    if (!conn->send_frame(0, OP_HELLO, FLAG_FINAL, hello.bytes())) {
        log_msg(LogLevel::Warn, "Failed to send OP_HELLO to @%s", abstract_name.c_str());
        return false;
    }

    {
        std::lock_guard<std::mutex> lk(g_clients_mu);
        g_active_client_fds.insert(sock);
    }
    g_active_clients.fetch_add(1, std::memory_order_acq_rel);
    std::thread(handle_client, std::move(conn)).detach();
    log_msg(LogLevel::Info, "Connected to client @%s (peer pid=%d uid=%u)",
            abstract_name.c_str(), static_cast<int>(cred.pid), static_cast<unsigned>(cred.uid));
    return true;
}

void process_attach_req(int ctl_dirfd) {
    int fd = ::openat(ctl_dirfd, "attach.req", O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return;

    struct stat st{};
    if (::fstat(fd, &st) != 0) {
        ::close(fd);
        return;
    }
    if (!S_ISREG(st.st_mode) || st.st_uid != g_expected_uid || st.st_size > 4096) {
        log_msg(LogLevel::Warn, "Rejected attach.req: mode=0%o uid=%u size=%lld",
                static_cast<unsigned>(st.st_mode), static_cast<unsigned>(st.st_uid),
                static_cast<long long>(st.st_size));
        ::close(fd);
        return;
    }
    if (st.st_size == 0) {
        // Writer may not have flushed/closed yet; wait for IN_CLOSE_WRITE / IN_MOVED_TO.
        ::close(fd);
        return;
    }

    std::string content;
    content.resize(static_cast<size_t>(st.st_size));
    size_t got = 0;
    while (got < content.size()) {
        ssize_t r = ::read(fd, content.data() + got, content.size() - got);
        if (r > 0) {
            got += static_cast<size_t>(r);
        } else if (r == 0) {
            break;
        } else {
            if (errno == EINTR) continue;
            break;
        }
    }
    ::close(fd);
    content.resize(got);

    ::unlinkat(ctl_dirfd, "attach.req", 0);

    std::vector<std::string> lines;
    size_t pos = 0;
    while (pos < content.size()) {
        size_t nl = content.find('\n', pos);
        std::string line = (nl == std::string::npos)
                               ? content.substr(pos)
                               : content.substr(pos, nl - pos);
        if (!line.empty() && line.back() == '\r') line.pop_back();
        lines.push_back(std::move(line));
        if (nl == std::string::npos) break;
        pos = nl + 1;
    }

    if (lines.size() >= 2 && !lines[0].empty() && !lines[1].empty()) {
        connect_to_client(lines[0], lines[1], 10);
    } else {
        log_msg(LogLevel::Warn, "Malformed attach.req (%zu lines)", lines.size());
    }
}

// ============================================================================
// Daemonization, Single-Instance Lockfile & Pidfile
// ============================================================================

bool daemonize_process() {
    pid_t pid = ::fork();
    if (pid < 0) return false;
    if (pid > 0) ::_exit(0);

    if (::setsid() < 0) return false;
    ::signal(SIGHUP, SIG_IGN);

    pid = ::fork();
    if (pid < 0) return false;
    if (pid > 0) ::_exit(0);

    if (::chdir("/") != 0) {
        // Non-fatal
    }

    int devnull = ::open("/dev/null", O_RDWR);
    if (devnull >= 0) {
        ::dup2(devnull, STDIN_FILENO);
        ::dup2(devnull, STDOUT_FILENO);
        ::dup2(devnull, STDERR_FILENO);
        if (devnull > 2) ::close(devnull);
    }
    return true;
}

bool proc_comm_is_rootd(pid_t pid) {
    char path[64];
    std::snprintf(path, sizeof(path), "/proc/%d/comm", static_cast<int>(pid));
    std::string comm = trim_trailing(read_small_text_file(path, 64));
    return comm.find("avium_rootd") != std::string::npos;
}

int acquire_instance_lock(uid_t app_uid, bool replace_existing) {
    std::string suffix = ".aviumfiles_rootd_" + std::to_string(app_uid) + ".lock";
    const std::string candidates[] = {
        "/data/local/tmp/" + suffix,
        "/data/adb/" + suffix,
#ifndef __ANDROID__
        "/tmp/" + suffix,
#endif
    };

    int lock_fd = -1;
    std::string used_path;
    for (const auto& candidate : candidates) {
        lock_fd = ::open(candidate.c_str(), O_CREAT | O_RDWR | O_CLOEXEC, 0600);
        if (lock_fd >= 0) {
            used_path = candidate;
            break;
        }
    }
    if (lock_fd < 0) {
        log_msg(LogLevel::Error, "Failed to open lockfile: %s", std::strerror(errno));
        return -1;
    }

    if (::flock(lock_fd, LOCK_EX | LOCK_NB) != 0) {
        if ((errno == EWOULDBLOCK || errno == EAGAIN) && replace_existing) {
            char pbuf[64] = {};
            ssize_t n = ::pread(lock_fd, pbuf, sizeof(pbuf) - 1, 0);
            pid_t old_pid = (n > 0) ? static_cast<pid_t>(std::atoi(pbuf)) : 0;
            if (old_pid > 1 && old_pid != ::getpid() && proc_comm_is_rootd(old_pid)) {
                log_msg(LogLevel::Info, "Replacing existing avium_rootd pid=%d",
                        static_cast<int>(old_pid));
                ::kill(old_pid, SIGTERM);
                bool locked = false;
                for (int i = 0; i < 25; ++i) {
                    std::this_thread::sleep_for(std::chrono::milliseconds(10));
                    if (::flock(lock_fd, LOCK_EX | LOCK_NB) == 0) {
                        locked = true;
                        break;
                    }
                }
                if (!locked && proc_comm_is_rootd(old_pid)) {
                    log_msg(LogLevel::Warn, "Force killing avium_rootd pid=%d",
                            static_cast<int>(old_pid));
                    ::kill(old_pid, SIGKILL);
                    for (int i = 0; i < 25; ++i) {
                        std::this_thread::sleep_for(std::chrono::milliseconds(10));
                        if (::flock(lock_fd, LOCK_EX | LOCK_NB) == 0) {
                            locked = true;
                            break;
                        }
                    }
                }
                if (!locked) {
                    log_msg(LogLevel::Error, "Lockfile still held after replace: %s",
                            used_path.c_str());
                    ::close(lock_fd);
                    return -1;
                }
            } else {
                log_msg(LogLevel::Warn, "Lockfile held by non-matching pid=%d",
                        static_cast<int>(old_pid));
                ::close(lock_fd);
                return -1;
            }
        } else {
            log_msg(LogLevel::Info, "Another avium_rootd instance already holds %s",
                    used_path.c_str());
            ::close(lock_fd);
            return -1;
        }
    }

    if (::ftruncate(lock_fd, 0) == 0) {
        std::string pid_text = std::to_string(::getpid()) + "\n";
        ssize_t ignored = ::pwrite(lock_fd, pid_text.data(), pid_text.size(), 0);
        (void)ignored;
    }
    return lock_fd;
}

bool write_pidfile_atomic(int ctl_dirfd, uid_t app_uid) {
    ::unlinkat(ctl_dirfd, "rootd.pid.tmp", 0);
    int fd = ::openat(ctl_dirfd, "rootd.pid.tmp",
                      O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0644);
    if (fd < 0) {
        log_msg(LogLevel::Error, "openat(rootd.pid.tmp) failed: %s", std::strerror(errno));
        return false;
    }

    std::string text = std::to_string(::getpid()) + "\n" + std::to_string(ROOTD_VERSION) + "\n";
    bool ok = write_exact(fd, reinterpret_cast<const uint8_t*>(text.data()), text.size());
    ::fchmod(fd, 0644);
    if (::fchown(fd, app_uid, app_uid) != 0) {
        log_msg(LogLevel::Warn, "fchown(rootd.pid.tmp) failed: %s", std::strerror(errno));
    }
    ::fsync(fd);
    ::close(fd);

    if (!ok) {
        ::unlinkat(ctl_dirfd, "rootd.pid.tmp", 0);
        return false;
    }
    if (::renameat(ctl_dirfd, "rootd.pid.tmp", ctl_dirfd, "rootd.pid") != 0) {
        log_msg(LogLevel::Error, "renameat(rootd.pid) failed: %s", std::strerror(errno));
        ::unlinkat(ctl_dirfd, "rootd.pid.tmp", 0);
        return false;
    }
    return true;
}

bool parse_u64_arg(const char* str, uint64_t& out) {
    if (!str || *str == '\0') return false;
    char* end = nullptr;
    errno = 0;
    unsigned long long val = std::strtoull(str, &end, 10);
    if (errno != 0 || end == str || *end != '\0') return false;
    out = static_cast<uint64_t>(val);
    return true;
}

}  // namespace

int main(int argc, char** argv) {
    bool has_uid = false;
    uint64_t parsed_uid = 0;
    std::string ctl_dir;
    std::string init_socket;
    std::string init_token;
    uint64_t idle_sec = 900;
    bool replace_existing = false;

    for (int i = 1; i < argc; ++i) {
        std::string arg = argv[i];
        if (arg == "--uid" && i + 1 < argc) {
            if (!parse_u64_arg(argv[++i], parsed_uid)) return 2;
            has_uid = true;
        } else if (arg == "--ctl-dir" && i + 1 < argc) {
            ctl_dir = argv[++i];
        } else if (arg == "--socket" && i + 1 < argc) {
            init_socket = argv[++i];
        } else if (arg == "--token" && i + 1 < argc) {
            init_token = argv[++i];
        } else if (arg == "--idle-sec" && i + 1 < argc) {
            if (!parse_u64_arg(argv[++i], idle_sec)) return 2;
            if (idle_sec == 0) idle_sec = 900;
        } else if (arg == "--replace") {
            replace_existing = true;
        } else if (arg == "--foreground") {
            g_foreground = true;
        } else {
            return 2;
        }
    }

    if (!has_uid || ctl_dir.empty()) {
        return 2;
    }
    g_expected_uid = static_cast<uid_t>(parsed_uid);

    ::umask(0077);
    ::signal(SIGPIPE, SIG_IGN);

    // Ensure adequate open file descriptor limit for parallel RPC + loop operations.
    {
        struct rlimit rl{};
        if (::getrlimit(RLIMIT_NOFILE, &rl) == 0) {
            rlim_t target = 4096;
            if (rl.rlim_cur < target) {
                rlim_t new_hard = (rl.rlim_max == RLIM_INFINITY || rl.rlim_max >= target) ? rl.rlim_max : target;
                struct rlimit next{target, new_hard};
                if (::setrlimit(RLIMIT_NOFILE, &next) != 0 && rl.rlim_max != RLIM_INFINITY && rl.rlim_max > rl.rlim_cur) {
                    struct rlimit soft_only{rl.rlim_max, rl.rlim_max};
                    ::setrlimit(RLIMIT_NOFILE, &soft_only);
                }
            }
        }
    }

    if (!g_foreground) {
        if (!daemonize_process()) {
            return 1;
        }
    }

    // Best-effort join global init mount namespace (like `su --mount-master`)
    // so mounts performed by rootd are visible across processes.
    {
        int mntns = ::open("/proc/1/ns/mnt", O_RDONLY | O_CLOEXEC);
        if (mntns >= 0) {
            ::setns(mntns, CLONE_NEWNS);
            ::close(mntns);
        }
    }

    ::prctl(PR_SET_NAME, "avium_rootd", 0, 0, 0);
    g_start_wall_ms = now_wall_ms();
    g_start_mono_ms = now_mono_ms();

    int efd = ::eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (efd < 0) {
        log_msg(LogLevel::Error, "eventfd failed: %s", std::strerror(errno));
        return 1;
    }
    g_shutdown_eventfd.store(efd, std::memory_order_release);

    struct sigaction sa{};
    sa.sa_handler = on_term_signal;
    sigemptyset(&sa.sa_mask);
    ::sigaction(SIGTERM, &sa, nullptr);
    ::sigaction(SIGINT, &sa, nullptr);

    int lock_fd = acquire_instance_lock(g_expected_uid, replace_existing);
    if (lock_fd < 0) {
        ::close(efd);
        return 1;
    }

    int ctl_dirfd = ::open(ctl_dir.c_str(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (ctl_dirfd < 0) {
        log_msg(LogLevel::Error, "open(%s) failed: %s", ctl_dir.c_str(), std::strerror(errno));
        ::close(lock_fd);
        ::close(efd);
        return 1;
    }

    if (!write_pidfile_atomic(ctl_dirfd, g_expected_uid)) {
        ::close(ctl_dirfd);
        ::close(lock_fd);
        ::close(efd);
        return 1;
    }

    // Restore standard umask after lockfile/pidfile creation so created files,
    // directories (FILE_OP_MKDIR_P), and OP_EXEC child processes get 0755/0644.
    ::umask(0022);

    int ifd = ::inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    if (ifd < 0) {
        log_msg(LogLevel::Error, "inotify_init1 failed: %s", std::strerror(errno));
        ::unlinkat(ctl_dirfd, "rootd.pid", 0);
        ::close(ctl_dirfd);
        ::close(lock_fd);
        ::close(efd);
        return 1;
    }

    if (::inotify_add_watch(ifd, ctl_dir.c_str(), IN_CLOSE_WRITE | IN_MOVED_TO) < 0) {
        log_msg(LogLevel::Error, "inotify_add_watch(%s) failed: %s",
                ctl_dir.c_str(), std::strerror(errno));
        ::close(ifd);
        ::unlinkat(ctl_dirfd, "rootd.pid", 0);
        ::close(ctl_dirfd);
        ::close(lock_fd);
        ::close(efd);
        return 1;
    }

    int epfd = ::epoll_create1(EPOLL_CLOEXEC);
    if (epfd < 0) {
        log_msg(LogLevel::Error, "epoll_create1 failed: %s", std::strerror(errno));
        ::close(ifd);
        ::unlinkat(ctl_dirfd, "rootd.pid", 0);
        ::close(ctl_dirfd);
        ::close(lock_fd);
        ::close(efd);
        return 1;
    }

    struct epoll_event ev{};
    ev.events = EPOLLIN;
    ev.data.fd = ifd;
    ::epoll_ctl(epfd, EPOLL_CTL_ADD, ifd, &ev);

    ev.events = EPOLLIN;
    ev.data.fd = efd;
    ::epoll_ctl(epfd, EPOLL_CTL_ADD, efd, &ev);

    log_msg(LogLevel::Info, "avium_rootd v%u started pid=%d uid=%u target_uid=%u idle=%llus",
            ROOTD_VERSION, static_cast<int>(::getpid()), static_cast<unsigned>(::getuid()),
            static_cast<unsigned>(g_expected_uid), static_cast<unsigned long long>(idle_sec));

    // Initial reverse-connect if supplied on CLI.
    if (!init_socket.empty() && !init_token.empty()) {
        connect_to_client(init_socket, init_token, 10);
    }
    // Also process any pre-existing attach.req written before watch was armed.
    process_attach_req(ctl_dirfd);

    uint64_t idle_since_ms = now_mono_ms();
    uint64_t idle_limit_ms = idle_sec * 1000ULL;
    alignas(struct inotify_event) char ibuf[4096];

    while (!g_shutdown_requested.load(std::memory_order_acquire)) {
        struct epoll_event events[8];
        int n = ::epoll_wait(epfd, events, 8, 1000);
        if (n < 0) {
            if (errno == EINTR) continue;
            log_msg(LogLevel::Error, "epoll_wait failed: %s", std::strerror(errno));
            break;
        }

        for (int i = 0; i < n; ++i) {
            if (events[i].data.fd == efd) {
                uint64_t val = 0;
                ssize_t ignored = ::read(efd, &val, sizeof(val));
                (void)ignored;
                g_shutdown_requested.store(true, std::memory_order_release);
                break;
            }
            if (events[i].data.fd == ifd) {
                bool saw_attach = false;
                while (true) {
                    ssize_t len = ::read(ifd, ibuf, sizeof(ibuf));
                    if (len <= 0) break;
                    ssize_t off = 0;
                    while (off < len) {
                        const auto* iev =
                            reinterpret_cast<const struct inotify_event*>(ibuf + off);
                        if (iev->len > 0 && std::strcmp(iev->name, "attach.req") == 0) {
                            saw_attach = true;
                        }
                        off += static_cast<ssize_t>(sizeof(struct inotify_event) + iev->len);
                    }
                }
                if (saw_attach) {
                    process_attach_req(ctl_dirfd);
                }
            }
        }

        if (g_shutdown_requested.load(std::memory_order_acquire)) {
            break;
        }

        uint64_t now = now_mono_ms();
        if (g_active_clients.load(std::memory_order_acquire) > 0 ||
            g_active_jobs.load(std::memory_order_acquire) > 0) {
            idle_since_ms = now;
        } else if (now - idle_since_ms >= idle_limit_ms) {
            log_msg(LogLevel::Info, "Idle timeout reached (%llus); exiting",
                    static_cast<unsigned long long>(idle_sec));
            break;
        }
    }

    // Graceful teardown: wake client threads and allow brief drain before exit.
    request_shutdown();
    for (int i = 0; i < 50; ++i) {
        if (g_active_clients.load(std::memory_order_acquire) == 0 &&
            g_active_jobs.load(std::memory_order_acquire) == 0) {
            break;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }

    ::unlinkat(ctl_dirfd, "rootd.pid", 0);
    ::close(epfd);
    ::close(ifd);
    ::close(ctl_dirfd);
    ::close(lock_fd);
    ::close(efd);
    return 0;
}
