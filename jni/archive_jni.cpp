// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

#include <jni.h>

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#ifdef __ANDROID__
#include <android/log.h>
#define LOG_TAG "AviumArchiveJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#else
#define LOGI(...) do {} while (0)
#define LOGW(...) fprintf(stderr, "[W] " __VA_ARGS__)
#define LOGE(...) fprintf(stderr, "[E] " __VA_ARGS__)
#endif

// 7-Zip Format7zF headers (exported via lib7zip_format7zf)
#include "Common/MyWindows.h"
#include "Common/MyCom.h"
#include "Common/MyString.h"
#include "Common/UTFConvert.h"
#include "Windows/PropVariant.h"
#include "7zip/IStream.h"
#include "7zip/ICoder.h"
#include "7zip/Archive/IArchive.h"
#include "7zip/Compress/ZstdDecoder.h"

// Exported by Format7zF (ArchiveExports.cpp & DllExports2.cpp)
STDAPI CreateObject(const GUID *clsid, const GUID *iid, void **outObject);
STDAPI GetNumberOfFormats(UINT32 *numFormats);
STDAPI GetHandlerProperty2(UInt32 formatIndex, PROPID propID, PROPVARIANT *value);
STDAPI GetIsArc(UInt32 formatIndex, Func_IsArc *isArc);

