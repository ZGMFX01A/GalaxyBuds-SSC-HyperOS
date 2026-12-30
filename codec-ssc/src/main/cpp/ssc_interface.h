#pragma once

#include "ssc_frame.h"
#include "ssc_packet.h"

namespace ssc {

using port::EncoderInterface;
using port::PeerParams;

using Create = void* (*)(int32_t, int32_t, int32_t, int32_t*);
using Destroy = void (*)(void*);

struct Dependencies {
    Create create;
    Destroy destroy;
    Encode encode;
    Allocate allocate;
};

// Bind a single serialized software-source session. The caller owns codec
// registration, library loading and the system timer.
const EncoderInterface* bind(const Dependencies& dependencies);
// Bitrate mode from developer options: 0 adaptive, 1/2/3 fixed high/medium/low (see BitrateLadder).
void set_quality_mode(uint32_t mode);
uint32_t get_quality_mode();

// 编码线程写入，JNI 只读取快照，不接触编码器或 Dolby 实例。
struct EncoderStats {
    int64_t active, rate, bitrate, mtu, edr, three_mbps, frames, packets, dolby;
};
EncoderStats encoder_stats();

}  // namespace ssc
