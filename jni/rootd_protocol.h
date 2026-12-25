// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <cstddef>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

namespace avium::rootd {

// Wire framing constants (all multi-byte integers are little-endian).
constexpr uint32_t ROOTD_MAGIC = 0x41565244u;  // "DRVA" in LE ('A','V','R','D')
constexpr uint32_t ROOTD_VERSION = 2u;
constexpr uint32_t ROOTD_HEADER_SIZE = 16u;
constexpr uint32_t ROOTD_MAX_PAYLOAD = 16u * 1024u * 1024u;

// Frame flags.
constexpr uint16_t FLAG_ERROR = 0x0001u;
constexpr uint16_t FLAG_STREAM_CHUNK = 0x0002u;
constexpr uint16_t FLAG_FINAL = 0x0004u;

// Opcodes.
constexpr uint16_t OP_HELLO = 0x0001u;
constexpr uint16_t OP_PING = 0x0002u;
constexpr uint16_t OP_SHUTDOWN = 0x0003u;
constexpr uint16_t OP_CANCEL = 0x0004u;

constexpr uint16_t OP_LIST_DIR = 0x0010u;
constexpr uint16_t OP_STAT = 0x0011u;
constexpr uint16_t OP_READ_FILE = 0x0012u;
constexpr uint16_t OP_COPY_FILE = 0x0013u;
constexpr uint16_t OP_FILE_OP = 0x0014u;
constexpr uint16_t OP_WRITE_FILE = 0x0015u;
constexpr uint16_t OP_CHOWN = 0x0016u;
constexpr uint16_t OP_SYMLINK = 0x0017u;

constexpr uint16_t OP_LIST_PARTITIONS = 0x0020u;
constexpr uint16_t OP_LIST_DSU = 0x0021u;
constexpr uint16_t OP_PROBE_SUPER = 0x0022u;
constexpr uint16_t OP_UNSPARSE_IMAGE = 0x0023u;
constexpr uint16_t OP_ATTACH_LOOP = 0x0024u;
constexpr uint16_t OP_DETACH_LOOP = 0x0025u;
constexpr uint16_t OP_LIST_MOUNTS = 0x0026u;

constexpr uint16_t OP_EXEC = 0x0030u;

// OP_FILE_OP sub-opcodes.
constexpr uint8_t FILE_OP_MKDIR_P = 1u;
constexpr uint8_t FILE_OP_DELETE_RECURSIVE = 2u;
constexpr uint8_t FILE_OP_RENAME = 3u;
constexpr uint8_t FILE_OP_CHMOD = 4u;
constexpr uint8_t FILE_OP_CHMOD_RECURSIVE = 5u;
constexpr uint8_t FILE_OP_SET_SELINUX = 6u;

struct FrameHeader {
    uint32_t magic = ROOTD_MAGIC;
    uint32_t req_id = 0;
    uint16_t opcode = 0;
    uint16_t flags = 0;
    uint32_t payload_len = 0;
};

inline void encode_u16_le(uint8_t* out, uint16_t v) {
    out[0] = static_cast<uint8_t>(v & 0xFFu);
    out[1] = static_cast<uint8_t>((v >> 8) & 0xFFu);
}

inline void encode_u32_le(uint8_t* out, uint32_t v) {
    out[0] = static_cast<uint8_t>(v & 0xFFu);
    out[1] = static_cast<uint8_t>((v >> 8) & 0xFFu);
    out[2] = static_cast<uint8_t>((v >> 16) & 0xFFu);
    out[3] = static_cast<uint8_t>((v >> 24) & 0xFFu);
}

inline void encode_u64_le(uint8_t* out, uint64_t v) {
    out[0] = static_cast<uint8_t>(v & 0xFFu);
    out[1] = static_cast<uint8_t>((v >> 8) & 0xFFu);
    out[2] = static_cast<uint8_t>((v >> 16) & 0xFFu);
    out[3] = static_cast<uint8_t>((v >> 24) & 0xFFu);
    out[4] = static_cast<uint8_t>((v >> 32) & 0xFFu);
    out[5] = static_cast<uint8_t>((v >> 40) & 0xFFu);
    out[6] = static_cast<uint8_t>((v >> 48) & 0xFFu);
    out[7] = static_cast<uint8_t>((v >> 56) & 0xFFu);
}

inline uint16_t decode_u16_le(const uint8_t* in) {
    return static_cast<uint16_t>(in[0]) |
           (static_cast<uint16_t>(in[1]) << 8);
}

inline uint32_t decode_u32_le(const uint8_t* in) {
    return static_cast<uint32_t>(in[0]) |
           (static_cast<uint32_t>(in[1]) << 8) |
           (static_cast<uint32_t>(in[2]) << 16) |
           (static_cast<uint32_t>(in[3]) << 24);
}

inline uint64_t decode_u64_le(const uint8_t* in) {
    return static_cast<uint64_t>(in[0]) |
           (static_cast<uint64_t>(in[1]) << 8) |
           (static_cast<uint64_t>(in[2]) << 16) |
           (static_cast<uint64_t>(in[3]) << 24) |
           (static_cast<uint64_t>(in[4]) << 32) |
           (static_cast<uint64_t>(in[5]) << 40) |
           (static_cast<uint64_t>(in[6]) << 48) |
           (static_cast<uint64_t>(in[7]) << 56);
}

inline void encode_frame_header(const FrameHeader& hdr, uint8_t out[ROOTD_HEADER_SIZE]) {
    encode_u32_le(out + 0, hdr.magic);
    encode_u32_le(out + 4, hdr.req_id);
    encode_u16_le(out + 8, hdr.opcode);
    encode_u16_le(out + 10, hdr.flags);
    encode_u32_le(out + 12, hdr.payload_len);
}

inline void decode_frame_header(const uint8_t in[ROOTD_HEADER_SIZE], FrameHeader& hdr) {
    hdr.magic = decode_u32_le(in + 0);
    hdr.req_id = decode_u32_le(in + 4);
    hdr.opcode = decode_u16_le(in + 8);
    hdr.flags = decode_u16_le(in + 10);
    hdr.payload_len = decode_u32_le(in + 12);
}

class BinWriter {
public:
    BinWriter() = default;
    explicit BinWriter(size_t reserve_bytes) { buf_.reserve(reserve_bytes); }

