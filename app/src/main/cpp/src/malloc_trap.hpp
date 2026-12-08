#pragma once

#include <atomic>
#include <cstddef>

namespace dm {

void malloc_trap_arm();
void malloc_trap_disarm();
bool malloc_trap_is_armed();
size_t malloc_trap_violations();

} // namespace dm
