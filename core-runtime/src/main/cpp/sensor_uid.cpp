#include <jni.h>
#include <dlfcn.h>
#include <link.h>
#include <elf.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/uio.h>
#include <sys/sysmacros.h>
#include <unistd.h>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <vector>
#include "sensor_binder_abi.h"

namespace {
using namespace hukori_sensor;
struct Segment { uintptr_t first, last; unsigned flags; };
struct Image {
    std::string path;
    uintptr_t base = 0;
    std::vector<Segment> segments;
    void* lease = nullptr;
    ~Image() { if (lease) dlclose(lease); }
    bool contains(uintptr_t address, size_t size, unsigned flags) const {
        if (!size || address + size < address) return false;
        for (auto& s : segments) if (address >= s.first && address + size <= s.last && (s.flags & flags) == flags) return true;
        return false;
    }
};
void require(bool value, const char* reason) { if (!value) throw std::runtime_error(reason); }
std::shared_ptr<Image> image() {
    struct Search { std::shared_ptr<Image> result; int count = 0; } search;
    dl_iterate_phdr([](dl_phdr_info* info, size_t, void* data) {
        auto& s = *static_cast<Search*>(data);
        const char* name = strrchr(info->dlpi_name, '/'); name = name ? name + 1 : info->dlpi_name;
        if (strcmp(name, "libsensorservice.so") != 0) return 0;
        ++s.count;
        auto next = std::make_shared<Image>(); next->path = info->dlpi_name; next->base = info->dlpi_addr;
        for (unsigned i = 0; i < info->dlpi_phnum; ++i) {
            auto& p = info->dlpi_phdr[i];
            if (p.p_type == PT_LOAD) next->segments.push_back({next->base + p.p_vaddr, next->base + p.p_vaddr + p.p_memsz, p.p_flags});
        }
        s.result = next; return 0;
    }, &search);
    require(search.count == 1, "sensor_native_library_missing_or_ambiguous");
    return search.result;
}
// Kernel-checked reads during preparation reject invalid pointers without a signal handler.
// No memory probing or maps I/O occurs in execute/read.
bool readMemory(uintptr_t from, void* to, size_t size) {
    iovec local{to, size}, remote{reinterpret_cast<void*>(from), size};
    return process_vm_readv(getpid(), &local, 1, &remote, 1, 0) == static_cast<ssize_t>(size);
}
template<class T> T read(uintptr_t address) {
    T value{}; require(readMemory(address, &value, sizeof(value)), "sensor_native_memory_unreadable"); return value;
}
std::string javaString(JNIEnv* env, jstring value) {
    require(value != nullptr, "sensor_native_path_missing");
    const char* text = env->GetStringUTFChars(value, nullptr);
    require(text != nullptr, "sensor_native_path_unreadable");
    std::string result(text); env->ReleaseStringUTFChars(value, text); return result;
}
void failure(JNIEnv* env, const std::exception& error) {
    if (!env->ExceptionCheck()) { auto cls = env->FindClass("java/lang/IllegalStateException"); if (cls) env->ThrowNew(cls, error.what()); }
}
struct Binding {
    std::shared_ptr<Image> image;
    std::unique_ptr<StrongBinder> strong;
    void* policy = nullptr;
    bool (*active)(void*, unsigned) = nullptr;
    void (*update)(void*, unsigned, bool, bool) = nullptr;
    void (*add)(void*, unsigned, bool) = nullptr;
    void (*reset)(void*, unsigned) = nullptr;
};
std::mutex bindingsMutex;
std::unordered_map<jlong, std::shared_ptr<Binding>> bindings;
jlong nextHandle = 1;
std::once_flag binderFunctions;
using ConvertBinder = StrongBinder (*)(JNIEnv*, jobject);
ConvertBinder convertBinder = nullptr;
void resolveBinder() {
    // Resolve independently of a particular candidate. Never load another Binder runtime.
    auto convert = dlsym(RTLD_DEFAULT, "_ZN7android20ibinderForJavaObjectEP7_JNIEnvP8_jobject");
    auto release = dlsym(RTLD_DEFAULT, "_ZNK7android7RefBase9decStrongEPKv");
    Dl_info c{}, r{};
    require(convert && release && dladdr(convert, &c) && dladdr(release, &r), "sensor_binder_bridge_missing");
    auto filename = [](const char* p) { const char* name = strrchr(p, '/'); return name ? name + 1 : p; };
    require(strcmp(filename(c.dli_fname), "libandroid_runtime.so") == 0 &&
        (strcmp(filename(r.dli_fname), "libutils.so") == 0 || strcmp(filename(r.dli_fname), "libutils.so.0") == 0), "sensor_binder_bridge_wrong_owner");
    releaseStrong = reinterpret_cast<ReleaseStrong>(release);
    convertBinder = reinterpret_cast<ConvertBinder>(convert);
}
std::shared_ptr<Binding> get(jlong handle, jint uid) {
    require(uid >= 0 && uid % 100000 >= 10000 && uid % 100000 <= 19999, "sensor_uid_not_application");
    std::lock_guard<std::mutex> lock(bindingsMutex);
    auto found = bindings.find(handle); require(found != bindings.end(), "sensor_native_handle_closed"); return found->second;
}
// Bind symbol metadata to the actual loaded file inode, not just its pathname.
void verifyFile(const Image& img, const std::string& path, int bits, int machine) {
    char canonical[4096]; require(realpath(img.path.c_str(), canonical) && path == canonical, "sensor_native_path_changed");
    struct stat st{}; require(stat(path.c_str(), &st) == 0 && S_ISREG(st.st_mode), "sensor_native_file_missing");
    auto header = read<ElfW(Ehdr)>(img.base);
    require(memcmp(header.e_ident, ELFMAG, SELFMAG) == 0 && header.e_ident[EI_DATA] == ELFDATA2LSB &&
        bits == static_cast<int>(sizeof(void*) * 8) && header.e_ident[EI_CLASS] == (bits == 64 ? ELFCLASS64 : ELFCLASS32) && header.e_machine == machine,
        "sensor_native_abi_mismatch");
    std::ifstream maps("/proc/self/maps"); require(maps.good(), "sensor_native_maps_unavailable");
    std::string line; bool matched = false;
    while (std::getline(maps, line)) {
        unsigned long long first, last, offset, inode; unsigned deviceMajor, deviceMinor; char perm[5]{};
        if (sscanf(line.c_str(), "%llx-%llx %4s %llx %x:%x %llu", &first, &last, perm, &offset, &deviceMajor, &deviceMinor, &inode) != 7) continue;
        if (img.base >= first && img.base < last && offset == 0) {
            require(inode == static_cast<unsigned long long>(st.st_ino) && deviceMajor == major(st.st_dev) && deviceMinor == minor(st.st_dev), "sensor_native_inode_changed"); matched = true;
        }
    }
    require(matched, "sensor_native_mapping_unverified");
}
}