    void write_u8(uint8_t v) { buf_.push_back(v); }

    void write_u16(uint16_t v) {
        uint8_t tmp[2];
        encode_u16_le(tmp, v);
        buf_.insert(buf_.end(), tmp, tmp + 2);
    }

    void write_u32(uint32_t v) {
        uint8_t tmp[4];
        encode_u32_le(tmp, v);
        buf_.insert(buf_.end(), tmp, tmp + 4);
    }

    void write_i32(int32_t v) { write_u32(static_cast<uint32_t>(v)); }

    void write_u64(uint64_t v) {
        uint8_t tmp[8];
        encode_u64_le(tmp, v);
        buf_.insert(buf_.end(), tmp, tmp + 8);
    }

    void write_i64(int64_t v) { write_u64(static_cast<uint64_t>(v)); }

    void write_str(const std::string& s) {
        write_u32(static_cast<uint32_t>(s.size()));
        if (!s.empty()) {
            const auto* p = reinterpret_cast<const uint8_t*>(s.data());
            buf_.insert(buf_.end(), p, p + s.size());
        }
    }

    void write_bytes(const uint8_t* data, size_t len) {
        write_u32(static_cast<uint32_t>(len));
        if (len > 0 && data != nullptr) {
            buf_.insert(buf_.end(), data, data + len);
        }
    }

    void write_bytes(const std::vector<uint8_t>& v) {
        write_bytes(v.data(), v.size());
    }

    const std::vector<uint8_t>& bytes() const { return buf_; }
    std::vector<uint8_t> take() { return std::move(buf_); }
    size_t size() const { return buf_.size(); }

private:
    std::vector<uint8_t> buf_;
};

class BinReader {
public:
    BinReader(const uint8_t* data, size_t size) : data_(data), size_(size) {}
    explicit BinReader(const std::vector<uint8_t>& buf)
        : data_(buf.data()), size_(buf.size()) {}

    size_t remaining() const { return size_ - pos_; }
    bool eof() const { return pos_ == size_; }

    bool read_u8(uint8_t& out) {
        if (remaining() < 1) return false;
        out = data_[pos_++];
        return true;
    }

    bool read_u16(uint16_t& out) {
        if (remaining() < 2) return false;
        out = decode_u16_le(data_ + pos_);
        pos_ += 2;
        return true;
    }

    bool read_u32(uint32_t& out) {
        if (remaining() < 4) return false;
        out = decode_u32_le(data_ + pos_);
        pos_ += 4;
        return true;
    }

    bool read_i32(int32_t& out) {
        uint32_t u = 0;
        if (!read_u32(u)) return false;
        out = static_cast<int32_t>(u);
        return true;
    }

    bool read_u64(uint64_t& out) {
        if (remaining() < 8) return false;
        out = decode_u64_le(data_ + pos_);
        pos_ += 8;
        return true;
    }

    bool read_i64(int64_t& out) {
        uint64_t u = 0;
        if (!read_u64(u)) return false;
        out = static_cast<int64_t>(u);
        return true;
    }

    bool read_str(std::string& out) {
        uint32_t len = 0;
        if (!read_u32(len)) return false;
        if (len > remaining()) return false;
        out.assign(reinterpret_cast<const char*>(data_ + pos_), len);
        pos_ += len;
        return true;
    }

    bool read_bytes(std::vector<uint8_t>& out) {
        uint32_t len = 0;
        if (!read_u32(len)) return false;
        if (len > remaining()) return false;
        out.assign(data_ + pos_, data_ + pos_ + len);
        pos_ += len;
        return true;
    }

private:
    const uint8_t* data_ = nullptr;
    size_t size_ = 0;
    size_t pos_ = 0;
};

inline std::vector<uint8_t> make_error_payload(int32_t errno_val, const std::string& msg) {
    BinWriter w(8 + msg.size());
    w.write_i32(errno_val);
    w.write_str(msg);
    return w.take();
}

}  // namespace avium::rootd
