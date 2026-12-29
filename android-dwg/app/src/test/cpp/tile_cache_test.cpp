// Build against the same generated shader headers as cgretained.
// Exercise the actual residency planner with a deliberately tiny GPU budget.
#include "../../../../OpenCadCloud-Viewer/vulkan/retained.cpp"
#include <cassert>
#include <cstdio>

int main() {
  Renderer r;
  r.streamId = 0;
  r.extent = {1080, 2146};
  r.capacity = 3 * 48;
  r.tail = 96;
  std::vector<Meta> metadata(7);
  r.metadata.mapped = metadata.data();
  r.count[2] = metadata.size();
  for (unsigned i = 0; i < metadata.size(); ++i) {
    Draw d{};
    d.count = 4;
    d.stride = 12;
    d.instances = 1;
    d.level = 2;
    d.bounds[0] = d.bounds[2] = float(i * 4);
    r.draws.push_back(d);
  }
  auto view = [&](int i, bool complete = true) {
    assert(r.plan(1, 1, float(-4 * i), 0, false));
    if (complete) {
      for (auto p : r.staged) {
        assert(p.offset >= r.tail && p.offset + p.size <= r.tail + r.capacity);
        for (auto other : r.pages)
          assert(other.offset + other.size <= p.offset || p.offset + p.size <= other.offset);
        r.pages.push_back(p);
        metadata[p.index].command.instanceCount = 1;
      }
      assert(metadata[i].command.instanceCount == 1);
    }
  };
  view(0); view(1); view(2); view(0);
  assert(r.staged.empty());
  view(3);
  assert(r.evictions == 1 && metadata[1].command.instanceCount == 0);
  assert(metadata[0].command.instanceCount && metadata[2].command.instanceCount);
  view(4, false);
  view(4);
  assert(r.staged.size() == 1);
  assert(!r.plan(.01f, 1, 0, 0, false));
  assert(r.plan(1, 1, 0, 0, true) && r.pages.empty());
  view(0); view(1); view(2); view(1);
  r.draws[3].count = 8;
  view(3);
  assert(r.staged.size() == 1 && r.staged[0].size == 96);
  r.lastView = {1,1,0,0};
  r.margin = .75f;
  assert(r.containsView(1,1,.5f,0));
  assert(!r.containsView(1,1,1,0));
  // Free ranges 1 and 2 units long separated by a live page. The first
  // missing draw needs two units, the next one fits only in the first gap.
  r.capacity = 4*48;
  r.margin = 0;
  r.pages = {{0,r.tail+48,48,r.epoch}};
  for (unsigned k=0;k<7;++k) {
    r.draws[k].bounds[0]=r.draws[k].bounds[2]=k<3 ? 0.f : 10.f;
    r.draws[k].count=k==1 ? 8 : 4;
  }
  auto evictions=r.evictions;
  assert(r.plan(1,1,0,0,false));
  assert(r.evictions==evictions && r.pages.size()==1 && r.staged.size()==2);
  assert(r.staged[0].offset==r.tail+96 && r.staged[1].offset==r.tail);
  r.margin=.375f;
  assert(!r.plan(1,1,0,0,false));
  assert(r.pages.size()==1 && r.evictions==evictions);
  r.margin=0;
  // A cold page can be removed before considering a full repack.
  r.draws[2].bounds[0]=r.draws[2].bounds[2]=10.f;
  r.pages.push_back({4,r.tail+96,48,r.epoch});
  assert(r.plan(1,1,0,0,false));
  assert(r.pages.size()==1 && r.pages[0].index==0 && r.staged.size()==1);
  assert(r.evictions==evictions+1 && r.staged.front().offset==r.tail+96);
  // Four isolated one-unit gaps. Evict just the oldest cold page to make
  // room for draw 1. The two other cold pages must remain usable on return.
  r.capacity=8*48;
  r.pages={{0,r.tail+48,48,r.epoch},{3,r.tail+3*48,48,r.epoch-2},
           {4,r.tail+5*48,48,r.epoch-1},{5,r.tail+7*48,48,r.epoch}};
  const auto prior=r.evictions;
  assert(r.plan(1,1,0,0,false));
  assert(r.evictions==prior+1 && r.pages.size()==3 && r.staged.size()==1);
  assert(r.pages[0].index==0 && r.pages[1].index==4 && r.pages[2].index==5);
  assert(r.staged[0].index==1 && r.staged[0].offset==r.tail+2*48);
  assert(!metadata[3].command.instanceCount && metadata[4].command.instanceCount);
  assert(metadata[5].command.instanceCount);
  // A cancelled pending upload must not disturb the retained return path.
  r.draws[4].bounds[0]=r.draws[4].bounds[2]=20.f;
  assert(r.plan(1,1,-20,0,false));
  assert(r.staged.empty() && r.evictions==prior+1 && metadata[4].command.instanceCount);
  assert(!metadata[1].command.instanceCount);
  puts("PASS reuse LRU cancellation capacity trim fragmentation coverage");
}
