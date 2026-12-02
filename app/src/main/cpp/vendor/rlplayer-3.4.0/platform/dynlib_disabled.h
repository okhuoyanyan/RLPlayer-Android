// Android offline rendering uses the upstream CPU pipeline only.
#pragma once
namespace rta::platform {
inline SharedLib::~SharedLib() = default;
inline bool SharedLib::open(const char*) { return false; }
inline void SharedLib::close() {}
inline bool SharedLib::is_open() const { return false; }
inline void* SharedLib::symbol(const char*) const { return nullptr; }
inline void* SharedLib::detach() { return nullptr; }
inline const std::string& SharedLib::last_error() const { return err_; }
} // namespace rta::platform
