#pragma once

// 仅在 spatializer_zn.cpp 的匿名命名空间内引入。页大小兼容 4K/16K。
const uintptr_t kPageSize = static_cast<uintptr_t>(getpagesize());
constexpr uintptr_t kPointerSize = sizeof(uintptr_t);  // AArch64 虚表槽宽度
static_assert(kPointerSize == 8);

// 使用实际映射而不是仅依赖 PF_W：重定位后的 GNU RELRO 已被 linker 设为只读。
struct Mapping {
    uintptr_t begin, end;
    bool writable;
};

// 仅收集当前可读的非代码区，排除保留地址、保护页和映射空洞。
std::vector<Mapping> DataMappings() {
    std::vector<Mapping> ranges;
    FILE* maps = fopen("/proc/self/maps", "re");
    if (!maps) {
        LOGW("event=maps_error errno=%d", errno);
        return ranges;
    }
    char line[1024], flags[5];
    uintptr_t begin, end;
    while (fgets(line, sizeof(line), maps)) {
        if (sscanf(line, "%" SCNxPTR "-%" SCNxPTR " %4s", &begin, &end, flags) == 3 &&
            flags[0] == 'r' && flags[2] != 'x') {
            ranges.push_back({begin, end, flags[1] == 'w'});
        }
    }
    fclose(maps);
    return ranges;
}

struct VtablePatch {
    const char* path;
    uintptr_t owner;        // 用于确认目标库归属的代码地址（始终为目标库原函数）
    uintptr_t match;        // 虚表槽位当前期望匹配的指针
    uintptr_t replacement;  // 要写入的新指针
    void** original;
    size_t count = 0;
};

// 先发布原函数，再原子替换仍指向匹配值的槽；绝不修改虚函数的 PAC/BTI 入口。
void ReplaceSlot(uintptr_t* slot, VtablePatch& patch, bool writable) {
    void* page = reinterpret_cast<void*>(reinterpret_cast<uintptr_t>(slot) & ~(kPageSize - 1));
    if (!writable && mprotect(page, kPageSize, PROT_READ | PROT_WRITE) != 0) {
        LOGW("event=vtable_write_denied page=%p errno=%d", page, errno);
        return;
    }
    if (!patch.count) *patch.original = reinterpret_cast<void*>(patch.match);
    uintptr_t expected = patch.match;
    if (__atomic_compare_exchange_n(slot, &expected, patch.replacement, false,
                                    __ATOMIC_RELEASE, __ATOMIC_RELAXED)) ++patch.count;
    if (!writable && mprotect(page, kPageSize, PROT_READ) != 0)
        LOGW("event=relro_restore_failed page=%p errno=%d", page, errno);
}

// 只扫描 PT_LOAD 与有效映射的交集；末尾不足一个完整指针不读。
void ScanSegment(uintptr_t start, uintptr_t end, VtablePatch& patch) {
    for (const auto& map : DataMappings()) {
        uintptr_t pos = (std::max(start, map.begin) + kPointerSize - 1) & ~(kPointerSize - 1);
        const uintptr_t limit = std::min(end, map.end);
        for (; pos < limit && limit - pos >= kPointerSize; pos += kPointerSize) {
            auto* slot = reinterpret_cast<uintptr_t*>(pos);
            if (__atomic_load_n(slot, __ATOMIC_RELAXED) == patch.match)
                ReplaceSlot(slot, patch, map.writable);
        }
    }
}

// 以库名后缀和目标库原代码地址共同区分同名库的不同 linker namespace。
int VisitLibrary(dl_phdr_info* info, size_t, void* data) {
    auto& patch = *static_cast<VtablePatch*>(data);
    if (!info->dlpi_name || !strstr(info->dlpi_name, patch.path)) return 0;
    bool owns = false;
    for (size_t i = 0; i < info->dlpi_phnum; ++i) {
        const auto& ph = info->dlpi_phdr[i];
        const uintptr_t start = info->dlpi_addr + ph.p_vaddr;
        if (ph.p_type == PT_LOAD && (ph.p_flags & PF_X) && patch.owner >= start &&
            patch.owner - start < ph.p_memsz) owns = true;
    }
    if (!owns) return 0;
    for (size_t i = 0; i < info->dlpi_phnum; ++i) {
        const auto& ph = info->dlpi_phdr[i];
        if (ph.p_type != PT_LOAD || (ph.p_flags & PF_X) || !(ph.p_flags & PF_R)) continue;
        const uintptr_t start = info->dlpi_addr + ph.p_vaddr;
        ScanSegment(start, start + ph.p_memsz, patch);
    }
    return 1;
}

