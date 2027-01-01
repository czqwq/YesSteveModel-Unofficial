#pragma once

// Adapted from YesSteveModel-Native-dev 6d67a180, modules/core/src/device_quality.{h,cc}.
// This standalone JNI bridge has neither Abseil nor cpu_features. Represent probe failures with
// nullopt and check XCR0 before accepting the wide SIMD sets from modules/core/src/cpu.cc:17-34.
#include <cstdint>
#include <optional>
#include <utility>
#include <algorithm>
#include <charconv>
#include <cstddef>
#include <cstring>
#include <fstream>
#include <limits>
#include <map>
#include <set>
#include <string>
#include <string_view>
#include <vector>

#if defined(_WIN32)
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#elif defined(__linux__)
#include <unistd.h>
#elif defined(__APPLE__)
#include <sys/sysctl.h>
#endif

#if defined(_M_X64) || defined(__x86_64__)
#if defined(_MSC_VER)
#include <intrin.h>
#else
#include <cpuid.h>
#endif
#endif

namespace ysmu::device {
namespace {
constexpr uint64_t kGiB = uint64_t{1} << 30;

enum class DeviceQuality : int32_t { kUnknown = 0, kLow = 1, kHigh = 2 };
enum class DevicePlatform : uint8_t { kUnknown, kDesktop, kWindows7, kAndroid };
enum class DeviceArchitecture : uint8_t { kUnknown, kX86, kArm };

struct DeviceFacts {
    DevicePlatform platform = DevicePlatform::kUnknown;
    DeviceArchitecture architecture = DeviceArchitecture::kUnknown;
    std::optional<uint64_t> physical_memory_bytes;
    std::optional<uint32_t> physical_cores;
    std::optional<bool> x86_wide_simd;
};

#if defined(_M_X64) || defined(__x86_64__)
struct Registers {
    uint32_t eax, ebx, ecx, edx;
};

Registers Cpuid(uint32_t leaf) {
#if defined(_MSC_VER)
    int values[4]{};
    __cpuidex(values, static_cast<int>(leaf), 0);
    return {static_cast<uint32_t>(values[0]), static_cast<uint32_t>(values[1]),
            static_cast<uint32_t>(values[2]), static_cast<uint32_t>(values[3])};
#else
    Registers result{};
    __cpuid_count(leaf, 0, result.eax, result.ebx, result.ecx, result.edx);
    return result;
#endif
}

bool HasWideSimd() {
    const auto vendor = Cpuid(0);
    if (vendor.eax < 7) return false;
    const auto features = Cpuid(1).ecx;
    constexpr uint32_t os_avx = (1u << 27) | (1u << 28);  // OSXSAVE, AVX
    if ((features & os_avx) != os_avx) return false;
#if defined(_MSC_VER)
    const auto xcr = _xgetbv(0);
#else
    uint32_t xcr, high;
    __asm__ volatile ("xgetbv" : "=a"(xcr), "=d"(high) : "c"(0));
#endif
    if ((xcr & 0x6) != 0x6) return false;  // XMM and YMM state
    const auto extended = Cpuid(7).ebx;
    if ((features & (1u << 12)) && (extended & (1u << 5))) return true;  // FMA3, AVX2
    const bool intel = vendor.ebx == 0x756e6547 && vendor.edx == 0x49656e69 && vendor.ecx == 0x6c65746e;
    constexpr uint32_t avx512 = (1u << 16) | (1u << 30) | (1u << 31);  // F, BW, VL
    return !intel && (xcr & 0xe0) == 0xe0 && (extended & avx512) == avx512;
}
#endif

#if defined(_WIN32)
std::optional<DevicePlatform> QueryWindowsPlatform() {
    // Resolve the real version without the host executable's manifest policy.
    const auto ntdll = GetModuleHandleW(L"ntdll.dll");
    using QueryVersion = LONG(WINAPI*)(OSVERSIONINFOW*);
    const auto query = ntdll == nullptr ? nullptr : reinterpret_cast<QueryVersion>(
        GetProcAddress(ntdll, "RtlGetVersion"));
    OSVERSIONINFOW version{};
    version.dwOSVersionInfoSize = sizeof(version);
    if (query == nullptr || query(&version) != 0 ||
        version.dwPlatformId != VER_PLATFORM_WIN32_NT ||
        version.dwMajorVersion < 6 ||
        (version.dwMajorVersion == 6 && version.dwMinorVersion < 1)) {
        return std::nullopt;
    }
    return version.dwMajorVersion == 6 && version.dwMinorVersion == 1
        ? DevicePlatform::kWindows7 : DevicePlatform::kDesktop;
}

std::optional<uint32_t> QueryPhysicalCores() {
    DWORD length = 0;
    if (GetLogicalProcessorInformationEx(RelationProcessorCore, nullptr, &length) ||
        GetLastError() != ERROR_INSUFFICIENT_BUFFER || length == 0) {
        return std::nullopt;
    }
    std::vector<std::byte> bytes(length);
    if (!GetLogicalProcessorInformationEx(RelationProcessorCore,
            reinterpret_cast<PSYSTEM_LOGICAL_PROCESSOR_INFORMATION_EX>(bytes.data()),
            &length) || length == 0 || length > bytes.size()) {
        return std::nullopt;
    }
    size_t offset = 0;
    uint32_t cores = 0;
    std::map<WORD, KAFFINITY> seen;
    constexpr auto kGroupsOffset = offsetof(SYSTEM_LOGICAL_PROCESSOR_INFORMATION_EX,
                                           Processor.GroupMask);
    while (offset < length) {
        if (length - offset < kGroupsOffset) return std::nullopt;
        // Copy the fixed prefix before accessing any variable-length arrays.
        SYSTEM_LOGICAL_PROCESSOR_INFORMATION_EX record{};
        std::memcpy(&record, bytes.data() + offset, kGroupsOffset);
        if (record.Relationship != RelationProcessorCore ||
            record.Size > length - offset || record.Size < kGroupsOffset ||
            record.Processor.GroupCount == 0 ||
            record.Processor.GroupCount >
                (record.Size - kGroupsOffset) / sizeof(GROUP_AFFINITY)) {
            return std::nullopt;
        }
        for (size_t group = 0; group < record.Processor.GroupCount; ++group) {
            GROUP_AFFINITY affinity{};
            std::memcpy(&affinity, bytes.data() + offset + kGroupsOffset +
                        group * sizeof(affinity), sizeof(affinity));
            if (affinity.Mask == 0 || (seen[affinity.Group] & affinity.Mask) != 0) {
                return std::nullopt;
            }
            seen[affinity.Group] |= affinity.Mask;
        }
        ++cores;
        offset += record.Size;
    }
    if (cores == 0) return std::nullopt;
    return cores;
}
#elif defined(__linux__)
std::optional<std::string> ReadText(const std::string& path) {
    std::ifstream input(path);
    std::string text;
    if (!std::getline(input, text)) return std::nullopt;
    return text;
}

std::optional<uint32_t> ParseNumber(std::string_view text) {
    uint32_t value = 0;
    auto [end, error] = std::from_chars(text.data(), text.data() + text.size(), value);
    if (error != std::errc{} || end != text.data() + text.size()) return std::nullopt;
    return value;
}

std::optional<std::set<uint32_t>> ReadCpuList(const std::string& path) {
    auto text = ReadText(path);
    if (!text) return std::nullopt;
    std::string_view rest = *text;
    std::set<uint32_t> cpus;
    while (!rest.empty()) {
        const auto comma = rest.find(',');
        const auto item = rest.substr(0, comma);
        const auto dash = item.find('-');
        const auto first = ParseNumber(item.substr(0, dash));
        const auto last = dash == std::string_view::npos ? first : ParseNumber(item.substr(dash + 1));
        // Bound malformed ranges before expansion; supported systems are far smaller.
        if (!first || !last || *last < *first || *last >= 1'048'576) return std::nullopt;
        for (auto cpu = *first; cpu <= *last; ++cpu) {
            if (!cpus.insert(cpu).second) return std::nullopt;
        }
        if (comma == std::string_view::npos) break;
        rest.remove_prefix(comma + 1);
        if (rest.empty()) return std::nullopt;
    }
    if (cpus.empty()) return std::nullopt;
    return cpus;
}

std::optional<uint32_t> QueryPhysicalCores() {
    const auto present = ReadCpuList("/sys/devices/system/cpu/present");
    if (!present) return std::nullopt;
    std::map<uint32_t, std::set<uint32_t>> groups;
    std::map<std::pair<uint32_t, uint32_t>, uint32_t> identities;
    for (const auto cpu : *present) {
        const auto base = "/sys/devices/system/cpu/cpu" + std::to_string(cpu) + "/topology/";
        const auto siblings = ReadCpuList(base + "thread_siblings_list");
        const auto package_text = ReadText(base + "physical_package_id");
        const auto core_text = ReadText(base + "core_id");
        if (!siblings || !siblings->contains(cpu) || !package_text || !core_text ||
            !std::includes(present->begin(), present->end(), siblings->begin(), siblings->end())) {
            return std::nullopt;
        }
        const auto package = ParseNumber(*package_text);
        const auto core = ParseNumber(*core_text);
        if (!package || !core) return std::nullopt;
        const auto leader = *siblings->begin();
        const auto [group, inserted] = groups.emplace(leader, *siblings);
        const auto [identity, new_identity] = identities.emplace(std::pair(*package, *core), leader);
        if ((!inserted && group->second != *siblings) ||
            (!new_identity && identity->second != leader)) return std::nullopt;
    }
    // Every sibling must report the same partition, including offline present CPUs.
    size_t members = 0;
    for (const auto& [leader, siblings] : groups) members += siblings.size();
    if (members != present->size() || identities.size() != groups.size()) return std::nullopt;
    return static_cast<uint32_t>(groups.size());
}
#elif defined(__APPLE__)
template <typename T>
std::optional<T> ReadSysctl(const char* name) {
    T value{};
    size_t size = sizeof(value);
    if (sysctlbyname(name, &value, &size, nullptr, 0) != 0 ||
        size != sizeof(value) || value <= 0) return std::nullopt;
    return value;
}
#endif

constexpr DeviceQuality ClassifyDevice(const DeviceFacts& facts, int64_t max_heap_bytes) {
    if (max_heap_bytes <= 0) return DeviceQuality::kUnknown;
    if (facts.platform == DevicePlatform::kAndroid ||
        facts.platform == DevicePlatform::kWindows7 ||
        static_cast<uint64_t>(max_heap_bytes) <= 4 * kGiB) return DeviceQuality::kLow;
    if (facts.platform != DevicePlatform::kDesktop ||
        (facts.architecture != DeviceArchitecture::kX86 &&
         facts.architecture != DeviceArchitecture::kArm) ||
        !facts.physical_memory_bytes || *facts.physical_memory_bytes == 0 ||
        !facts.physical_cores || *facts.physical_cores == 0) return DeviceQuality::kUnknown;
    if (*facts.physical_memory_bytes <= 8 * kGiB) return DeviceQuality::kLow;
    if (facts.architecture == DeviceArchitecture::kX86) {
        if (!facts.x86_wide_simd) return DeviceQuality::kUnknown;
        if (!*facts.x86_wide_simd || *facts.physical_cores < 6) return DeviceQuality::kLow;
    }
    return DeviceQuality::kHigh;
}

std::optional<DeviceFacts> QueryDeviceFacts() {
    DeviceFacts facts;
#if defined(__ANDROID__)
    facts.platform = DevicePlatform::kAndroid;
    return facts;
#elif defined(_WIN32)
    auto platform = QueryWindowsPlatform();
    if (!platform) return std::nullopt;
    facts.platform = *platform;
    if (facts.platform == DevicePlatform::kWindows7) return facts;
    MEMORYSTATUSEX memory{};
    memory.dwLength = sizeof(memory);
    if (!GlobalMemoryStatusEx(&memory) || memory.ullTotalPhys == 0) return std::nullopt;
    facts.physical_memory_bytes = memory.ullTotalPhys;
    auto cores = QueryPhysicalCores();
    if (!cores) return std::nullopt;
    facts.physical_cores = *cores;
#elif defined(__linux__)
    facts.platform = DevicePlatform::kDesktop;
    const auto pages = sysconf(_SC_PHYS_PAGES);
    const auto page_size = sysconf(_SC_PAGESIZE);
    if (pages <= 0 || page_size <= 0 || static_cast<uint64_t>(pages) >
        (std::numeric_limits<uint64_t>::max)() / static_cast<uint64_t>(page_size)) return std::nullopt;
    facts.physical_memory_bytes = static_cast<uint64_t>(pages) * static_cast<uint64_t>(page_size);
    auto cores = QueryPhysicalCores();
    if (!cores) return std::nullopt;
    facts.physical_cores = *cores;
#elif defined(__APPLE__)
    facts.platform = DevicePlatform::kDesktop;
    auto memory = ReadSysctl<uint64_t>("hw.memsize");
    auto cores = ReadSysctl<int32_t>("hw.physicalcpu_max");
    auto logical = ReadSysctl<int32_t>("hw.logicalcpu_max");
    if (!memory || !cores || !logical || *logical < *cores) return std::nullopt;
    facts.physical_memory_bytes = *memory;
    facts.physical_cores = static_cast<uint32_t>(*cores);
#else
    return std::nullopt;
#endif
#if defined(_M_X64) || defined(__x86_64__)
    facts.architecture = DeviceArchitecture::kX86;
    facts.x86_wide_simd = HasWideSimd();
#elif defined(_M_ARM64) || defined(__aarch64__)
    facts.architecture = DeviceArchitecture::kArm;
#endif
    return facts;
}

DeviceQuality QueryDeviceQuality(int64_t max_heap_bytes) {
    if (max_heap_bytes <= 0) return DeviceQuality::kUnknown;
    if (static_cast<uint64_t>(max_heap_bytes) <= 4 * kGiB) return DeviceQuality::kLow;
    const auto facts = QueryDeviceFacts();
    return facts ? ClassifyDevice(*facts, max_heap_bytes) : DeviceQuality::kUnknown;
}

// Compile the same boundary cases as modules/test/src/device_quality_test.cc:22-100 on every target.
constexpr DeviceFacts high{DevicePlatform::kDesktop, DeviceArchitecture::kX86, 8 * kGiB + 1, 6, true};
static_assert(ClassifyDevice(high, 0) == DeviceQuality::kUnknown);
static_assert(ClassifyDevice(high, 4 * kGiB) == DeviceQuality::kLow);
static_assert(ClassifyDevice(high, 4 * kGiB + 1) == DeviceQuality::kHigh);
static_assert(ClassifyDevice({DevicePlatform::kAndroid}, 8 * kGiB) == DeviceQuality::kLow);
static_assert(ClassifyDevice({DevicePlatform::kWindows7}, 8 * kGiB) == DeviceQuality::kLow);
static_assert(ClassifyDevice({DevicePlatform::kDesktop, DeviceArchitecture::kArm, 8 * kGiB, 2},
                             8 * kGiB) == DeviceQuality::kLow);
static_assert(ClassifyDevice({DevicePlatform::kDesktop, DeviceArchitecture::kArm, 16 * kGiB, 2},
                             8 * kGiB) == DeviceQuality::kHigh);
static_assert(ClassifyDevice({DevicePlatform::kDesktop, DeviceArchitecture::kArm, 16 * kGiB, 0},
                             8 * kGiB) == DeviceQuality::kUnknown);
static_assert(ClassifyDevice({DevicePlatform::kDesktop, DeviceArchitecture::kX86, 16 * kGiB, 5, true},
                             8 * kGiB) == DeviceQuality::kLow);
static_assert(ClassifyDevice({DevicePlatform::kDesktop, DeviceArchitecture::kX86, 16 * kGiB, 6, false},
                             8 * kGiB) == DeviceQuality::kLow);
static_assert(ClassifyDevice({DevicePlatform::kDesktop, DeviceArchitecture::kX86, 16 * kGiB, 6},
                             8 * kGiB) == DeviceQuality::kUnknown);
}  // namespace
}  // namespace ysmu::device