namespace {

static constexpr UInt32 kMaxInspectEntries = 10000;
static constexpr size_t kHeaderProbeSize = 64 * 1024;
static constexpr uint64_t kWindowsEpochDiff = 116444736000000000ULL;

// =============================================================================
// String & Utility Helpers
// =============================================================================

std::string ToLowerAscii(const std::string &s) {
    std::string out = s;
    for (char &c : out) {
        c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    }
    return out;
}

std::string WideToUtf8(const wchar_t *wstr) {
    if (!wstr || !wstr[0]) return {};
    UString u(wstr);
    AString a;
    ConvertUnicodeToUTF8(u, a);
    return std::string(a.Ptr(), a.Len());
}

std::string GetFileBasename(const std::string &path) {
    size_t pos = path.find_last_of('/');
    return (pos == std::string::npos) ? path : path.substr(pos + 1);
}

std::string GetFileExtensionLower(const std::string &path) {
    std::string base = GetFileBasename(path);
    size_t dot = base.find_last_of('.');
    if (dot == std::string::npos || dot == 0 || dot + 1 >= base.size()) return {};
    return ToLowerAscii(base.substr(dot + 1));
}

std::string SynthesizeSingleEntryName(const std::string &archivePath) {
    std::string base = GetFileBasename(archivePath);
    size_t dot = base.find_last_of('.');
    if (dot != std::string::npos && dot > 0) {
        std::string stem = base.substr(0, dot);
        if (!stem.empty()) return stem;
    }
    return base.empty() ? "data.bin" : (base + ".out");
}

std::string JStringToUtf8(JNIEnv *env, jstring jstr) {
    if (!jstr) return {};
    const char *chars = env->GetStringUTFChars(jstr, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return result;
}

int64_t NowMonotonicMs() {
    struct timespec ts {};
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return static_cast<int64_t>(ts.tv_sec) * 1000LL +
           static_cast<int64_t>(ts.tv_nsec) / 1000000LL;
}

class JniProgressBridge {
public:
    JniProgressBridge(JNIEnv *env, jobject callback) : callerEnv_(env) {
        if (!env || !callback) return;
        env->GetJavaVM(&jvm_);
        jclass cls = env->GetObjectClass(callback);
        if (!cls) {
            env->ExceptionClear();
            return;
        }
        jmethodID mid = env->GetMethodID(cls, "onProgress", "(JJIILjava/lang/String;)Z");
        env->DeleteLocalRef(cls);
        if (!mid) {
            env->ExceptionClear();
            return;
        }
        jobject gref = env->NewGlobalRef(callback);
        if (!gref) {
            env->ExceptionClear();
            return;
        }
        callbackGlobal_ = gref;
        onProgressMid_ = mid;
    }

    ~JniProgressBridge() {
        if (callbackGlobal_) {
            JNIEnv *env = callerEnv_;
            if (jvm_) {
                JNIEnv *curEnv = nullptr;
                if (jvm_->GetEnv(reinterpret_cast<void **>(&curEnv), JNI_VERSION_1_6) == JNI_OK && curEnv) {
                    env = curEnv;
                }
            }
            if (env) {
                env->DeleteGlobalRef(callbackGlobal_);
            }
            callbackGlobal_ = nullptr;
        }
    }

    JniProgressBridge(const JniProgressBridge &) = delete;
    JniProgressBridge &operator=(const JniProgressBridge &) = delete;

    bool IsValid() const {
        return callbackGlobal_ != nullptr && onProgressMid_ != nullptr &&
               (jvm_ != nullptr || callerEnv_ != nullptr);
    }

    bool Emit(
        uint64_t bytesDone,
        uint64_t totalBytes,
        int currentIndex,
        int totalCount,
        const std::string &currentName
    ) const {
        if (!IsValid()) return true;

        JNIEnv *env = nullptr;
        bool attached = false;
        if (jvm_) {
            jint res = jvm_->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
            if (res == JNI_EDETACHED) {
                if (jvm_->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) {
                    return true;
                }
                attached = true;
            } else if (res != JNI_OK || !env) {
                return true;
            }
        } else {
            env = callerEnv_;
        }

        jstring jName = env->NewStringUTF(currentName.c_str());
        if (!jName) {
            env->ExceptionClear();
            jName = env->NewStringUTF("");
            if (!jName) {
                env->ExceptionClear();
                if (attached) jvm_->DetachCurrentThread();
                return true;
            }
        }

        jboolean cont = env->CallBooleanMethod(
            callbackGlobal_,
            onProgressMid_,
            static_cast<jlong>(bytesDone),
            static_cast<jlong>(totalBytes),
            static_cast<jint>(currentIndex),
            static_cast<jint>(totalCount),
            jName
        );
        env->DeleteLocalRef(jName);

        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            cont = JNI_FALSE;
        }

        if (attached) {
            jvm_->DetachCurrentThread();
        }
        return cont == JNI_TRUE;
    }

private:
    JavaVM *jvm_ = nullptr;
    JNIEnv *callerEnv_ = nullptr;
    jobject callbackGlobal_ = nullptr;
    jmethodID onProgressMid_ = nullptr;
};

std::string SanitizeTabField(const std::string &s) {
    std::string out = s;
    for (char &c : out) {
        if (c == '\t' || c == '\r' || c == '\n') c = ' ';
    }
    return out;
}

int64_t FileTimeToUnixMillis(const FILETIME &ft) {
    uint64_t t = (static_cast<uint64_t>(ft.dwHighDateTime) << 32) |
                 static_cast<uint64_t>(ft.dwLowDateTime);
    if (t <= kWindowsEpochDiff) return 0;
    return static_cast<int64_t>((t - kWindowsEpochDiff) / 10000ULL);
}

uint64_t PropToUInt64(const NWindows::NCOM::CPropVariant &prop) {
    switch (prop.vt) {
        case VT_UI1: return prop.bVal;
        case VT_UI2: return prop.uiVal;
        case VT_UI4: return prop.ulVal;
        case VT_UI8: return prop.uhVal.QuadPart;
        case VT_I1:  return prop.cVal > 0 ? static_cast<uint64_t>(prop.cVal) : 0;
        case VT_I2:  return prop.iVal > 0 ? static_cast<uint64_t>(prop.iVal) : 0;
        case VT_I4:  return prop.lVal > 0 ? static_cast<uint64_t>(prop.lVal) : 0;
        case VT_I8:  return prop.hVal.QuadPart > 0 ? static_cast<uint64_t>(prop.hVal.QuadPart) : 0;
        default: return 0;
    }
}

bool PropToBool(const NWindows::NCOM::CPropVariant &prop) {
    return prop.vt == VT_BOOL && prop.boolVal != VARIANT_FALSE;
}

// =============================================================================
// Strict Zip-Slip Path Sanitization & Safe Directory Creation
// =============================================================================

bool NormalizeRelativePath(const std::string &raw, std::string &normalizedOut, bool &hadUnsafe) {
    hadUnsafe = false;
    normalizedOut.clear();
    if (raw.empty()) return false;

    // Reject embedded null bytes
    if (raw.find('\0') != std::string::npos) {
        hadUnsafe = true;
        return false;
    }

    std::string s = raw;
    for (char &c : s) {
        if (c == '\\') c = '/';
    }

    // Reject absolute paths (leading '/')
    if (!s.empty() && s[0] == '/') {
        hadUnsafe = true;
        return false;
    }

    // Split on '/' and inspect every component
    std::vector<std::string> parts;
    size_t i = 0;
    while (i < s.size()) {
        size_t j = s.find('/', i);
        if (j == std::string::npos) j = s.size();
        std::string comp = s.substr(i, j - i);
        if (comp == "..") {
            hadUnsafe = true;
            return false;
        }
        if (!comp.empty() && comp != ".") {
            parts.push_back(std::move(comp));
        }
        i = j + 1;
    }

    if (parts.empty()) return false;

    for (size_t k = 0; k < parts.size(); ++k) {
        if (k > 0) normalizedOut.push_back('/');
        normalizedOut += parts[k];
    }
    return true;
}

bool EnsureDirRecursivePlain(const std::string &dirPath) {
    if (dirPath.empty()) return false;
    struct stat st {};
    if (stat(dirPath.c_str(), &st) == 0) {
        return S_ISDIR(st.st_mode);
    }
    size_t pos = 1;
    while (pos <= dirPath.size()) {
        size_t slash = dirPath.find('/', pos);
        std::string sub = (slash == std::string::npos) ? dirPath : dirPath.substr(0, slash);
        if (!sub.empty()) {
            if (mkdir(sub.c_str(), 0755) != 0 && errno != EEXIST) {
                return false;
            }
        }
        if (slash == std::string::npos) break;
        pos = slash + 1;
    }
    return stat(dirPath.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

// Safely creates subdirectories under canonDestDir verifying every component is
// a real directory (not a symlink escaping destDir) and stays within canonDestDir.
bool EnsureSafeSubdirs(const std::string &canonDestDir, const std::string &relDirPath, std::string &resolvedDirOut) {
    resolvedDirOut = canonDestDir;
    if (relDirPath.empty()) return true;

    std::string cur = canonDestDir;
    size_t i = 0;
    while (i < relDirPath.size()) {
        size_t j = relDirPath.find('/', i);
        if (j == std::string::npos) j = relDirPath.size();
        std::string comp = relDirPath.substr(i, j - i);
        if (comp.empty() || comp == ".") {
            i = j + 1;
            continue;
        }
        if (comp == "..") return false;
        cur += "/";
        cur += comp;

        struct stat lst {};
        if (lstat(cur.c_str(), &lst) == 0) {
            if (S_ISLNK(lst.st_mode) || !S_ISDIR(lst.st_mode)) {
                return false;
            }
        } else {
            if (mkdir(cur.c_str(), 0755) != 0 && errno != EEXIST) {
                return false;
            }
            if (lstat(cur.c_str(), &lst) != 0 || S_ISLNK(lst.st_mode) || !S_ISDIR(lst.st_mode)) {
                return false;
            }
        }
        i = j + 1;
    }

    char resolved[PATH_MAX];
    if (!realpath(cur.c_str(), resolved)) return false;
    std::string resolvedStr(resolved);
    if (resolvedStr != canonDestDir &&
        (resolvedStr.size() <= canonDestDir.size() ||
         resolvedStr.compare(0, canonDestDir.size(), canonDestDir) != 0 ||
         resolvedStr[canonDestDir.size()] != '/')) {
        return false;
    }
    resolvedDirOut = std::move(resolvedStr);
    return true;
}

bool ResolveSafeOutputFile(
    const std::string &canonDestDir,
    const std::string &normalizedRelPath,
    std::string &fullPathOut
) {
    size_t slash = normalizedRelPath.find_last_of('/');
    std::string parentRel = (slash == std::string::npos) ? "" : normalizedRelPath.substr(0, slash);
    std::string fileName = (slash == std::string::npos) ? normalizedRelPath : normalizedRelPath.substr(slash + 1);
    if (fileName.empty() || fileName == "." || fileName == "..") return false;

    std::string resolvedParent;
    if (!EnsureSafeSubdirs(canonDestDir, parentRel, resolvedParent)) {
        return false;
    }
    fullPathOut = resolvedParent + "/" + fileName;

    // If destination already exists and is a symlink or directory, refuse to follow/overwrite
    struct stat lst {};
    if (lstat(fullPathOut.c_str(), &lst) == 0) {
        if (S_ISLNK(lst.st_mode) || S_ISDIR(lst.st_mode)) {
            return false;
        }
    }
    return true;
}

// =============================================================================
// Stream Implementations for 7-Zip COM Interfaces
// =============================================================================

class CMemSeqInStream final : public ISequentialInStream, public CMyUnknownImp {
public:
    Z7_COM_UNKNOWN_IMP_1(ISequentialInStream)
public:
    CMemSeqInStream(const uint8_t *data, size_t size) : data_(data), size_(size), pos_(0) {}

    Z7_COM7F_IMF(Read(void *data, UInt32 size, UInt32 *processedSize)) override {
        size_t rem = size_ - pos_;
        size_t toCopy = std::min(static_cast<size_t>(size), rem);
        if (toCopy > 0 && data) {
            memcpy(data, data_ + pos_, toCopy);
            pos_ += toCopy;
        }
        if (processedSize) *processedSize = static_cast<UInt32>(toCopy);
        return S_OK;
    }

private:
    const uint8_t *data_;
    size_t size_;
    size_t pos_;
};

class CVecSeqOutStream final : public ISequentialOutStream, public CMyUnknownImp {
public:
    Z7_COM_UNKNOWN_IMP_1(ISequentialOutStream)
public:
    explicit CVecSeqOutStream(uint64_t maxBytes) : maxBytes_(maxBytes) {}

    Z7_COM7F_IMF(Write(const void *data, UInt32 size, UInt32 *processedSize)) override {
        if (processedSize) *processedSize = 0;
        if (size == 0) return S_OK;
        if (maxBytes_ > 0 && (buf_.size() + size > maxBytes_)) {
            return E_OUTOFMEMORY;
        }
        const uint8_t *bytes = static_cast<const uint8_t *>(data);
        buf_.insert(buf_.end(), bytes, bytes + size);
        if (processedSize) *processedSize = size;
        return S_OK;
    }

    const std::vector<uint8_t> &Buffer() const { return buf_; }

private:
    std::vector<uint8_t> buf_;
    uint64_t maxBytes_;
};

class CPosixFileInStream final : public IInStream, public IStreamGetSize, public CMyUnknownImp {
public:
    Z7_COM_UNKNOWN_IMP_2(IInStream, IStreamGetSize)
public:
    CPosixFileInStream() : fd_(-1), size_(0) {}
    ~CPosixFileInStream() { Close(); }

    bool Open(const std::string &path) {
        Close();
        fd_ = ::open(path.c_str(), O_RDONLY);
        if (fd_ < 0) return false;
        struct stat st {};
        if (fstat(fd_, &st) != 0 || !S_ISREG(st.st_mode)) {
            Close();
            return false;
        }
        size_ = static_cast<uint64_t>(st.st_size);
        bytesRead_ = 0;
        lastEmitMs_ = 0;
        cancelled_.store(false, std::memory_order_release);
        return true;
    }

    void SetProgressHook(const JniProgressBridge *progress, std::string displayName) {
        progress_ = progress;
        displayName_ = std::move(displayName);
    }

    bool IsCancelled() const { return cancelled_.load(std::memory_order_acquire); }
    void MarkCancelled() { cancelled_.store(true, std::memory_order_release); }

    void Close() {
        if (fd_ >= 0) {
            ::close(fd_);
            fd_ = -1;
        }
        size_ = 0;
    }

    uint64_t FileSize() const { return size_; }

    Z7_COM7F_IMF(Read(void *data, UInt32 size, UInt32 *processedSize)) override {
        if (processedSize) *processedSize = 0;
        if (fd_ < 0) return E_FAIL;
        if (cancelled_.load(std::memory_order_acquire)) return E_ABORT;
        if (size == 0) return S_OK;
        ssize_t n;
        do {
            n = ::read(fd_, data, size);
        } while (n < 0 && errno == EINTR);
        if (n < 0) return E_FAIL;
        if (processedSize) *processedSize = static_cast<UInt32>(n);
        if (n > 0 && progress_ && progress_->IsValid()) {
            bytesRead_ += static_cast<uint64_t>(n);
            int64_t now = NowMonotonicMs();
            if (lastEmitMs_ == 0 || now - lastEmitMs_ >= 80) {
                lastEmitMs_ = now;
                uint64_t clamped = std::min<uint64_t>(bytesRead_, size_);
                if (!progress_->Emit(clamped, size_, 0, 1, displayName_)) {
                    cancelled_.store(true, std::memory_order_release);
                    return E_ABORT;
                }
            }
        }
        return S_OK;
    }

    Z7_COM7F_IMF(Seek(Int64 offset, UInt32 seekOrigin, UInt64 *newPosition)) override {
        if (fd_ < 0) return E_FAIL;
        int whence;
        switch (seekOrigin) {
            case STREAM_SEEK_SET: whence = SEEK_SET; break;
            case STREAM_SEEK_CUR: whence = SEEK_CUR; break;
            case STREAM_SEEK_END: whence = SEEK_END; break;
            default: return STG_E_INVALIDFUNCTION;
        }
        off_t curPos = ::lseek(fd_, 0, SEEK_CUR);
        if (curPos < 0) return E_FAIL;
        int64_t target = 0;
        if (whence == SEEK_SET) target = offset;
        else if (whence == SEEK_CUR) target = static_cast<int64_t>(curPos) + offset;
        else target = static_cast<int64_t>(size_) + offset;

        if (target < 0) {
            return HRESULT_WIN32_ERROR_NEGATIVE_SEEK;
        }
        off_t res = ::lseek(fd_, static_cast<off_t>(target), SEEK_SET);
        if (res < 0) return E_FAIL;
        if (newPosition) *newPosition = static_cast<UInt64>(res);
        return S_OK;
    }

    Z7_COM7F_IMF(GetSize(UInt64 *size)) override {
        if (size) *size = size_;
        return S_OK;
    }

private:
    int fd_;
    uint64_t size_;
    const JniProgressBridge *progress_ = nullptr;
    std::string displayName_;
    uint64_t bytesRead_ = 0;
    int64_t lastEmitMs_ = 0;
    std::atomic<bool> cancelled_{false};
};

class CPosixFileOutStream final : public ISequentialOutStream, public CMyUnknownImp {
public:
    Z7_COM_UNKNOWN_IMP_1(ISequentialOutStream)
public:
    CPosixFileOutStream() : fd_(-1) {}
    ~CPosixFileOutStream() { Close(); }

    bool OpenCreateNoFollow(const std::string &path) {
        Close();
        fd_ = ::open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0644);
        return fd_ >= 0;
    }

    void Close() {
        if (fd_ >= 0) {
            ::close(fd_);
            fd_ = -1;
        }
    }

    Z7_COM7F_IMF(Write(const void *data, UInt32 size, UInt32 *processedSize)) override {
        if (processedSize) *processedSize = 0;
        if (fd_ < 0) return E_FAIL;
        const uint8_t *p = static_cast<const uint8_t *>(data);
        UInt32 remaining = size;
        while (remaining > 0) {
            ssize_t n;
            do {
                n = ::write(fd_, p, remaining);
            } while (n < 0 && errno == EINTR);
            if (n < 0) {
                if (processedSize) *processedSize = size - remaining;
                return E_FAIL;
            }
            p += n;
            remaining -= static_cast<UInt32>(n);
        }
        if (processedSize) *processedSize = size;
        return S_OK;
    }

private:
    int fd_;
};

class CArchiveOpenCallbackStub final : public IArchiveOpenCallback, public CMyUnknownImp {
public:
    Z7_COM_UNKNOWN_IMP_1(IArchiveOpenCallback)
public:
    Z7_COM7F_IMF(SetTotal(const UInt64 *, const UInt64 *)) override { return S_OK; }
    Z7_COM7F_IMF(SetCompleted(const UInt64 *, const UInt64 *)) override { return S_OK; }
};

// =============================================================================
// 7-Zip Format Handler Metadata & Probing
// =============================================================================

struct FormatInfo {
    UInt32 index = 0;
    std::string name;
    std::string lowerName;
    GUID classId{};
    bool hasClassId = false;
    std::vector<std::string> extensions;
    UInt32 flags = 0;
    UInt32 sigOffset = 0;
    std::vector<std::vector<uint8_t>> signatures;
    Func_IsArc isArc = nullptr;
};

bool MatchesAnySignature(const FormatInfo &fmt, const uint8_t *buf, size_t len) {
    if (fmt.signatures.empty()) return false;
    for (const auto &sig : fmt.signatures) {
        if (sig.empty()) continue;
        if (static_cast<size_t>(fmt.sigOffset) + sig.size() <= len) {
            if (memcmp(buf + fmt.sigOffset, sig.data(), sig.size()) == 0) {
                return true;
            }
        }
    }
    return false;
}

bool FormatHasExtension(const FormatInfo &fmt, const std::string &extLower) {
    if (extLower.empty()) return false;
    for (const auto &e : fmt.extensions) {
        if (e == extLower) return true;
    }
    return false;
}

bool IsLowPriorityOrNonArchiveFormat(const std::string &lowerName) {
    return lowerName == "split" ||
           lowerName == "base64" ||
           lowerName == "ihex" ||
           lowerName == "pe" ||
           lowerName == "elf" ||
           lowerName == "macho" ||
           lowerName == "mub" ||
           lowerName == "te" ||
           lowerName == "uefic" ||
           lowerName == "uefis" ||
           lowerName == "flv" ||
           lowerName == "swf" ||
           lowerName == "swf-c";
}

std::vector<FormatInfo> LoadAllFormats() {
    std::vector<FormatInfo> result;
    UInt32 numFormats = 0;
    if (GetNumberOfFormats(&numFormats) != S_OK || numFormats == 0) {
        return result;
    }
    result.reserve(numFormats);

    for (UInt32 i = 0; i < numFormats; ++i) {
        FormatInfo info;
        info.index = i;

        {
            NWindows::NCOM::CPropVariant prop;
            if (GetHandlerProperty2(i, NArchive::NHandlerPropID::kName, &prop) == S_OK &&
                prop.vt == VT_BSTR && prop.bstrVal) {
                info.name = WideToUtf8(prop.bstrVal);
                info.lowerName = ToLowerAscii(info.name);
            }
        }
        {
            NWindows::NCOM::CPropVariant prop;
            if (GetHandlerProperty2(i, NArchive::NHandlerPropID::kClassID, &prop) == S_OK &&
                prop.vt == VT_BSTR && prop.bstrVal &&
                ::SysStringByteLen(prop.bstrVal) == sizeof(GUID)) {
                memcpy(&info.classId, prop.bstrVal, sizeof(GUID));
                info.hasClassId = true;
            }
        }
        {
            NWindows::NCOM::CPropVariant prop;
            if (GetHandlerProperty2(i, NArchive::NHandlerPropID::kExtension, &prop) == S_OK &&
                prop.vt == VT_BSTR && prop.bstrVal) {
                std::string exts = ToLowerAscii(WideToUtf8(prop.bstrVal));
                size_t pos = 0;
                while (pos < exts.size()) {
                    while (pos < exts.size() && exts[pos] == ' ') ++pos;
                    size_t end = exts.find(' ', pos);
                    if (end == std::string::npos) end = exts.size();
                    if (end > pos) info.extensions.push_back(exts.substr(pos, end - pos));
                    pos = end + 1;
                }
            }
        }
        {
            NWindows::NCOM::CPropVariant prop;
            if (GetHandlerProperty2(i, NArchive::NHandlerPropID::kFlags, &prop) == S_OK &&
                prop.vt == VT_UI4) {
                info.flags = prop.ulVal;
            }
        }
        {
            NWindows::NCOM::CPropVariant prop;
            if (GetHandlerProperty2(i, NArchive::NHandlerPropID::kSignatureOffset, &prop) == S_OK &&
                prop.vt == VT_UI4) {
                info.sigOffset = prop.ulVal;
            }
        }
        {
            NWindows::NCOM::CPropVariant prop;
            if (GetHandlerProperty2(i, NArchive::NHandlerPropID::kSignature, &prop) == S_OK &&
                prop.vt == VT_BSTR && prop.bstrVal) {
                UINT byteLen = ::SysStringByteLen(prop.bstrVal);
                if (byteLen > 0) {
                    const uint8_t *p = reinterpret_cast<const uint8_t *>(prop.bstrVal);
                    info.signatures.emplace_back(p, p + byteLen);
                }
            }
        }
        {
            NWindows::NCOM::CPropVariant prop;
            if (GetHandlerProperty2(i, NArchive::NHandlerPropID::kMultiSignature, &prop) == S_OK &&
                prop.vt == VT_BSTR && prop.bstrVal) {
                UINT byteLen = ::SysStringByteLen(prop.bstrVal);
                const uint8_t *p = reinterpret_cast<const uint8_t *>(prop.bstrVal);
                UINT pos = 0;
                while (pos < byteLen) {
                    UINT sigLen = p[pos++];
                    if (sigLen == 0 || pos + sigLen > byteLen) break;
                    info.signatures.emplace_back(p + pos, p + pos + sigLen);
                    pos += sigLen;
                }
            }
        }
        GetIsArc(i, &info.isArc);

        if (info.hasClassId && (info.flags & NArcInfoFlags::kHashHandler) == 0) {
            result.push_back(std::move(info));
        }
    }
    return result;
}

bool OpenArchiveWith7z(
    const std::string &archivePath,
    CMyComPtr<IInArchive> &archiveOut,
    CMyComPtr<IInStream> &streamOut,
    std::string &formatNameOut
) {
    auto *fileStreamSpec = new CPosixFileInStream();
    CMyComPtr<IInStream> fileStream(fileStreamSpec);
    if (!fileStreamSpec->Open(archivePath)) {
        LOGW("Failed to open archive file: %s\n", archivePath.c_str());
        return false;
    }

    // Read header probe buffer
    std::vector<uint8_t> header(std::min<uint64_t>(fileStreamSpec->FileSize(), kHeaderProbeSize));
    if (!header.empty()) {
        UInt32 readBytes = 0;
        size_t totalRead = 0;
        while (totalRead < header.size()) {
            if (fileStream->Read(header.data() + totalRead,
                                 static_cast<UInt32>(header.size() - totalRead),
                                 &readBytes) != S_OK || readBytes == 0) {
                break;
            }
            totalRead += readBytes;
        }
        header.resize(totalRead);
    }

    const std::string extLower = GetFileExtensionLower(archivePath);
    const std::vector<FormatInfo> formats = LoadAllFormats();
    if (formats.empty()) {
        LOGE("No 7-Zip formats registered!\n");
        return false;
    }

    // Priority order for content-based archive probing (works for renamed/extensionless files like app.apk.1)
    auto formatPriority = [](const std::string &lowerName) -> int {
        if (lowerName == "zip") return 0;
        if (lowerName == "7z") return 1;
        if (lowerName == "rar5") return 2;
        if (lowerName == "rar") return 3;
        if (lowerName == "tar") return 4;
        if (lowerName == "gzip") return 5;
        if (lowerName == "xz") return 6;
        if (lowerName == "bzip2") return 7;
        if (lowerName == "zstd") return 8;
        if (lowerName == "wim") return 9;
        if (lowerName == "udf") return 10;
        if (lowerName == "iso") return 11;
        if (lowerName == "cab") return 12;
        if (lowerName == "cpio") return 13;
        return 100;
    };

    // Build ranked list of candidate format indices (magic/IsArc ALWAYS beat extension!)
    std::vector<size_t> tier1; // Extension + (signature or IsArc == YES)
    std::vector<size_t> tier2; // Strong magic signature or IsArc == YES (extension-agnostic!)
    std::vector<size_t> tier3; // Extension match only (normal archive)
    std::vector<size_t> tier4; // Priority archive formats (content probe even if ext is unknown like .1)
    std::vector<size_t> tier5; // Remaining general archive handlers (fallback / SFX / kByExtOnlyOpen)
    std::vector<size_t> tier6; // Low-priority formats matching ext/sig

    for (size_t i = 0; i < formats.size(); ++i) {
        const FormatInfo &fmt = formats[i];
        if (fmt.lowerName == "split" && extLower != "001") continue;

        bool extMatch = FormatHasExtension(fmt, extLower);
        bool sigMatch = MatchesAnySignature(fmt, header.data(), header.size());
        bool isArcYes = (fmt.isArc != nullptr && !header.empty() &&
                         fmt.isArc(header.data(), header.size()) == k_IsArc_Res_YES);
        bool lowPrio = IsLowPriorityOrNonArchiveFormat(fmt.lowerName);

        if (lowPrio) {
            if (extMatch || sigMatch || isArcYes) tier6.push_back(i);
            continue;
        }

        if (extMatch && (sigMatch || isArcYes)) {
            tier1.push_back(i);
        } else if (sigMatch || isArcYes) {
            tier2.push_back(i);
        } else if (extMatch) {
            tier3.push_back(i);
        } else if (formatPriority(fmt.lowerName) < 100) {
            tier4.push_back(i);
        } else {
            tier5.push_back(i);
        }
    }

    // Sort by explicit archive priority (also prefers UDF over ISO for hybrid images)
    auto sortByPriority = [&](std::vector<size_t> &vec) {
        std::stable_sort(vec.begin(), vec.end(), [&](size_t a, size_t b) {
            return formatPriority(formats[a].lowerName) < formatPriority(formats[b].lowerName);
        });
    };
    sortByPriority(tier1);
    sortByPriority(tier2);
    sortByPriority(tier4);

    std::vector<std::pair<size_t, UInt64>> candidates;
    std::vector<bool> added(formats.size(), false);
    auto appendTier = [&](const std::vector<size_t> &tier, UInt64 maxCheck) {
        for (size_t idx : tier) {
            if (!added[idx]) {
                added[idx] = true;
                candidates.emplace_back(idx, maxCheck);
            }
        }
    };

    appendTier(tier1, 1ULL << 20);
    appendTier(tier2, 1ULL << 20);
    appendTier(tier3, 1ULL << 20);
    appendTier(tier4, 1ULL << 20);
    appendTier(tier5, 1ULL << 18);
    appendTier(tier6, 1ULL << 16);

    CMyComPtr<IArchiveOpenCallback> openCb(new CArchiveOpenCallbackStub());

    for (const auto &cand : candidates) {
        const FormatInfo &fmt = formats[cand.first];
        UInt64 newPos = 0;
        if (fileStream->Seek(0, STREAM_SEEK_SET, &newPos) != S_OK) {
            return false;
        }

        CMyComPtr<IInArchive> archive;
        if (CreateObject(&fmt.classId, &IID_IInArchive, reinterpret_cast<void **>(&archive)) != S_OK ||
            !archive) {
            continue;
        }

        UInt64 maxCheck = cand.second;
        HRESULT hr = archive->Open(fileStream, &maxCheck, openCb);
        if (hr == S_OK) {
            archiveOut = archive;
            streamOut = fileStream;
            formatNameOut = fmt.name;
            return true;
        }
        archive->Close();
    }

    return false;
}

bool GetItemEntryPath(IInArchive *archive, UInt32 index, const std::string &fallbackSingleName, std::string &outPath) {
    NWindows::NCOM::CPropVariant prop;
    if (archive->GetProperty(index, kpidPath, &prop) == S_OK &&
        prop.vt == VT_BSTR && prop.bstrVal) {
        outPath = WideToUtf8(prop.bstrVal);
    } else {
        outPath.clear();
    }
    if (outPath.empty()) {
        outPath = fallbackSingleName;
    }
    for (char &c : outPath) {
        if (c == '\\') c = '/';
    }
    return !outPath.empty();
}

bool ShouldSkipArchiveItem(IInArchive *archive, UInt32 index) {
    {
        NWindows::NCOM::CPropVariant prop;
        if (archive->GetProperty(index, kpidIsAnti, &prop) == S_OK && PropToBool(prop)) {
            return true;
        }
    }
    {
        NWindows::NCOM::CPropVariant prop;
        if (archive->GetProperty(index, kpidIsDeleted, &prop) == S_OK && PropToBool(prop)) {
            return true;
        }
    }
    {
        NWindows::NCOM::CPropVariant prop;
        if (archive->GetProperty(index, kpidIsAltStream, &prop) == S_OK && PropToBool(prop)) {
            return true;
        }
    }
    return false;
}

bool IsSymlinkItem(IInArchive *archive, UInt32 index) {
    {
        NWindows::NCOM::CPropVariant prop;
        if (archive->GetProperty(index, kpidSymLink, &prop) == S_OK &&
            prop.vt == VT_BSTR && prop.bstrVal && prop.bstrVal[0] != 0) {
            return true;
        }
    }
    {
        NWindows::NCOM::CPropVariant prop;
        if (archive->GetProperty(index, kpidPosixAttrib, &prop) == S_OK &&
            prop.vt == VT_UI4) {
            uint32_t mode = prop.ulVal;
            if ((mode & S_IFMT) == S_IFLNK) return true;
        }
    }
    return false;
}

// =============================================================================
// Extract Callback with Zip-Slip Protection
// =============================================================================

class CArchiveExtractCallbackImpl final : public IArchiveExtractCallback, public CMyUnknownImp {
public:
    Z7_COM_UNKNOWN_IMP_1(IArchiveExtractCallback)
public:
    CArchiveExtractCallbackImpl(
        IInArchive *archive,
        std::string canonDestDir,
        std::string fallbackSingleName,
        const JniProgressBridge *progress,
        int totalCount,
        UInt64 initialTotalBytes
    )
        : archive_(archive),
          canonDestDir_(std::move(canonDestDir)),
          fallbackSingleName_(std::move(fallbackSingleName)),
          progress_(progress),
          totalBytes_(initialTotalBytes),
          totalCount_(totalCount) {}

    Z7_COM7F_IMF(SetTotal(UInt64 size)) override {
        std::lock_guard<std::mutex> lk(progressMu_);
        if (size > 0) {
            totalBytes_ = size;
        }
        return cancelled_ ? E_ABORT : S_OK;
    }

    Z7_COM7F_IMF(SetCompleted(const UInt64 *completeValue)) override {
        uint64_t bytesDone = 0;
        uint64_t totalB = 0;
        int curCount = 0;
        int totCount = 0;
        std::string curName;
        bool shouldEmit = false;

        {
            std::lock_guard<std::mutex> lk(progressMu_);
            if (cancelled_) return E_ABORT;
            if (completeValue) {
                lastBytesDone_ = *completeValue;
            }
            if (progress_ && progress_->IsValid()) {
                int64_t now = NowMonotonicMs();
                if (lastEmitMs_ == 0 || now - lastEmitMs_ >= 80) {
                    lastEmitMs_ = now;
                    bytesDone = lastBytesDone_;
                    totalB = totalBytes_;
                    curCount = currentCount_;
                    totCount = totalCount_;
                    curName = currentName_;
                    shouldEmit = true;
                }
            }
        }

        if (shouldEmit) {
            if (!progress_->Emit(bytesDone, totalB, curCount, totCount, curName)) {
                std::lock_guard<std::mutex> lk(progressMu_);
                cancelled_ = true;
                return E_ABORT;
            }
        }
        return S_OK;
    }

    Z7_COM7F_IMF(GetStream(UInt32 index, ISequentialOutStream **outStream, Int32 askExtractMode)) override {
        *outStream = nullptr;
        currentOutStreamSpec_ = nullptr;
        currentOutStream_.Release();
        currentOutPath_.clear();
        currentIsFile_ = false;
        currentMTimeMs_ = 0;

        if (IsCancelled()) {
            return E_ABORT;
        }

        if (askExtractMode != NArchive::NExtract::NAskMode::kExtract) {
            return S_OK;
        }

        if (ShouldSkipArchiveItem(archive_, index) || IsSymlinkItem(archive_, index)) {
            return S_OK;
        }

        std::string rawPath;
        if (!GetItemEntryPath(archive_, index, fallbackSingleName_, rawPath)) {
            return S_OK;
        }

        std::string normPath;
        bool hadUnsafe = false;
        if (!NormalizeRelativePath(rawPath, normPath, hadUnsafe)) {
            if (hadUnsafe) {
                LOGW("Blocked unsafe archive entry path: %s\n", rawPath.c_str());
                hadSecurityViolation_ = true;
                return E_ABORT;
            }
            return S_OK;
        }

        {
            uint64_t bytesDone = 0;
            uint64_t totalB = 0;
            int curCount = 0;
            int totCount = 0;
            std::string curName;
            bool shouldEmit = false;

            {
                std::lock_guard<std::mutex> lk(progressMu_);
                if (cancelled_) return E_ABORT;
                currentName_ = GetFileBasename(normPath);
                currentCount_++;
                if (progress_ && progress_->IsValid()) {
                    int64_t now = NowMonotonicMs();
                    if (lastEmitMs_ == 0 || now - lastEmitMs_ >= 80) {
                        lastEmitMs_ = now;
                        bytesDone = lastBytesDone_;
                        totalB = totalBytes_;
                        curCount = currentCount_;
                        totCount = totalCount_;
                        curName = currentName_;
                        shouldEmit = true;
                    }
                }
            }

            if (shouldEmit) {
                if (!progress_->Emit(bytesDone, totalB, curCount, totCount, curName)) {
                    std::lock_guard<std::mutex> lk(progressMu_);
                    cancelled_ = true;
                    return E_ABORT;
                }
            }
        }

        bool isDir = false;
        {
            NWindows::NCOM::CPropVariant prop;
            if (archive_->GetProperty(index, kpidIsDir, &prop) == S_OK) {
                isDir = PropToBool(prop);
            }
        }
        {
            NWindows::NCOM::CPropVariant prop;
            if (archive_->GetProperty(index, kpidMTime, &prop) == S_OK && prop.vt == VT_FILETIME) {
                currentMTimeMs_ = FileTimeToUnixMillis(prop.filetime);
            }
        }

        if (isDir) {
            std::string resolvedDir;
            if (!EnsureSafeSubdirs(canonDestDir_, normPath, resolvedDir)) {
                LOGW("Blocked unsafe directory creation: %s\n", normPath.c_str());
                hadSecurityViolation_ = true;
                return E_ABORT;
            }
            extractedCount_++;
            return S_OK;
        }

        std::string fullPath;
        if (!ResolveSafeOutputFile(canonDestDir_, normPath, fullPath)) {
            LOGW("Blocked unsafe output file path: %s\n", normPath.c_str());
            hadSecurityViolation_ = true;
            return E_ABORT;
        }

        auto *fileOutSpec = new CPosixFileOutStream();
        CMyComPtr<ISequentialOutStream> fileOut(fileOutSpec);
        if (!fileOutSpec->OpenCreateNoFollow(fullPath)) {
            LOGW("Failed to create output file: %s (errno=%d)\n", fullPath.c_str(), errno);
            errorCount_++;
            return E_FAIL;
        }

        currentOutStreamSpec_ = fileOutSpec;
        currentOutStream_ = fileOut;
        currentOutPath_ = std::move(fullPath);
        currentIsFile_ = true;

        *outStream = fileOut.Detach();
        return S_OK;
    }

    Z7_COM7F_IMF(PrepareOperation(Int32)) override {
        return IsCancelled() ? E_ABORT : S_OK;
    }

    Z7_COM7F_IMF(SetOperationResult(Int32 opRes)) override {
        if (currentOutStreamSpec_) {
            currentOutStreamSpec_->Close();
            currentOutStreamSpec_ = nullptr;
        }
        if (currentOutStream_) {
            currentOutStream_.Release();
        }
        bool wasCancelled = IsCancelled();
        if (currentIsFile_) {
            if (!wasCancelled && opRes == NArchive::NExtract::NOperationResult::kOK) {
                if (currentMTimeMs_ > 0 && !currentOutPath_.empty()) {
                    struct timespec times[2];
                    times[0].tv_sec = currentMTimeMs_ / 1000;
                    times[0].tv_nsec = (currentMTimeMs_ % 1000) * 1000000L;
                    times[1] = times[0];
                    utimensat(AT_FDCWD, currentOutPath_.c_str(), times, AT_SYMLINK_NOFOLLOW);
                }
                extractedCount_++;
            } else {
                if (!wasCancelled) {
                    errorCount_++;
                }
                if (!currentOutPath_.empty()) {
                    ::unlink(currentOutPath_.c_str());
                }
            }
        } else if (!wasCancelled && opRes != NArchive::NExtract::NOperationResult::kOK) {
            errorCount_++;
        }
        currentOutPath_.clear();
        currentIsFile_ = false;
        currentMTimeMs_ = 0;
        return wasCancelled ? E_ABORT : S_OK;
    }

    void EmitFinalProgress() {
        if (!progress_ || !progress_->IsValid()) return;
        uint64_t finalBytes = 0;
        uint64_t totalB = 0;
        int finalCount = 0;
        {
            std::lock_guard<std::mutex> lk(progressMu_);
            if (cancelled_) return;
            totalB = totalBytes_;
            finalBytes = std::max<uint64_t>(lastBytesDone_, totalBytes_);
            finalCount = std::max(currentCount_, totalCount_);
        }
        progress_->Emit(finalBytes, totalB, finalCount, finalCount, "");
    }

    int ExtractedCount() const { return extractedCount_; }
    int ErrorCount() const { return errorCount_; }
    bool HadSecurityViolation() const { return hadSecurityViolation_; }
    bool IsCancelled() const {
        std::lock_guard<std::mutex> lk(progressMu_);
        return cancelled_;
    }

private:
    IInArchive *archive_;
    std::string canonDestDir_;
    std::string fallbackSingleName_;
    const JniProgressBridge *progress_ = nullptr;
    mutable std::mutex progressMu_;
    UInt64 totalBytes_ = 0;
    UInt64 lastBytesDone_ = 0;
    int totalCount_ = 0;
    int currentCount_ = 0;
    std::string currentName_;
    int64_t lastEmitMs_ = 0;
    bool cancelled_ = false;

    CPosixFileOutStream *currentOutStreamSpec_ = nullptr;
    CMyComPtr<ISequentialOutStream> currentOutStream_;
    std::string currentOutPath_;
    bool currentIsFile_ = false;
    int64_t currentMTimeMs_ = 0;
    int extractedCount_ = 0;
    int errorCount_ = 0;
    bool hadSecurityViolation_ = false;
};

class CZstdCompressProgress final : public ICompressProgressInfo, public CMyUnknownImp {
public:
    Z7_COM_UNKNOWN_IMP_1(ICompressProgressInfo)
public:
    CZstdCompressProgress(
        const JniProgressBridge *progress,
        CPosixFileInStream *inStream,
        uint64_t totalInBytes,
        std::string displayName
    )
        : progress_(progress),
          inStream_(inStream),
          totalInBytes_(totalInBytes),
          displayName_(std::move(displayName)) {}

    Z7_COM7F_IMF(SetRatioInfo(const UInt64 *inSize, const UInt64 *)) override {
        if (inStream_ && inStream_->IsCancelled()) return E_ABORT;
        if (!progress_ || !progress_->IsValid()) return S_OK;
        int64_t now = NowMonotonicMs();
        if (lastEmitMs_ == 0 || now - lastEmitMs_ >= 80) {
            lastEmitMs_ = now;
            uint64_t done = inSize ? std::min<uint64_t>(*inSize, totalInBytes_) : 0ULL;
            if (!progress_->Emit(done, totalInBytes_, 0, 1, displayName_)) {
                if (inStream_) inStream_->MarkCancelled();
                return E_ABORT;
            }
        }
        return S_OK;
    }

private:
    const JniProgressBridge *progress_ = nullptr;
    CPosixFileInStream *inStream_ = nullptr;
    uint64_t totalInBytes_ = 0;
    std::string displayName_;
    int64_t lastEmitMs_ = 0;
};

bool MatchesSingleTarget(const std::string &entryPath, const std::string &singleTarget) {
    if (singleTarget.empty()) return true;
    auto trimTrail = [](const std::string &s) {
        size_t end = s.size();
        while (end > 0 && s[end - 1] == '/') --end;
        return s.substr(0, end);
    };
    std::string normEntry = trimTrail(entryPath);
    std::string normTarget = trimTrail(singleTarget);
    if (normEntry == normTarget) return true;
    if (normEntry.size() > normTarget.size() &&
        normEntry.compare(0, normTarget.size(), normTarget) == 0 &&
        normEntry[normTarget.size()] == '/') {
        return true;
    }
    return false;
}

// Core C++ helpers
bool ZstdDecompressBufferCore(
    const uint8_t *inData,
    size_t inSize,
    uint64_t maxOutputBytes,
    std::vector<uint8_t> &outData
) {
    CMyComPtr<ISequentialInStream> inStream(new CMemSeqInStream(inData, inSize));
    auto *outStreamSpec = new CVecSeqOutStream(maxOutputBytes);
    CMyComPtr<ISequentialOutStream> outStream(outStreamSpec);
    CMyComPtr<ICompressCoder> decoder(new NCompress::NZstd::CDecoder());

    UInt64 inSize64 = static_cast<UInt64>(inSize);
    HRESULT hr = decoder->Code(inStream, outStream, &inSize64, nullptr, nullptr);
    if (hr != S_OK) {
        return false;
    }
    outData = outStreamSpec->Buffer();
    return true;
}

bool ZstdDecompressFileCore(
    const std::string &srcPath,
    const std::string &dstPath,
    const JniProgressBridge *progress
) {
    auto *inStreamSpec = new CPosixFileInStream();
    CMyComPtr<IInStream> inStream(inStreamSpec);
    if (!inStreamSpec->Open(srcPath)) {
        return false;
    }
    auto *outStreamSpec = new CPosixFileOutStream();
    CMyComPtr<ISequentialOutStream> outStream(outStreamSpec);
    if (!outStreamSpec->OpenCreateNoFollow(dstPath)) {
        return false;
    }
    const std::string displayName = GetFileBasename(dstPath);
    UInt64 inSize64 = inStreamSpec->FileSize();
    CMyComPtr<ICompressProgressInfo> zstdProgress;
    if (progress && progress->IsValid()) {
        inStreamSpec->SetProgressHook(progress, displayName);
        zstdProgress = new CZstdCompressProgress(progress, inStreamSpec, inSize64, displayName);
    }
    CMyComPtr<ICompressCoder> decoder(new NCompress::NZstd::CDecoder());
    HRESULT hr = decoder->Code(inStream, outStream, &inSize64, nullptr, zstdProgress);
    bool wasCancelled = inStreamSpec->IsCancelled();
    outStreamSpec->Close();
    inStreamSpec->Close();
    if (hr != S_OK || wasCancelled) {
        ::unlink(dstPath.c_str());
        return false;
    }
    if (progress && progress->IsValid()) {
        progress->Emit(inSize64, inSize64, 1, 1, displayName);
    }
    return true;
}

bool Inspect7zCore(const std::string &archivePath, std::vector<std::string> &linesOut) {
    linesOut.clear();
    CMyComPtr<IInArchive> archive;
    CMyComPtr<IInStream> stream;
    std::string formatName;
    if (!OpenArchiveWith7z(archivePath, archive, stream, formatName)) {
        return false;
    }

    UInt32 numItems = 0;
    if (archive->GetNumberOfItems(&numItems) != S_OK) {
        archive->Close();
        return false;
    }

    const std::string fallbackName = SynthesizeSingleEntryName(archivePath);
    linesOut.reserve(std::min<UInt32>(numItems, kMaxInspectEntries) + 1);
    linesOut.push_back("FORMAT:" + SanitizeTabField(formatName));

    UInt32 emitted = 0;
    for (UInt32 i = 0; i < numItems && emitted < kMaxInspectEntries; ++i) {
        if (ShouldSkipArchiveItem(archive, i)) continue;

        std::string rawPath;
        if (!GetItemEntryPath(archive, i, fallbackName, rawPath)) continue;

        while (!rawPath.empty() && rawPath.back() == '/') rawPath.pop_back();
        if (rawPath.empty()) continue;

        bool isDir = false;
        {
            NWindows::NCOM::CPropVariant prop;
            if (archive->GetProperty(i, kpidIsDir, &prop) == S_OK) {
                isDir = PropToBool(prop);
            }
        }
        uint64_t size = 0;
        {
            NWindows::NCOM::CPropVariant prop;
            if (archive->GetProperty(i, kpidSize, &prop) == S_OK) {
                size = PropToUInt64(prop);
            }
        }
        uint64_t packSize = 0;
        {
            NWindows::NCOM::CPropVariant prop;
            if (archive->GetProperty(i, kpidPackSize, &prop) == S_OK) {
                packSize = PropToUInt64(prop);
            }
        }
        int64_t mtimeMs = 0;
        {
            NWindows::NCOM::CPropVariant prop;
            if (archive->GetProperty(i, kpidMTime, &prop) == S_OK && prop.vt == VT_FILETIME) {
                mtimeMs = FileTimeToUnixMillis(prop.filetime);
            }
        }

        std::string displayPath = SanitizeTabField(rawPath);
        if (isDir) displayPath.push_back('/');

        char metaBuf[128];
        snprintf(metaBuf, sizeof(metaBuf), "\t%d\t%llu\t%llu\t%lld",
                 isDir ? 1 : 0,
                 static_cast<unsigned long long>(isDir ? 0ULL : size),
                 static_cast<unsigned long long>(isDir ? 0ULL : packSize),
                 static_cast<long long>(mtimeMs));
        linesOut.push_back(displayPath + metaBuf);
        emitted++;
    }

    archive->Close();
    return true;
}

int Extract7zCore(
    const std::string &archivePath,
    const std::string &destDir,
    const std::vector<std::string> &entryNames,
    const JniProgressBridge *progress
) {
    if (archivePath.empty() || destDir.empty()) return -1;
    if (!EnsureDirRecursivePlain(destDir)) {
        LOGE("Cannot create destination directory: %s\n", destDir.c_str());
        return -1;
    }

    char canonBuf[PATH_MAX];
    if (!realpath(destDir.c_str(), canonBuf)) {
        LOGE("Cannot canonicalize destination directory: %s\n", destDir.c_str());
        return -1;
    }
    const std::string canonDestDir(canonBuf);

    CMyComPtr<IInArchive> archive;
    CMyComPtr<IInStream> stream;
    std::string formatName;
    if (!OpenArchiveWith7z(archivePath, archive, stream, formatName)) {
        return -2;
    }

    UInt32 numItems = 0;
    if (archive->GetNumberOfItems(&numItems) != S_OK) {
        archive->Close();
        return -3;
    }

    const std::string fallbackName = SynthesizeSingleEntryName(archivePath);
    std::vector<UInt32> indices;
    UInt64 estimatedTotalBytes = 0;
    int totalCount = 0;

    if (entryNames.empty()) {
        totalCount = static_cast<int>(numItems);
        for (UInt32 i = 0; i < numItems; ++i) {
            if (ShouldSkipArchiveItem(archive, i)) continue;
            NWindows::NCOM::CPropVariant prop;
            if (archive->GetProperty(i, kpidSize, &prop) == S_OK) {
                estimatedTotalBytes += PropToUInt64(prop);
            }
        }
    } else {
        std::vector<std::string> normTargets;
        normTargets.reserve(entryNames.size());
        for (const auto &rawTarget : entryNames) {
            if (rawTarget.empty()) continue;
            std::string normTarget;
            bool targetUnsafe = false;
            if (!NormalizeRelativePath(rawTarget, normTarget, targetUnsafe)) {
                if (targetUnsafe) {
                    archive->Close();
                    return -4;
                }
                continue;
            }
            normTargets.push_back(std::move(normTarget));
        }
        if (normTargets.empty()) {
            archive->Close();
            return 0;
        }
        for (UInt32 i = 0; i < numItems; ++i) {
            if (ShouldSkipArchiveItem(archive, i)) continue;
            std::string rawPath;
            if (!GetItemEntryPath(archive, i, fallbackName, rawPath)) continue;
            std::string normEntry;
            bool entryUnsafe = false;
            if (!NormalizeRelativePath(rawPath, normEntry, entryUnsafe)) continue;
            bool matched = false;
            for (const auto &normTarget : normTargets) {
                if (MatchesSingleTarget(normEntry, normTarget)) {
                    matched = true;
                    break;
                }
            }
            if (matched) {
                indices.push_back(i);
                NWindows::NCOM::CPropVariant prop;
                if (archive->GetProperty(i, kpidSize, &prop) == S_OK) {
                    estimatedTotalBytes += PropToUInt64(prop);
                }
            }
        }
        if (indices.empty()) {
            archive->Close();
            return 0;
        }
        totalCount = static_cast<int>(indices.size());
    }

    auto *cbSpec = new CArchiveExtractCallbackImpl(
        archive,
        canonDestDir,
        fallbackName,
        progress,
        totalCount,
        estimatedTotalBytes
    );
    CMyComPtr<IArchiveExtractCallback> cb(cbSpec);

    HRESULT hr = S_OK;
    if (entryNames.empty()) {
        hr = archive->Extract(nullptr, static_cast<UInt32>(-1), 0, cb);
    } else {
        hr = archive->Extract(indices.data(), static_cast<UInt32>(indices.size()), 0, cb);
    }

    archive->Close();

    if (cbSpec->HadSecurityViolation()) {
        return -4;
    }
    if (cbSpec->IsCancelled()) {
        return -5;
    }
    if (hr != S_OK || (cbSpec->ErrorCount() > 0 && cbSpec->ExtractedCount() == 0)) {
        return -3;
    }
    cbSpec->EmitFinalProgress();
    return cbSpec->ExtractedCount();
}

} // namespace

// =============================================================================
// JNI Exports for org.avium.files.data.NativeArchiveBridge
// =============================================================================

extern "C" {

JNIEXPORT jboolean JNICALL
Java_org_avium_files_data_NativeArchiveBridge_isAvailable(JNIEnv *, jclass) {
    return JNI_TRUE;
}

JNIEXPORT jbyteArray JNICALL
Java_org_avium_files_data_NativeArchiveBridge_nativeZstdDecompressBuffer(
    JNIEnv *env,
    jclass,
    jbyteArray input,
    jlong maxOutputBytes
) {
    if (!input) return nullptr;
    jsize inLen = env->GetArrayLength(input);
    if (inLen <= 0) return env->NewByteArray(0);

    jbyte *inPtr = env->GetByteArrayElements(input, nullptr);
    if (!inPtr) return nullptr;

    uint64_t limit = maxOutputBytes > 0 ? static_cast<uint64_t>(maxOutputBytes) : (256ULL * 1024ULL * 1024ULL);
    std::vector<uint8_t> outData;
    bool ok = false;
    try {
        ok = ZstdDecompressBufferCore(
            reinterpret_cast<const uint8_t *>(inPtr),
            static_cast<size_t>(inLen),
            limit,
            outData
        );
    } catch (...) {
        ok = false;
    }
    env->ReleaseByteArrayElements(input, inPtr, JNI_ABORT);

    if (!ok || outData.size() > static_cast<size_t>(INT32_MAX)) {
        return nullptr;
    }

    jbyteArray result = env->NewByteArray(static_cast<jsize>(outData.size()));
    if (!result) return nullptr;
    if (!outData.empty()) {
        env->SetByteArrayRegion(result, 0, static_cast<jsize>(outData.size()),
                                reinterpret_cast<const jbyte *>(outData.data()));
    }
    return result;
}

JNIEXPORT jboolean JNICALL
Java_org_avium_files_data_NativeArchiveBridge_nativeZstdDecompressFile(
    JNIEnv *env,
    jclass,
    jstring srcPath,
    jstring dstPath
) {
    std::string src = JStringToUtf8(env, srcPath);
    std::string dst = JStringToUtf8(env, dstPath);
    if (src.empty() || dst.empty()) return JNI_FALSE;

    bool ok = false;
    try {
        ok = ZstdDecompressFileCore(src, dst, nullptr);
    } catch (...) {
        ok = false;
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_org_avium_files_data_NativeArchiveBridge_nativeZstdDecompressFileWithProgress(
    JNIEnv *env,
    jclass,
    jstring srcPath,
    jstring dstPath,
    jobject callback
) {
    std::string src = JStringToUtf8(env, srcPath);
    std::string dst = JStringToUtf8(env, dstPath);
    if (src.empty() || dst.empty()) return JNI_FALSE;

    JniProgressBridge progress(env, callback);
    bool ok = false;
    try {
        ok = ZstdDecompressFileCore(src, dst, progress.IsValid() ? &progress : nullptr);
    } catch (...) {
        ok = false;
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jobjectArray JNICALL
Java_org_avium_files_data_NativeArchiveBridge_native7zInspect(
    JNIEnv *env,
    jclass,
    jstring archivePath
) {
    std::string path = JStringToUtf8(env, archivePath);
    if (path.empty()) return nullptr;

    std::vector<std::string> lines;
    bool ok = false;
    try {
        ok = Inspect7zCore(path, lines);
    } catch (...) {
        ok = false;
    }
    if (!ok) return nullptr;

    jclass strClass = env->FindClass("java/lang/String");
    if (!strClass) return nullptr;

    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(lines.size()), strClass, nullptr);
    if (!arr) return nullptr;

    for (size_t i = 0; i < lines.size(); ++i) {
        jstring js = env->NewStringUTF(lines[i].c_str());
        if (!js) {
            env->ExceptionClear();
            return nullptr;
        }
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), js);
        env->DeleteLocalRef(js);
    }
    return arr;
}

JNIEXPORT jint JNICALL
Java_org_avium_files_data_NativeArchiveBridge_native7zExtract(
    JNIEnv *env,
    jclass,
    jstring archivePath,
    jstring destDir,
    jstring singleEntryPath
) {
    std::string path = JStringToUtf8(env, archivePath);
    std::string dest = JStringToUtf8(env, destDir);
    std::vector<std::string> entries;
    if (singleEntryPath) {
        std::string single = JStringToUtf8(env, singleEntryPath);
        if (!single.empty()) entries.push_back(std::move(single));
    }

    int res = -1;
    try {
        res = Extract7zCore(path, dest, entries, nullptr);
    } catch (...) {
        res = -3;
    }
    return static_cast<jint>(res);
}

JNIEXPORT jint JNICALL
Java_org_avium_files_data_NativeArchiveBridge_native7zExtractWithProgress(
    JNIEnv *env,
    jclass,
    jstring archivePath,
    jstring destDir,
    jstring singleEntry,
    jobject callback
) {
    std::string path = JStringToUtf8(env, archivePath);
    std::string dest = JStringToUtf8(env, destDir);
    std::vector<std::string> entries;
    if (singleEntry) {
        std::string single = JStringToUtf8(env, singleEntry);
        if (!single.empty()) entries.push_back(std::move(single));
    }

    JniProgressBridge progress(env, callback);
    int res = -1;
    try {
        res = Extract7zCore(path, dest, entries, progress.IsValid() ? &progress : nullptr);
    } catch (...) {
        res = -3;
    }
    return static_cast<jint>(res);
}

JNIEXPORT jint JNICALL
Java_org_avium_files_data_NativeArchiveBridge_native7zExtractEntriesWithProgress(
    JNIEnv *env,
    jclass,
    jstring archivePath,
    jstring destDir,
    jobjectArray entryNames,
    jobject callback
) {
    std::string path = JStringToUtf8(env, archivePath);
    std::string dest = JStringToUtf8(env, destDir);
    std::vector<std::string> entries;
    if (entryNames) {
        jsize len = env->GetArrayLength(entryNames);
        entries.reserve(static_cast<size_t>(len > 0 ? len : 0));
        for (jsize i = 0; i < len; ++i) {
            jobject elem = env->GetObjectArrayElement(entryNames, i);
            if (!elem) continue;
            std::string s = JStringToUtf8(env, static_cast<jstring>(elem));
            env->DeleteLocalRef(elem);
            if (!s.empty()) {
                entries.push_back(std::move(s));
            }
        }
    }

    JniProgressBridge progress(env, callback);
    int res = -1;
    try {
        res = Extract7zCore(path, dest, entries, progress.IsValid() ? &progress : nullptr);
    } catch (...) {
        res = -3;
    }
    return static_cast<jint>(res);
}

} // extern "C"