// 扫描目标库全部可读且非执行的 PT_LOAD 段与实际映射交集，替换匹配的虚表函数指针槽位。
// 返回成功替换的槽数；未命中时不尝试 inline。
size_t HookVtable(const char* lib_path, void* target_fn, void* replacement, void** orig_out) {
    if (!target_fn) return 0;
    const char* slash = strrchr(lib_path, '/');
    void* ignored = nullptr;
    VtablePatch patch{slash ? slash + 1 : lib_path,
                      reinterpret_cast<uintptr_t>(target_fn),
                      reinterpret_cast<uintptr_t>(target_fn),
                      reinterpret_cast<uintptr_t>(replacement),
                      orig_out ? orig_out : &ignored};
    dl_iterate_phdr(VisitLibrary, &patch);
    return patch.count;
}

// 对称回滚已替换的虚表槽位：保持 owner 为目标库原函数地址，将 replacement 还原为 target_fn。
size_t UnhookVtable(const char* lib_path, void* target_fn, void* replacement) {
    if (!target_fn || !replacement) return 0;
    const char* slash = strrchr(lib_path, '/');
    void* ignored = nullptr;
    VtablePatch patch{slash ? slash + 1 : lib_path,
                      reinterpret_cast<uintptr_t>(target_fn),
                      reinterpret_cast<uintptr_t>(replacement),
                      reinterpret_cast<uintptr_t>(target_fn),
                      &ignored};
    dl_iterate_phdr(VisitLibrary, &patch);
    return patch.count;
}

// ARM64 入口及跳板编码；近页留出 8 MiB 余量，确保双向 B imm26 都在范围内。
constexpr uint32_t kPaciasp = 0xd503233f, kBtiC = 0xd503245f, kBtiJc = 0xd50324df;
constexpr uint32_t kLoadX17 = 0x58000051, kBranchX17 = 0xd61f0220;
constexpr uintptr_t kReach = 120U << 20;
constexpr int kProtectedRx = PROT_READ | PROT_EXEC | 0x10;  // Linux arm64 PROT_BTI
struct alignas(32) Stub {
    uint32_t load, branch;
    uintptr_t destination;
    uint32_t original[4];
};
static_assert(sizeof(Stub) == 32);

// mmap 仅提供 hint，绝不覆盖已有映射；实际返回地址也必须在可达范围。
Stub* NearPage(uintptr_t target) {
    const uintptr_t base = target & ~(kPageSize - 1);
    for (uintptr_t step = kPageSize; step < kReach; step *= 2) {
        for (uintptr_t hint : {base + step, base - step}) {
            void* page = mmap(reinterpret_cast<void*>(hint), kPageSize, PROT_READ | PROT_WRITE,
                              MAP_ANONYMOUS | MAP_PRIVATE, -1, 0);
            if (page == MAP_FAILED) continue;
            const uintptr_t addr = reinterpret_cast<uintptr_t>(page);
            if (std::max(addr, target) - std::min(addr, target) <= kReach)
                return static_cast<Stub*>(page);
            munmap(page, kPageSize);
        }
    }
    LOGW("event=near_page_missing target=%p", reinterpret_cast<void*>(target));
    return nullptr;
}

// B 的偏移相对当前指令，以四字节为单位，负偏移取低 26 位。
uint32_t DirectBranch(const void* from, const void* to) {
    const uintptr_t delta = reinterpret_cast<uintptr_t>(to) - reinterpret_cast<uintptr_t>(from);
    return 0x14000000U | static_cast<uint32_t>((delta >> 2) & 0x03ffffffU);
}

// 只允许实机 SUB SP,SP,#imm 及普通栈存储；拒绝 literal load、ADR、分支等。
bool Relocatable(uint32_t op) {
    return (op & 0xff8003ffU) == 0xd10003ffU ||  // SUB SP, SP
           (op & 0xfe4003e0U) == 0xa80003e0U ||  // STP Xt, Xt2, [SP,...]
           (op & 0xffc003e0U) == 0xf90003e0U;    // STR Xt, [SP,#imm]
}