extern "C" JNIEXPORT jstring JNICALL Java_com_hewei_hukori_runtime_HukoriSensorNative_imagePath(JNIEnv* env, jobject) {
    try { return env->NewStringUTF(image()->path.c_str()); } catch (const std::exception& e) { failure(env, e); return nullptr; }
}
extern "C" JNIEXPORT jlong JNICALL Java_com_hewei_hukori_runtime_HukoriSensorNative_create(JNIEnv* env, jobject, jobjectArray observers, jstring path, jint bits, jint machine, jlongArray addresses) {
    try {
        require(observers && addresses && env->GetArrayLength(addresses) == 20, "sensor_native_inputs_invalid");
        const auto count = env->GetArrayLength(observers); require(count > 0 && count <= 256, "sensor_native_observer_budget");
        auto img = image(); verifyFile(*img, javaString(env, path), bits, machine);
        img->lease = dlopen(img->path.c_str(), RTLD_NOW | RTLD_NOLOAD); require(img->lease, "sensor_native_library_lease_failed");
        jlong symbols[20]; env->GetLongArrayRegion(addresses, 0, 20, symbols); if (env->ExceptionCheck()) return 0;
        uintptr_t ptrs[10]{};
        for (int i = 0; i < 10; ++i) {
            if (symbols[i * 2] == 0 && ((i > 0 && i < 4) || i == 9)) continue;
            require(symbols[i * 2] > 0 && symbols[i * 2 + 1] > 0 && symbols[i * 2 + 1] <= 1024 * 1024, "sensor_native_symbol_bounds");
            auto address = img->base + static_cast<uintptr_t>(symbols[i * 2]);
            require(address >= img->base && img->contains(address & ~uintptr_t(1), static_cast<size_t>(symbols[i * 2 + 1]), i == 9 ? PF_R : PF_R | PF_X), "sensor_native_symbol_wrong_segment");
            ptrs[i] = address;
        }
        std::call_once(binderFunctions, resolveBinder);
        std::shared_ptr<Binding> chosen;
        for (int i = 0; i < count; ++i) {
            jobject observer = env->GetObjectArrayElement(observers, i);
            if (!observer || env->ExceptionCheck()) { if (observer) env->DeleteLocalRef(observer); return 0; }
            auto strong = std::unique_ptr<StrongBinder>(new StrongBinder(convertBinder(env, observer)));
            env->DeleteLocalRef(observer); if (env->ExceptionCheck()) return 0;
            if (!strong->pointer) continue;
            auto binder = reinterpret_cast<uintptr_t>(strong->pointer);
            auto vtable = read<uintptr_t>(binder);
            // Optimized ROMs may omit the vtable symbol while retaining function symbols.
            // Verify the complete primary vtable using exact destructor/callback identities.
            if (!img->contains(vtable - 2 * sizeof(void*), 3 * sizeof(void*), PF_R)) continue;
            auto adjustment = read<ptrdiff_t>(vtable - 2 * sizeof(void*));
            if (adjustment > 0 || adjustment < -4096 || adjustment % alignof(void*) != 0) continue;
            auto policy = binder + adjustment;
            auto primary = read<uintptr_t>(policy);
            if (!img->contains(primary - 2 * sizeof(void*), 18 * sizeof(void*), PF_R) ||
                read<ptrdiff_t>(primary - 2 * sizeof(void*)) != 0) continue;
            if (read<uintptr_t>(primary) != ptrs[4] || read<uintptr_t>(primary + sizeof(void*)) != ptrs[5]) continue;
            bool callbacks = false;
            for (size_t slot = 2; slot < 14; ++slot) {
                if (read<uintptr_t>(primary + slot * sizeof(void*)) == ptrs[6] &&
                    read<uintptr_t>(primary + (slot + 1) * sizeof(void*)) == ptrs[7] &&
                    read<uintptr_t>(primary + (slot + 2) * sizeof(void*)) == ptrs[8]) callbacks = true;
            }
            if (!callbacks) continue;
            if (ptrs[9]) {
                auto end = ptrs[9] + static_cast<uintptr_t>(symbols[19]);
                require(primary >= ptrs[9] && primary < end && vtable >= ptrs[9] && vtable < end,
                    "sensor_native_vtable_symbol_mismatch");
            }
            require(!chosen, "sensor_uid_policy_ambiguous");
            chosen = std::make_shared<Binding>(); chosen->image = img; chosen->strong = std::move(strong);
            chosen->policy = reinterpret_cast<void*>(policy);
            chosen->active = reinterpret_cast<bool (*)(void*, unsigned)>(ptrs[0]);
            chosen->update = reinterpret_cast<void (*)(void*, unsigned, bool, bool)>(ptrs[1]);
            chosen->add = reinterpret_cast<void (*)(void*, unsigned, bool)>(ptrs[2]);
            chosen->reset = reinterpret_cast<void (*)(void*, unsigned)>(ptrs[3]);
        }
        require(chosen != nullptr, "sensor_uid_policy_not_found");
        std::lock_guard<std::mutex> lock(bindingsMutex);
        require(bindings.size() < 16 && nextHandle > 0 && nextHandle < INT64_MAX, "sensor_native_handle_budget");
        auto handle = nextHandle++; bindings.emplace(handle, std::move(chosen)); return handle;
    } catch (const std::exception& e) { failure(env, e); return 0; }
}
extern "C" JNIEXPORT jboolean JNICALL Java_com_hewei_hukori_runtime_HukoriSensorNative_active(JNIEnv* env, jobject, jlong handle, jint uid) {
    try { auto binding = get(handle, uid); return binding->active(binding->policy, static_cast<unsigned>(uid)); }
    catch (const std::exception& e) { failure(env, e); return JNI_FALSE; }
}
extern "C" JNIEXPORT void JNICALL Java_com_hewei_hukori_runtime_HukoriSensorNative_update(JNIEnv* env, jobject, jlong handle, jint uid, jint mode) {
    try {
        require(mode >= 0 && mode <= 2, "sensor_native_mode_invalid"); auto binding = get(handle, uid);
        require(binding->update || (binding->add && binding->reset), "sensor_native_setter_missing");
        if (binding->update) binding->update(binding->policy, static_cast<unsigned>(uid), mode == 1, mode != 0);
        else if (mode == 0) binding->reset(binding->policy, static_cast<unsigned>(uid));
        else binding->add(binding->policy, static_cast<unsigned>(uid), mode == 1);
    } catch (const std::exception& e) { failure(env, e); }
}
extern "C" JNIEXPORT void JNICALL Java_com_hewei_hukori_runtime_HukoriSensorNative_destroy(JNIEnv* env, jobject, jlong handle) {
    try {
        std::shared_ptr<Binding> retired;
        { std::lock_guard<std::mutex> lock(bindingsMutex); auto found = bindings.find(handle); if (found != bindings.end()) { retired = std::move(found->second); bindings.erase(found); } }
        // Release outside the registry lock; a concurrent execution retains its own lease.
    } catch (const std::exception& e) { failure(env, e); }
}
