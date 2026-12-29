#include "scene/block_capture.h"
#include <cassert>
#include <cstdint>
#include <vector>

struct Line {double points[4];uint32_t color;};
struct Snap {double x,y;int kind;uint64_t order;};
struct Fill {double points[6];uint32_t color;bool text;uint64_t order;};

int main(){
 BlockCapture budget;
 constexpr size_t size=sizeof(Line)+sizeof(Snap)+sizeof(Fill);
 for(size_t capacity=0;capacity<=size+1;++capacity){
  budget.reset(capacity);
  std::vector<int> candidate;
  if(budget.accept<Line>())candidate.push_back(1);
  if(budget.accept<Snap>())candidate.push_back(2);
  if(budget.accept<Fill>())candidate.push_back(3);
  assert(budget.full()==(capacity<size));
  std::vector<int> expected;
  if(capacity>=sizeof(Line))expected.push_back(1);
  if(capacity>=sizeof(Line)+sizeof(Snap))expected.push_back(2);
  if(capacity>=size)expected.push_back(3);
  assert(candidate==expected);
  if(budget.full())assert(!budget.accept<char>());
 }
 budget.reset(sizeof(Snap));
 assert(!budget.accept<Fill>());
 assert(!budget.accept<Snap>());
 budget.reset(sizeof(Snap));
 assert(budget.accept<Snap>() && !budget.full());
 assert(!budget.accept<Snap>() && budget.full());
 budget.reset(0);
 assert(!budget.full());
}
