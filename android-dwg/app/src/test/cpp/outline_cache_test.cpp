#include "text/outline_cache.h"
#include <cassert>
#include <fstream>
#include <unistd.h>

int main() {
  const std::string path = "/data/local/tmp/occ-outline-" + std::to_string(getpid());
  const auto file = path + ".outlines";
  const std::string key("A\0B", 3);
  const std::vector<float> edge{0, 0, 1, 1, 0, 0, 1, 1, -123456, 1};
  std::vector<float> hit;
  auto write = [&](bool finish) {
    OutlineCache cache;
    cache.open("", path);
    cache.remember(key, edge);
    if (finish) cache.finish();
  };
  auto read = [&] {
    OutlineCache cache;
    cache.open(path, "");
    assert(!cache.lookup("A", hit));
    return cache.lookup(key, hit);
  };
  write(false);
  assert(!read());
  write(true);
  assert(read() && hit == edge);
  {
    std::fstream stream(file, std::ios::in | std::ios::out | std::ios::binary);
    stream.seekp(17);
    stream.put('x');
  }
  assert(!read());
  assert(std::remove(file.c_str()) == 0);
}
