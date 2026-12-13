#pragma once
#include <cstddef>

namespace hukori_sensor {
// AOSP IBinder virtually inherits RefBase. RefBase is NOT nearly empty (mRefs).
// These declarations reproduce only that ABI relationship, not any method slots or
// object member offsets. The compiler obtains the virtual-base adjustment from the
// live vtable. Never cast an IBinder subobject directly to SensorService::UidPolicy.
struct RefBaseAbi { virtual ~RefBaseAbi() = default; void* refs; };
struct BinderAbi : virtual RefBaseAbi { virtual ~BinderAbi() = default; };
using ReleaseStrong = void (*)(const void*, const void*);
inline ReleaseStrong releaseStrong = nullptr;
// AOSP sp<IBinder> is one pointer with a nontrivial destructor: this also preserves
// its hidden-return ABI on AArch64/ARM/x86. No trivial_abi annotation is present.
struct StrongBinder {
    BinderAbi* pointer = nullptr;
    StrongBinder() = default;
    StrongBinder(const StrongBinder&) = delete;
    StrongBinder& operator=(const StrongBinder&) = delete;
    ~StrongBinder() { if (pointer) releaseStrong(static_cast<RefBaseAbi*>(pointer), this); }
};
static_assert(sizeof(StrongBinder) == sizeof(void*));
}