// 兼容内核支持/不支持 PROT_BTI 的场景，优先开启 PROT_BTI 保护。
int ProtectExec(void* page, size_t size, int extra_flags) {
    int rc = mprotect(page, size, kProtectedRx | extra_flags);
    if (rc != 0 && errno == EINVAL) {
        rc = mprotect(page, size, PROT_READ | PROT_EXEC | extra_flags);
    }
    return rc;
}

// 原函数跳板以原 landing pad 起始，只执行一次 PAC；回到 +8 必须直跳。
bool PrepareStub(Stub* stub, uint32_t* code, void* replacement) {
    stub->load = kLoadX17;
    stub->branch = kBranchX17;
    stub->destination = reinterpret_cast<uintptr_t>(replacement);
    stub->original[0] = code[0];
    stub->original[1] = code[1];
    stub->original[2] = DirectBranch(&stub->original[2], code + 2);
    __builtin___clear_cache(reinterpret_cast<char*>(stub), reinterpret_cast<char*>(stub + 1));
    if (ProtectExec(stub, kPageSize, 0) == 0) return true;
    LOGW("event=stub_rx_failed errno=%d", errno);
    return false;
}

// 仅在 dlopen 返回服务前（allow_unaligned=true）允许 4 字节对齐入口双写；
// 晚注入/运行期（allow_unaligned=false）仅允许 8 字节单次原子写入，防止并发 PAC 窗口。
bool BtiSafeInlineHook(void* target, void* replacement, void** orig_out, bool allow_unaligned) {
    if (!target) return false;
    auto* code = static_cast<uint32_t*>(target);
    const uintptr_t addr = reinterpret_cast<uintptr_t>(target);
    if ((addr & 3U) != 0) {
        LOGW("event=unaligned_entry target=%p", target);
        return false;
    }
    if ((addr & 7U) != 0 && !allow_unaligned) {
        LOGW("event=skip_unaligned_live_entry target=%p", target);
        return false;
    }
    if ((code[0] != kPaciasp && code[0] != kBtiC && code[0] != kBtiJc) || !Relocatable(code[1])) {
        LOGW("event=unsafe_entry target=%p insn0=%08x insn1=%08x", target, code[0], code[1]);
        return false;
    }
    Stub* stub = NearPage(addr);
    if (!stub) return false;
    if (!PrepareStub(stub, code, replacement)) {
        munmap(stub, kPageSize);
        return false;
    }
    // 兼容函数入口前两条指令恰好跨越页边界的情况。
    const uintptr_t first_page = addr & ~(kPageSize - 1);
    const uintptr_t last_page = (addr + 7U) & ~(kPageSize - 1);
    const size_t patch_len = (last_page - first_page) + kPageSize;
    void* page = reinterpret_cast<void*>(first_page);
    if (ProtectExec(page, patch_len, PROT_WRITE) != 0) {
        LOGW("event=entry_write_failed target=%p errno=%d", target, errno);
        munmap(stub, kPageSize);
        return false;
    }
    *orig_out = stub->original;
    const uint32_t branch_insn = DirectBranch(code + 1, stub);
    if ((addr & 7U) == 0) {
        const uint64_t pair = kBtiJc | (static_cast<uint64_t>(branch_insn) << 32);
        __atomic_store_n(static_cast<uint64_t*>(target), pair, __ATOMIC_RELEASE);
    } else {
        // 4 字节对齐入口仅在 dlopen 同步初始化阶段无并发调用者时写入。
        __atomic_store_n(&code[1], branch_insn, __ATOMIC_RELEASE);
        __atomic_store_n(&code[0], kBtiJc, __ATOMIC_RELEASE);
    }
    __builtin___clear_cache(static_cast<char*>(target), reinterpret_cast<char*>(code + 2));
    if (ProtectExec(page, patch_len, 0) != 0)
        LOGW("event=entry_restore_failed target=%p errno=%d", target, errno);
    return true;
}

// 记录每个符号而不是只报告模块加载，便于区分部分失败。
template <typename Fn>
bool InstallInline(const char* name, void* target, Fn replacement, Fn* original, bool allow_unaligned) {
    const bool ok = BtiSafeInlineHook(target, reinterpret_cast<void*>(replacement),
                                      reinterpret_cast<void**>(original), allow_unaligned);
    LOGW("event=hook method=bti_inline name=%s ok=%d target=%p", name, ok, target);
    return ok;
}
